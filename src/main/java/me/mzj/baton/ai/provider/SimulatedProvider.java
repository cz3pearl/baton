package me.mzj.baton.ai.provider;

import me.mzj.baton.ai.AiCapabilityProvider;
import me.mzj.baton.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 内置离线沙盒模拟提供方（SimulatedProvider）。
 * 用于在未配置任何外部大模型或本地 Agent 凭据时，完整验证 Baton 的状态机流转、澄清回路与门禁体验。
 */
public final class SimulatedProvider implements AiCapabilityProvider {

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "simulated-provider");
        t.setDaemon(true);
        return t;
    });
    private final long delayMs;

    public SimulatedProvider(long delayMs) {
        this.delayMs = Math.max(50L, delayMs);
    }

    @Override
    public String id() {
        return "simulated";
    }

    @Override
    public String displayName() {
        return "内置沙盒模拟器 (Simulated)";
    }

    @Override
    public ProviderKind kind() {
        return ProviderKind.SIMULATOR;
    }

    @Override
    public boolean isReady() {
        return true;
    }

    @Override
    public String statusDetail() {
        return "离线沙盒演示模式就绪（无需任何外部 AI 凭据即可体验完整编排闭环）";
    }

    @Override
    public DispatchHandle startTurn(TurnRequest request) {
        String sessionId = "sim-" + UUID.randomUUID().toString().substring(0, 8);
        scheduler.schedule(() -> produceSimulatedOutput(request), delayMs, TimeUnit.MILLISECONDS);
        return new DispatchHandle(sessionId, id(), displayName());
    }

    @Override
    public PollStatus checkTurn(String sessionId, Path expectedResultFile) {
        if (Files.isRegularFile(expectedResultFile)) {
            return new PollStatus(RunState.IDLE, "SIM_IDLE", "");
        }
        return new PollStatus(RunState.RUNNING, "SIM_RUNNING", "");
    }

    private void produceSimulatedOutput(TurnRequest req) {
        try {
            String prompt = req.promptText();
            boolean hasHumanNotes = prompt.contains("## 人类审阅反馈与澄清记录") || prompt.contains("## 人类补充说明与澄清记录");

            Map<String, Object> out = new LinkedHashMap<>();
            if ("PLANNING".equals(req.phase())) {
                if (!hasHumanNotes && (prompt.contains("[需澄清]") || prompt.contains("待定"))) {
                    out.put("outcome", "NEED_CLARIFICATION");
                    out.put("summary", "在制定具体技术方案前，有两个关键边界条件需要你确认：");
                    out.put("questions", List.of(
                            "该模块的持久化存储倾向使用本地轻量存储还是外部数据库？",
                            "接口是否需要开启外部访问鉴权？"
                    ));
                    out.put("options", List.of(
                            "使用本地轻量存储，仅监听 127.0.0.1 免外部鉴权",
                            "使用外部数据库并启用 Bearer Token 鉴权"
                    ));
                } else {
                    String planMd = """
                            ## 实施方案（沙盒模拟生成）

                            ### 1. 目标拆解
                            - 针对任务 `%s` 完成需求梳理与模块边界划分
                            - 目标工作区：`%s`

                            ### 2. 执行步骤
                            1. **分析上下文与现有结构**：扫描工作区相关源码与配置
                            2. **核心实现**：按人类确认的约束生成代码与配置产物
                            3. **自动化验证**：运行测试并输出结构化交付报告
                            """.formatted(
                            req.title(),
                            (req.workspacePath() == null || req.workspacePath().isBlank()) ? "(默认工作区)" : req.workspacePath()
                    );
                    if (hasHumanNotes) {
                        planMd += "\n### 3. 已纳入的人类修订反馈\n- 已根据最新审阅意见调整方案细节与约束条件。\n";
                    }
                    Files.writeString(req.artifactsDir().resolve("plan.md"), planMd, StandardCharsets.UTF_8);
                    out.put("outcome", "READY_FOR_APPROVAL");
                    out.put("summary", hasHumanNotes ? "已根据你的反馈完成方案修订，请再次审阅" : "已完成需求拆解与实施方案草案，等待你审批后执行");
                    out.put("planMarkdown", planMd);
                }
            } else {
                String deliverableMd = """
                        ## 任务交付报告

                        - **任务步骤**: `%s`
                        - **执行状态**: 已按批准方案完成全部步骤并通过自检
                        - **产物目录**: `%s`

                        > 提示：当前使用的是内置沙盒模拟器 (`simulated`)。可在顶部“AI 能力提供方设置”中切换为 OpenAI/DeepSeek/Ollama 兼容接口、本地 CLI Agent 或本地桌面运行时。
                        """.formatted(req.stepId(), req.artifactsDir());
                Files.writeString(req.artifactsDir().resolve("deliverable.md"), deliverableMd, StandardCharsets.UTF_8);
                out.put("outcome", "COMPLETED");
                out.put("summary", "已按批准的方案完成任务执行并生成交付报告");
                out.put("deliverableMarkdown", deliverableMd);
            }

            Files.writeString(req.expectedResultFile(), Json.stringifyPretty(out), StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.err.println("[SimulatedProvider] Error: " + e.getMessage());
        }
    }
}
