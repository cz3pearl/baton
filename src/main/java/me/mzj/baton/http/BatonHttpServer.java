package me.mzj.baton.http;

import me.mzj.baton.ai.AiCapabilityProvider.PingResult;
import me.mzj.baton.ai.AiProviderRegistry;
import me.mzj.baton.engine.OrchestrationEngine;
import me.mzj.baton.engine.OrchestrationEngine.CreateTaskRequest;
import me.mzj.baton.model.Models.HumanAction;
import me.mzj.baton.model.Models.WorkflowMode;
import me.mzj.baton.model.Models.WorkflowTask;
import me.mzj.baton.store.FileTaskStore;
import me.mzj.baton.util.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 面向用户的 REST API 与内嵌人机协作 Web 控制台服务（完全与具体 AI 提供方解耦）。
 */
public final class BatonHttpServer implements AutoCloseable {

    private final Path baseDir;
    private final FileTaskStore store;
    private final AiProviderRegistry registry;
    private final OrchestrationEngine engine;
    private final HttpServer server;

    public BatonHttpServer(
            String host,
            int port,
            Path baseDir,
            FileTaskStore store,
            AiProviderRegistry registry,
            OrchestrationEngine engine
    ) throws IOException {
        this.baseDir = baseDir;
        this.store = store;
        this.registry = registry;
        this.engine = engine;
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        registerRoutes();
    }

    public void start() {
        server.start();
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    private void registerRoutes() {
        server.createContext("/", this::handleStaticUi);
        server.createContext("/api/health", this::handleHealth);
        server.createContext("/api/runtime/config", this::handleRuntimeConfig);
        server.createContext("/api/runtime/ping", this::handleRuntimePing);
        server.createContext("/api/tasks", this::handleTasksRoute);
    }

    private void handleStaticUi(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path)) {
            sendJson(ex, 404, Map.of("error", "Not Found: " + path));
            return;
        }
        byte[] html = loadIndexHtml();
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, html.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(html);
        }
    }

    private byte[] loadIndexHtml() throws IOException {
        Path localFile = baseDir.resolve("src/main/resources/static/index.html");
        if (Files.isRegularFile(localFile)) {
            return Files.readAllBytes(localFile);
        }
        try (InputStream in = getClass().getResourceAsStream("/static/index.html")) {
            if (in != null) {
                return in.readAllBytes();
            }
        }
        return "<h1>Baton · 人机协作编排服务 API Running</h1>".getBytes(StandardCharsets.UTF_8);
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "UP");
        out.put("runtime", registry.buildStatusSnapshot());
        sendJson(ex, 200, out);
    }

    private void handleRuntimeConfig(HttpExchange ex) throws IOException {
        try {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 200, registry.buildStatusSnapshot());
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                Map<String, Object> body = readJsonBody(ex);
                registry.updateConfig(body);
                sendJson(ex, 200, registry.buildStatusSnapshot());
                return;
            }
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
        } catch (Exception e) {
            sendJson(ex, 400, Map.of("error", e.getMessage()));
        }
    }

    private void handleRuntimePing(HttpExchange ex) throws IOException {
        String query = ex.getRequestURI().getRawQuery();
        String providerId = "";
        if (query != null) {
            for (String kv : query.split("&")) {
                String[] parts = kv.split("=", 2);
                if (parts.length == 2 && "providerId".equals(parts[0])) {
                    providerId = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                }
            }
        }
        PingResult res = registry.pingProvider(providerId);
        if (res.ok()) {
            sendJson(ex, 200, Map.of("ok", true, "message", res.message()));
        } else {
            sendJson(ex, 400, Map.of("ok", false, "error", res.message()));
        }
    }

    private void handleTasksRoute(HttpExchange ex) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            addCorsHeaders(ex);
            ex.sendResponseHeaders(204, -1);
            return;
        }
        String rawPath = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod().toUpperCase();

        try {
            if ("/api/tasks".equals(rawPath) || "/api/tasks/".equals(rawPath)) {
                if ("GET".equals(method)) {
                    List<WorkflowTask> tasks = store.listAll();
                    long pendingHuman = tasks.stream().filter(t -> t.phase.needsHuman()).count();
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("pendingHumanCount", pendingHuman);
                    out.put("tasks", tasks);
                    sendJson(ex, 200, out);
                    return;
                }
                if ("POST".equals(method)) {
                    Map<String, Object> body = readJsonBody(ex);
                    CreateTaskRequest req = new CreateTaskRequest(
                            Json.str(body, "title", ""),
                            Json.str(body, "goal", ""),
                            WorkflowMode.fromString(Json.str(body, "mode", "PLAN_THEN_EXECUTE"), WorkflowMode.PLAN_THEN_EXECUTE),
                            Json.str(body, "model", registry.getConfig().defaultModel),
                            Json.str(body, "workspacePath", "")
                    );
                    WorkflowTask created = engine.createTask(req);
                    sendJson(ex, 201, created);
                    return;
                }
                sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
                return;
            }

            String sub = rawPath.substring("/api/tasks/".length());
            String[] parts = sub.split("/", 2);
            String taskId = parts[0];
            String actionPath = parts.length > 1 ? parts[1] : "";

            if (actionPath.isEmpty()) {
                if (!"GET".equals(method)) {
                    sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
                    return;
                }
                WorkflowTask task = store.findById(taskId).orElse(null);
                if (task == null) {
                    sendJson(ex, 404, Map.of("error", "Task not found: " + taskId));
                    return;
                }
                sendJson(ex, 200, task);
                return;
            }

            if ("decision".equals(actionPath) && "POST".equals(method)) {
                Map<String, Object> body = readJsonBody(ex);
                HumanAction action = HumanAction.fromString(Json.str(body, "action", ""));
                String comment = Json.str(body, "comment", "");
                WorkflowTask updated = engine.submitHumanDecision(taskId, action, comment);
                sendJson(ex, 200, updated);
                return;
            }

            if ("agent-callback".equals(actionPath) && "POST".equals(method)) {
                Map<String, Object> body = readJsonBody(ex);
                WorkflowTask updated = engine.handleAgentCallback(taskId, body);
                sendJson(ex, 200, updated);
                return;
            }

            sendJson(ex, 404, Map.of("error", "Unknown endpoint: " + rawPath));
        } catch (IllegalArgumentException e) {
            sendJson(ex, 400, Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            sendJson(ex, 409, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(ex, 500, Map.of("error", "Internal Server Error: " + e.getMessage()));
        }
    }

    private static Map<String, Object> readJsonBody(HttpExchange ex) throws IOException {
        try (InputStream is = ex.getRequestBody()) {
            String raw = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            return Json.parseObject(raw);
        }
    }

    private static void addCorsHeaders(HttpExchange ex) {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
        addCorsHeaders(ex);
        byte[] bytes = Json.stringify(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
