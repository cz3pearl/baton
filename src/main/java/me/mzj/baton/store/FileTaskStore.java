package me.mzj.baton.store;

import me.mzj.baton.model.Models.RuntimeConfig;
import me.mzj.baton.model.Models.WorkflowTask;
import me.mzj.baton.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 持久化任务与产物仓库（Durable Task & Artifact Store）。
 * 只负责通用的任务快照与结构化产物存取，不感知任何具体 AI 提供方的环境变量或协议参数。
 */
public final class FileTaskStore {

    private final Path dataRoot;
    private final Path tasksRoot;
    private final Path configFile;
    private final Map<String, WorkflowTask> cache = new ConcurrentHashMap<>();

    public FileTaskStore(Path baseDir) throws IOException {
        this.dataRoot = baseDir.resolve("data").toAbsolutePath().normalize();
        this.tasksRoot = dataRoot.resolve("tasks");
        this.configFile = dataRoot.resolve("runtime_config.json");
        Files.createDirectories(tasksRoot);
        reloadAll();
    }

    private void reloadAll() throws IOException {
        try (Stream<Path> dirs = Files.list(tasksRoot)) {
            for (Path dir : dirs.toList()) {
                Path taskFile = dir.resolve("task.json");
                if (Files.isRegularFile(taskFile)) {
                    try {
                        String raw = Files.readString(taskFile, StandardCharsets.UTF_8);
                        WorkflowTask task = WorkflowTask.fromMap(Json.parseObject(raw));
                        if (task.id != null && !task.id.isBlank()) {
                            cache.put(task.id, task);
                        }
                    } catch (Exception e) {
                        System.err.println("[FileTaskStore] Failed to load " + taskFile + ": " + e.getMessage());
                    }
                }
            }
        }
    }

    public synchronized void save(WorkflowTask task) throws IOException {
        Path dir = taskDir(task.id);
        Files.createDirectories(artifactsDir(task.id));
        Path target = dir.resolve("task.json");
        Path tmp = dir.resolve("task.json.tmp");
        Files.writeString(tmp, Json.stringifyPretty(task), StandardCharsets.UTF_8);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        cache.put(task.id, task);
    }

    public Optional<WorkflowTask> findById(String taskId) {
        return Optional.ofNullable(cache.get(taskId));
    }

    public List<WorkflowTask> listAll() {
        List<WorkflowTask> list = new ArrayList<>(cache.values());
        list.sort(Comparator.comparing((WorkflowTask t) -> t.updatedAt).reversed());
        return list;
    }

    public Path taskDir(String taskId) {
        return tasksRoot.resolve(taskId);
    }

    public Path artifactsDir(String taskId) {
        return taskDir(taskId).resolve("artifacts");
    }

    public Path writeArtifact(String taskId, String filename, String content) throws IOException {
        Path dir = artifactsDir(taskId);
        Files.createDirectories(dir);
        Path file = dir.resolve(filename);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    public String readArtifactIfExists(String taskId, String filename) {
        Path file = artifactsDir(taskId).resolve(filename);
        if (!Files.isRegularFile(file)) return "";
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    public RuntimeConfig loadRuntimeConfig() {
        if (Files.isRegularFile(configFile)) {
            try {
                return RuntimeConfig.fromMap(Json.parseObject(Files.readString(configFile, StandardCharsets.UTF_8)));
            } catch (Exception ignored) {
            }
        }
        return new RuntimeConfig();
    }

    public synchronized void saveRuntimeConfig(RuntimeConfig cfg) throws IOException {
        Path tmp = dataRoot.resolve("runtime_config.json.tmp");
        Files.writeString(tmp, Json.stringifyPretty(cfg.toPersistedMap()), StandardCharsets.UTF_8);
        Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
