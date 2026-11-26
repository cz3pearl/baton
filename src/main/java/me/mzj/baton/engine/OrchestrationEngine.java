package me.mzj.baton.engine;

import me.mzj.baton.ai.AiCapabilityProvider;
import me.mzj.baton.ai.AiCapabilityProvider.DispatchHandle;
import me.mzj.baton.ai.AiCapabilityProvider.PollStatus;
import me.mzj.baton.ai.AiCapabilityProvider.RunState;
import me.mzj.baton.ai.AiCapabilityProvider.TurnRequest;
import me.mzj.baton.model.Models.GateType;
import me.mzj.baton.model.Models.HumanAction;
import me.mzj.baton.model.Models.InboxGate;
import me.mzj.baton.model.Models.StepStatus;
import me.mzj.baton.model.Models.TaskPhase;
import me.mzj.baton.model.Models.TaskStep;
import me.mzj.baton.model.Models.WorkflowMode;
import me.mzj.baton.model.Models.WorkflowTask;
import me.mzj.baton.store.FileTaskStore;
import me.mzj.baton.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 核心人机协作编排引擎（Vendor-Neutral Human-AI Collaboration State Machine）。
 *
 * 只关注确定性状态流转、人工门禁（HITL Gate）与结构化产物交接，完全不绑定任何特定模型或特定 Agent 厂商。
 */
public final class OrchestrationEngine implements AutoCloseable {

    public record CreateTaskRequest(
            String title,
            String goal,
            WorkflowMode mode,
            String model,
            String workspacePath
    ) {}

    private final FileTaskStore store;
    private final Supplier<AiCapabilityProvider> providerSupplier;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final long pollIntervalMs;

    public OrchestrationEngine(FileTaskStore store, Supplier<AiCapabilityProvider> providerSupplier, long pollIntervalMs) {
        this.store = store;
        this.providerSupplier = providerSupplier;
        this.pollIntervalMs = Math.max(100L, pollIntervalMs);
    }

    public WorkflowTask createTask(CreateTaskRequest req) throws IOException {
        if (req.goal() == null || req.goal().isBlank()) {
            throw new IllegalArgumentException("任务目标 (goal) 不能为空");
        }
        WorkflowTask task = new WorkflowTask();
        task.id = "task-" + UUID.randomUUID().toString().substring(0, 8);
        task.title = (req.title() == null || req.title().isBlank())
                ? summarizeTitle(req.goal())
                : req.title().trim();
        task.goal = req.goal().trim();
        task.mode = req.mode() != null ? req.mode() : WorkflowMode.PLAN_THEN_EXECUTE;
        task.model = (req.model() == null || req.model().isBlank()) ? "balanced" : req.model().trim();
        task.workspacePath = req.workspacePath() != null ? req.workspacePath().trim() : "";
        task.phase = TaskPhase.CREATED;
        task.addEvent("USER", "TASK_CREATED", "创建协作任务（模式：" + task.mode + "，模型策略：" + task.model + "）");
        store.save(task);

        store.writeArtifact(task.id, "goal.md", "# " + task.title + "\n\n" + task.goal + "\n");

        if (task.mode == WorkflowMode.DIRECT_EXECUTE) {
            executor.submit(() -> runExecutionTurn(task.id));
        } else {
            executor.submit(() -> runPlanningTurn(task.id));
        }
        return task;
    }

    public synchronized WorkflowTask submitHumanDecision(String taskId, HumanAction action, String comment) throws IOException {
        WorkflowTask task = store.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("未找到任务: " + taskId));

        if (action == HumanAction.CANCEL) {
            task.phase = TaskPhase.CANCELLED;
            if (task.activeGate != null && !task.activeGate.resolved) {
                resolveGate(task.activeGate, action, comment);
            }
            task.addEvent("USER", "TASK_CANCELLED", comment == null || comment.isBlank() ? "用户取消任务" : comment);
            store.save(task);
            return task;
        }

        if (!task.phase.needsHuman() || task.activeGate == null || task.activeGate.resolved) {
            throw new IllegalStateException("当前任务阶段 (" + task.phase + ") 没有待处理的人工门禁");
        }

        String cleanComment = comment == null ? "" : comment.trim();
        InboxGate gate = task.activeGate;

        if (task.phase == TaskPhase.WAITING_PLAN_APPROVAL) {
            if (action == HumanAction.APPROVE) {
                resolveGate(gate, action, cleanComment);
                if (!cleanComment.isBlank()) {
                    task.humanNotes.add("[批准补充说明] " + cleanComment);
                }
                task.addEvent("USER", "PLAN_APPROVED", cleanComment.isBlank() ? "人工批准方案，进入执行阶段" : "批准方案并附带说明：" + cleanComment);
                store.save(task);
                executor.submit(() -> runExecutionTurn(taskId));
                return task;
            } else if (action == HumanAction.REVISE) {
                if (cleanComment.isBlank()) {
                    throw new IllegalArgumentException("打回修订 (REVISE) 时请填写具体的修改意见");
                }
                resolveGate(gate, action, cleanComment);
                task.revisionCount++;
                task.humanNotes.add("[第 " + task.revisionCount + " 轮方案修订意见] " + cleanComment);
                task.addEvent("USER", "PLAN_REVISED", "人工提出修订意见：" + cleanComment);
                store.save(task);
                executor.submit(() -> runPlanningTurn(taskId));
                return task;
            } else {
                throw new IllegalArgumentException("方案审批阶段仅支持 APPROVE / REVISE / CANCEL");
            }
        }

        if (task.phase == TaskPhase.WAITING_CLARIFICATION) {
            if (action != HumanAction.ANSWER && action != HumanAction.APPROVE) {
                throw new IllegalArgumentException("问题澄清阶段请使用 ANSWER 提交回复");
            }
            if (cleanComment.isBlank()) {
                throw new IllegalArgumentException("请填写对 AI 提问的回复内容");
            }
            String resumeStage = gate.stageBeforeGate;
            resolveGate(gate, HumanAction.ANSWER, cleanComment);
            task.humanNotes.add("[人工澄清回复] " + cleanComment);
            task.addEvent("USER", "CLARIFICATION_ANSWERED", "人工回复澄清：" + cleanComment);
            store.save(task);
            if ("EXECUTING".equals(resumeStage)) {
                executor.submit(() -> runExecutionTurn(taskId));
            } else {
                executor.submit(() -> runPlanningTurn(taskId));
            }
            return task;
        }

        return task;
    }

    /**
     * 允许任何外部 AI 运行时、Webhook 或生命周期脚本主动通过 HTTP 回调推送步骤执行结果。
     */
    public synchronized WorkflowTask handleAgentCallback(String taskId, Map<String, Object> payload) throws IOException {
        WorkflowTask task = store.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("未找到任务: " + taskId));
        String stepId = Json.str(payload, "stepId", "");
        if (!stepId.isBlank()) {
            store.writeArtifact(taskId, stepId + "_result.json", Json.stringifyPretty(payload));
        }
        String message = Json.str(payload, "summary", "收到 AI 运行时回调通知");
        task.addEvent("AI_AGENT", "AGENT_CALLBACK", message);
        store.save(task);
        return task;
    }

    private void runPlanningTurn(String taskId) {
        try {
            WorkflowTask task;
            TaskStep step;
            TurnRequest turnReq;
            AiCapabilityProvider provider = providerSupplier.get();

            synchronized (this) {
                task = store.findById(taskId).orElseThrow();
                if (task.phase.isTerminal()) return;
                task.phase = TaskPhase.PLANNING;
                task.activeGate = null;

                step = new TaskStep();
                step.id = "plan-" + (task.steps.size() + 1) + "-r" + (task.revisionCount + 1);
                step.phase = "PLANNING";
                step.title = task.revisionCount == 0 ? "需求拆解与实施方案设计" : "方案修订 (第 " + (task.revisionCount + 1) + " 版)";
                step.status = StepStatus.RUNNING;
                step.providerId = provider.id();
                step.providerName = provider.displayName();

                Path artifactsDir = store.artifactsDir(taskId);
                Path resultFile = artifactsDir.resolve(step.id + "_result.json");
                String prompt = buildPlanningPrompt(task, resultFile, artifactsDir.resolve("plan.md"));
                Path promptFile = store.writeArtifact(taskId, step.id + "_prompt.md", prompt);

                step.promptFile = promptFile.toString();
                step.resultFile = resultFile.toString();
                task.steps.add(step);
                task.addEvent("ORCHESTRATOR", "PLANNING_STARTED", "通过能力提供方 [" + provider.displayName() + "] 发起方案规划");
                store.save(task);

                turnReq = new TurnRequest(
                        task.id, step.id, task.title + " [规划]", "PLANNING",
                        task.model, task.workspacePath, artifactsDir, promptFile, resultFile, prompt
                );
            }

            DispatchHandle handle = provider.startTurn(turnReq);
            synchronized (this) {
                task = store.findById(taskId).orElseThrow();
                step.sessionId = handle.sessionId();
                store.save(task);
            }

            Map<String, Object> result = awaitTurnResult(provider, handle, Path.of(step.resultFile), taskId);
            synchronized (this) {
                task = store.findById(taskId).orElseThrow();
                if (task.phase == TaskPhase.CANCELLED) return;

                String outcome = Json.str(result, "outcome", "READY_FOR_APPROVAL").toUpperCase();
                String summary = Json.str(result, "summary", "已完成方案设计");
                step.completedAt = Instant.now().toString();

                if ("NEED_CLARIFICATION".equals(outcome)) {
                    step.status = StepStatus.WAITING_HUMAN;
                    step.summary = summary;
                    InboxGate gate = new InboxGate();
                    gate.id = "gate-" + UUID.randomUUID().toString().substring(0, 6);
                    gate.type = GateType.CLARIFICATION;
                    gate.stageBeforeGate = "PLANNING";
                    gate.title = "AI 请求进一步澄清需求边界";
                    gate.prompt = summary;
                    gate.questions = Json.strList(result, "questions");
                    gate.options = Json.strList(result, "options");
                    task.activeGate = gate;
                    task.phase = TaskPhase.WAITING_CLARIFICATION;
                    task.addEvent("AI_AGENT", "CLARIFICATION_REQUESTED", summary);
                } else {
                    String planMd = Json.str(result, "planMarkdown", "");
                    if (planMd.isBlank()) {
                        planMd = store.readArtifactIfExists(taskId, "plan.md");
                    }
                    if (planMd.isBlank()) {
                        planMd = "## 方案摘要\n\n" + summary;
                    }
                    store.writeArtifact(taskId, "plan.md", planMd);
                    task.planMarkdown = planMd;
                    step.status = StepStatus.DONE;
                    step.summary = summary;

                    InboxGate gate = new InboxGate();
                    gate.id = "gate-" + UUID.randomUUID().toString().substring(0, 6);
                    gate.type = GateType.PLAN_APPROVAL;
                    gate.stageBeforeGate = "PLANNING";
                    gate.title = "请审阅实施方案并决定是否放行执行";
                    gate.prompt = summary;
                    gate.options = List.of("APPROVE（批准并进入执行阶段）", "REVISE（提交修改意见重新规划）");
                    gate.artifactPreview = planMd;
                    task.activeGate = gate;
                    task.phase = TaskPhase.WAITING_PLAN_APPROVAL;
                    task.addEvent("AI_AGENT", "PLAN_READY", "方案已生成，挂起等待人工审批：" + summary);
                }
                store.save(task);
            }
        } catch (Exception e) {
            markTaskFailed(taskId, "规划阶段异常: " + e.getMessage());
        }
    }

    private void runExecutionTurn(String taskId) {
        try {
            WorkflowTask task;
            TaskStep step;
            TurnRequest turnReq;
            AiCapabilityProvider provider = providerSupplier.get();

            synchronized (this) {
                task = store.findById(taskId).orElseThrow();
                if (task.phase.isTerminal()) return;
                task.phase = TaskPhase.EXECUTING;
                task.activeGate = null;

                step = new TaskStep();
                step.id = "exec-" + (task.steps.size() + 1);
                step.phase = "EXECUTING";
                step.title = "按方案执行任务并生成交付物";
                step.status = StepStatus.RUNNING;
                step.providerId = provider.id();
                step.providerName = provider.displayName();

                Path artifactsDir = store.artifactsDir(taskId);
                Path resultFile = artifactsDir.resolve(step.id + "_result.json");
                String prompt = buildExecutionPrompt(task, resultFile, artifactsDir.resolve("deliverable.md"));
                Path promptFile = store.writeArtifact(taskId, step.id + "_prompt.md", prompt);

                step.promptFile = promptFile.toString();
                step.resultFile = resultFile.toString();
                task.steps.add(step);
                task.addEvent("ORCHESTRATOR", "EXECUTION_STARTED", "通过能力提供方 [" + provider.displayName() + "] 调度执行任务");
                store.save(task);

                turnReq = new TurnRequest(
                        task.id, step.id, task.title + " [执行]", "EXECUTING",
                        task.model, task.workspacePath, artifactsDir, promptFile, resultFile, prompt
                );
            }

            DispatchHandle handle = provider.startTurn(turnReq);
            synchronized (this) {
                task = store.findById(taskId).orElseThrow();
                step.sessionId = handle.sessionId();
                store.save(task);
            }

            Map<String, Object> result = awaitTurnResult(provider, handle, Path.of(step.resultFile), taskId);
            synchronized (this) {
                task = store.findById(taskId).orElseThrow();
                if (task.phase == TaskPhase.CANCELLED) return;

                String outcome = Json.str(result, "outcome", "COMPLETED").toUpperCase();
                String summary = Json.str(result, "summary", "已完成任务执行");
                step.completedAt = Instant.now().toString();

                if ("NEED_CLARIFICATION".equals(outcome)) {
                    step.status = StepStatus.WAITING_HUMAN;
                    step.summary = summary;
                    InboxGate gate = new InboxGate();
                    gate.id = "gate-" + UUID.randomUUID().toString().substring(0, 6);
                    gate.type = GateType.CLARIFICATION;
                    gate.stageBeforeGate = "EXECUTING";
                    gate.title = "执行过程中需要人工确认细节";
                    gate.prompt = summary;
                    gate.questions = Json.strList(result, "questions");
                    gate.options = Json.strList(result, "options");
                    task.activeGate = gate;
                    task.phase = TaskPhase.WAITING_CLARIFICATION;
                    task.addEvent("AI_AGENT", "EXECUTION_CLARIFICATION", summary);
                } else {
                    String deliverable = Json.str(result, "deliverableMarkdown", "");
                    if (deliverable.isBlank()) {
                        deliverable = store.readArtifactIfExists(taskId, "deliverable.md");
                    }
                    if (deliverable.isBlank()) {
                        deliverable = "## 执行结果\n\n" + summary;
                    }
                    store.writeArtifact(taskId, "deliverable.md", deliverable);
                    task.finalDeliverable = deliverable;
                    step.status = StepStatus.DONE;
                    step.summary = summary;
                    task.phase = TaskPhase.COMPLETED;
                    task.addEvent("AI_AGENT", "TASK_COMPLETED", "任务执行完成：" + summary);
                }
                store.save(task);
            }
        } catch (Exception e) {
            markTaskFailed(taskId, "执行阶段异常: " + e.getMessage());
        }
    }

    private Map<String, Object> awaitTurnResult(
            AiCapabilityProvider provider,
            DispatchHandle handle,
            Path resultFile,
            String taskId
    ) throws Exception {
        int maxTicks = 600;
        for (int i = 0; i < maxTicks; i++) {
            WorkflowTask current = store.findById(taskId).orElse(null);
            if (current != null && current.phase == TaskPhase.CANCELLED) {
                return Map.of("outcome", "CANCELLED");
            }
            if (Files.isRegularFile(resultFile) && Files.size(resultFile) > 2) {
                String raw = Files.readString(resultFile, StandardCharsets.UTF_8);
                return Json.parseObject(raw);
            }
            PollStatus status = provider.checkTurn(handle.sessionId(), resultFile);
            if (status.state() == RunState.FAILED) {
                throw new IllegalStateException(status.errorMessage());
            }
            if (status.state() == RunState.IDLE) {
                if (Files.isRegularFile(resultFile) && Files.size(resultFile) > 2) {
                    return Json.parseObject(Files.readString(resultFile, StandardCharsets.UTF_8));
                }
                return Map.of(
                        "outcome", "COMPLETED",
                        "summary", "AI 会话 (" + handle.sessionId() + ") 已执行完毕（" + status.rawState() + "）。"
                );
            }
            Thread.sleep(pollIntervalMs);
        }
        throw new IllegalStateException("等待 AI 提供方响应超时: " + handle.sessionId());
    }

    private synchronized void markTaskFailed(String taskId, String errorMsg) {
        try {
            WorkflowTask task = store.findById(taskId).orElse(null);
            if (task == null) return;
            task.phase = TaskPhase.FAILED;
            task.errorMessage = errorMsg;
            if (!task.steps.isEmpty()) {
                TaskStep last = task.steps.getLast();
                if (last.status == StepStatus.RUNNING) {
                    last.status = StepStatus.FAILED;
                    last.summary = errorMsg;
                    last.completedAt = Instant.now().toString();
                }
            }
            task.addEvent("ORCHESTRATOR", "TASK_FAILED", errorMsg);
            store.save(task);
        } catch (IOException ignored) {
        }
    }

    private static void resolveGate(InboxGate gate, HumanAction action, String comment) {
        gate.resolved = true;
        gate.humanAction = action.name();
        gate.humanComment = comment;
        gate.resolvedAt = Instant.now().toString();
    }

    private static String summarizeTitle(String goal) {
        String firstLine = goal.lines().findFirst().orElse("新协作任务").trim();
        return firstLine.length() > 36 ? firstLine.substring(0, 36) + "..." : firstLine;
    }

    private static String buildPlanningPrompt(WorkflowTask task, Path resultFile, Path planMdFile) {
        StringBuilder sb = new StringBuilder();
        sb.append("你正在参与一个由人机协作编排服务（Baton）驱动的任务，当前处于 **PLANNING（方案规划阶段）**。\n\n");
        sb.append("## 任务信息\n");
        sb.append("- 任务 ID: `").append(task.id).append("`\n");
        sb.append("- 标题: ").append(task.title).append("\n");
        if (!task.workspacePath.isBlank()) {
            sb.append("- 目标工作区目录: `").append(task.workspacePath).append("`\n");
        }
        sb.append("\n## 用户目标\n").append(task.goal).append("\n\n");

        if (!task.planMarkdown.isBlank()) {
            sb.append("## 上一版方案（待修订）\n").append(task.planMarkdown).append("\n\n");
        }
        if (!task.humanNotes.isEmpty()) {
            sb.append("## 人类审阅反馈与澄清记录（请严格纳入考虑）\n");
            for (String note : task.humanNotes) {
                sb.append("- ").append(note).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 交接协议\n");
        sb.append("1. 当前处于规划阶段，请只进行必要的分析或调研，**暂不要执行破坏性修改**。\n");
        sb.append("2. 如果需求存在重大歧义必须由人类先拍板，请输出如下 JSON（若具备本地文件写入能力，请直接写入 `").append(resultFile).append("`）：\n");
        sb.append("```json\n{\n  \"outcome\": \"NEED_CLARIFICATION\",\n  \"summary\": \"一句话说明需要确认什么\",\n  \"questions\": [\"具体问题1\", \"具体问题2\"],\n  \"options\": [\"建议选项A\", \"建议选项B\"]\n}\n```\n");
        sb.append("3. 如果需求清晰，请输出完整方案 JSON（若具备文件写入能力，同步将方案写入 `").append(planMdFile).append("`，并将回执 JSON 写入 `").append(resultFile).append("`）：\n");
        sb.append("```json\n{\n  \"outcome\": \"READY_FOR_APPROVAL\",\n  \"summary\": \"一句话概括核心方案与步骤\",\n  \"planMarkdown\": \"完整的 Markdown 实施方案内容\"\n}\n```\n");
        return sb.toString();
    }

    private static String buildExecutionPrompt(WorkflowTask task, Path resultFile, Path deliverableFile) {
        StringBuilder sb = new StringBuilder();
        sb.append("你正在参与由人机协作编排服务（Baton）驱动的任务，当前处于 **EXECUTING（正式执行阶段）**。\n\n");
        sb.append("## 任务信息\n");
        sb.append("- 任务 ID: `").append(task.id).append("`\n");
        sb.append("- 标题: ").append(task.title).append("\n");
        if (!task.workspacePath.isBlank()) {
            sb.append("- 目标工作区目录: `").append(task.workspacePath).append("`\n");
        }
        sb.append("\n## 用户目标\n").append(task.goal).append("\n\n");

        if (!task.planMarkdown.isBlank()) {
            sb.append("## 已获人工批准的实施方案\n").append(task.planMarkdown).append("\n\n");
        }
        if (!task.humanNotes.isEmpty()) {
            sb.append("## 人类补充说明与澄清记录\n");
            for (String note : task.humanNotes) {
                sb.append("- ").append(note).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 交接协议\n");
        sb.append("1. 请按照目标与批准的方案完成实际工作。\n");
        sb.append("2. 若具备本地文件写入能力，请将交付总结写入 `").append(deliverableFile).append("`，并将结构化回执写入 `").append(resultFile).append("`；若为纯文本 API 模式，请直接输出如下 JSON：\n");
        sb.append("```json\n{\n  \"outcome\": \"COMPLETED\",\n  \"summary\": \"一句话总结完成了什么及验证结果\",\n  \"deliverableMarkdown\": \"最终交付总结（Markdown）\"\n}\n```\n");
        return sb.toString();
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
