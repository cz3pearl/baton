package me.mzj.baton.ai.provider;

import me.mzj.baton.ai.AiCapabilityProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Antigravity Python SDK 本地桥接适配器（实现通用 AiCapabilityProvider SPI 的具体插件之一）。
 */
public final class AntigravitySdkProvider implements AiCapabilityProvider {

    private final Path baseDir;
    private final Map<String, Process> runningProcesses = new ConcurrentHashMap<>();
    private final Map<String, Path> logFiles = new ConcurrentHashMap<>();
    private volatile String pythonCommand = "python3";
    private volatile Boolean cachedAvailable;

    public AntigravitySdkProvider(Path baseDir) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
    }

    @Override
    public String id() {
        return "antigravity-sdk";
    }

    @Override
    public String displayName() {
        return "Antigravity Python SDK (本地无头 Runtime)";
    }

    @Override
    public ProviderKind kind() {
        return ProviderKind.LOCAL_RUNTIME;
    }

    @Override
    public List<ConfigField> configSchema() {
        return List.of(
                new ConfigField("pythonCommand", "Python 解释器路径", "python3", false)
        );
    }

    @Override
    public void applyConfig(Map<String, String> settings) {
        if (settings != null && settings.containsKey("pythonCommand") && !settings.get("pythonCommand").isBlank()) {
            this.pythonCommand = settings.get("pythonCommand").trim();
            this.cachedAvailable = null;
        }
    }

    @Override
    public boolean isReady() {
        if (cachedAvailable != null) return cachedAvailable;
        return refreshAvailability();
    }

    public boolean refreshAvailability() {
        try {
            Process p = new ProcessBuilder(pythonCommand, "-c", "import google.antigravity")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(4, TimeUnit.SECONDS);
            cachedAvailable = finished && p.exitValue() == 0;
        } catch (Exception e) {
            cachedAvailable = false;
        }
        return cachedAvailable;
    }

    @Override
    public String statusDetail() {
        return isReady()
                ? "已检测到 google-antigravity SDK (" + pythonCommand + ")"
                : "当前 Python 环境未安装 google-antigravity 包";
    }

    @Override
    public PingResult ping() {
        boolean ok = refreshAvailability();
        return new PingResult(ok, statusDetail());
    }

    @Override
    public DispatchHandle startTurn(TurnRequest request) throws Exception {
        Path script = baseDir.resolve("scripts").resolve("agy_sdk_bridge.py");
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException("未找到桥接脚本: " + script);
        }
        String sessionId = "sdk-" + UUID.randomUUID().toString().substring(0, 8);
        Path streamLog = request.artifactsDir().resolve(request.stepId() + "_sdk.log");

        List<String> cmd = new ArrayList<>();
        cmd.add(pythonCommand);
        cmd.add(script.toString());
        cmd.add("--prompt-file");
        cmd.add(request.promptFile().toString());
        cmd.add("--result-file");
        cmd.add(request.expectedResultFile().toString());
        cmd.add("--phase");
        cmd.add(request.phase());
        if (request.workspacePath() != null && !request.workspacePath().isBlank()) {
            cmd.add("--workspace");
            cmd.add(request.workspacePath());
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (request.workspacePath() != null && !request.workspacePath().isBlank()) {
            Path ws = Path.of(request.workspacePath());
            if (Files.isDirectory(ws)) pb.directory(ws.toFile());
        }
        pb.redirectErrorStream(true);
        pb.redirectOutput(streamLog.toFile());

        Process proc = pb.start();
        runningProcesses.put(sessionId, proc);
        logFiles.put(sessionId, streamLog);
        return new DispatchHandle(sessionId, id(), displayName());
    }

    @Override
    public PollStatus checkTurn(String sessionId, Path expectedResultFile) throws IOException {
        Process proc = runningProcesses.get(sessionId);
        if (proc == null) return new PollStatus(RunState.IDLE, "NO_PROCESS", "");
        if (proc.isAlive()) return new PollStatus(RunState.RUNNING, "SDK_PROCESS_RUNNING", "");
        int code = proc.exitValue();
        runningProcesses.remove(sessionId);
        if (code == 0 || Files.isRegularFile(expectedResultFile)) {
            return new PollStatus(RunState.IDLE, "SDK_EXIT_0", "");
        }
        Path log = logFiles.get(sessionId);
        String tail = (log != null && Files.isRegularFile(log))
                ? Files.readString(log, StandardCharsets.UTF_8)
                : ("exit code " + code);
        return new PollStatus(RunState.FAILED, "SDK_EXIT_" + code, "SDK 子进程异常退出: " + tail);
    }
}
