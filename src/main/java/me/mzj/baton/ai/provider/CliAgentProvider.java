package me.mzj.baton.ai.provider;

import me.mzj.baton.ai.AiCapabilityProvider;
import me.mzj.baton.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用本地 CLI Coding Agent 适配器。
 * 可对接任意命令行形态的 AI 工具（如 Claude Code、Codex CLI、Aider、本地自定义推理脚本等）。
 * 通过环境变量向子进程安全传递提示词与结果文件路径（避免将动态文本拼入 Shell 命令导致注入风险）。
 */
public final class CliAgentProvider implements AiCapabilityProvider {

    private final Map<String, Process> runningProcesses = new ConcurrentHashMap<>();
    private final Map<String, TurnContext> contexts = new ConcurrentHashMap<>();

    private record TurnContext(String phase, Path logFile, Path expectedResultFile) {}

    private volatile String commandTemplate = envOr("BATON_CLI_COMMAND", "");

    @Override
    public String id() {
        return "cli-agent";
    }

    @Override
    public String displayName() {
        return "通用本地 CLI Agent (Claude Code / Codex / Aider / 脚本)";
    }

    @Override
    public ProviderKind kind() {
        return ProviderKind.CLI_AGENT;
    }

    @Override
    public List<ConfigField> configSchema() {
        return List.of(
                new ConfigField(
                        "commandTemplate",
                        "CLI 启动命令（可读取环境变量 $BATON_PROMPT_FILE 与 $BATON_RESULT_FILE）",
                        "如: claude -p \"$(cat \"$BATON_PROMPT_FILE\")\" 或 /path/to/my-agent.sh",
                        false
                )
        );
    }

    @Override
    public void applyConfig(Map<String, String> settings) {
        if (settings != null && settings.containsKey("commandTemplate")) {
            this.commandTemplate = settings.get("commandTemplate").trim();
        }
    }

    @Override
    public boolean isReady() {
        return commandTemplate != null && !commandTemplate.isBlank();
    }

    @Override
    public String statusDetail() {
        return isReady()
                ? "已配置 CLI 命令模板: " + commandTemplate
                : "未配置 CLI 启动命令（可对接 claude / codex / aider 或任意自定义脚本）";
    }

    @Override
    public PingResult ping() {
        if (!isReady()) {
            return new PingResult(false, "尚未配置 commandTemplate");
        }
        return new PingResult(true, "CLI 命令模板已就绪: " + commandTemplate);
    }

    @Override
    public DispatchHandle startTurn(TurnRequest request) throws Exception {
        if (!isReady()) {
            throw new IllegalStateException("CliAgentProvider 未配置 commandTemplate");
        }
        String sessionId = "cli-" + UUID.randomUUID().toString().substring(0, 8);
        Path logFile = request.artifactsDir().resolve(request.stepId() + "_cli.log");

        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", commandTemplate);
        Map<String, String> env = pb.environment();
        env.put("BATON_TASK_ID", request.taskId());
        env.put("BATON_STEP_ID", request.stepId());
        env.put("BATON_PHASE", request.phase());
        env.put("BATON_MODEL", request.modelProfile());
        env.put("BATON_PROMPT_FILE", request.promptFile().toString());
        env.put("BATON_RESULT_FILE", request.expectedResultFile().toString());
        if (request.workspacePath() != null && !request.workspacePath().isBlank()) {
            env.put("BATON_WORKSPACE", request.workspacePath());
            Path ws = Path.of(request.workspacePath());
            if (Files.isDirectory(ws)) {
                pb.directory(ws.toFile());
            }
        }
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());

        Process proc = pb.start();
        runningProcesses.put(sessionId, proc);
        contexts.put(sessionId, new TurnContext(request.phase(), logFile, request.expectedResultFile()));
        return new DispatchHandle(sessionId, id(), displayName());
    }

    @Override
    public PollStatus checkTurn(String sessionId, Path expectedResultFile) throws IOException {
        Process proc = runningProcesses.get(sessionId);
        if (proc == null) {
            return new PollStatus(RunState.IDLE, "CLI_DONE", "");
        }
        if (proc.isAlive()) {
            return new PollStatus(RunState.RUNNING, "CLI_RUNNING", "");
        }
        int code = proc.exitValue();
        runningProcesses.remove(sessionId);
        TurnContext ctx = contexts.remove(sessionId);
        String stdout = (ctx != null && Files.isRegularFile(ctx.logFile()))
                ? Files.readString(ctx.logFile(), StandardCharsets.UTF_8).trim()
                : "";

        if (code != 0 && !Files.isRegularFile(expectedResultFile)) {
            return new PollStatus(RunState.FAILED, "CLI_EXIT_" + code, "CLI 进程退出码 " + code + ": " + stdout);
        }

        // 若 CLI 工具仅把结果打印到标准输出而未直接写 resultFile，自动封装为标准回执
        if (!Files.isRegularFile(expectedResultFile) && ctx != null) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("outcome", "PLANNING".equals(ctx.phase()) ? "READY_FOR_APPROVAL" : "COMPLETED");
            fallback.put("summary", stdout.lines().findFirst().orElse("CLI Agent 执行完成"));
            fallback.put("PLANNING".equals(ctx.phase()) ? "planMarkdown" : "deliverableMarkdown", stdout);
            Files.writeString(expectedResultFile, Json.stringifyPretty(fallback), StandardCharsets.UTF_8);
        }
        return new PollStatus(RunState.IDLE, "CLI_EXIT_0", "");
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
