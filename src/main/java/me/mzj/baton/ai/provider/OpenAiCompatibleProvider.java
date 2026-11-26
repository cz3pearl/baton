package me.mzj.baton.ai.provider;

import me.mzj.baton.ai.AiCapabilityProvider;
import me.mzj.baton.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 通用 OpenAI Chat Completions 兼容协议提供方。
 * 原生支持：OpenAI、DeepSeek、通义千问 (Qwen)、Moonshot、Claude 兼容网关，以及本地 Ollama / vLLM / LM Studio。
 */
public final class OpenAiCompatibleProvider implements AiCapabilityProvider {

    private static final Set<String> NEUTRAL_PROFILES = Set.of("fast", "balanced", "deep");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, PollStatus> sessionStates = new ConcurrentHashMap<>();

    private volatile String baseUrl = envOr("OPENAI_BASE_URL", "");
    private volatile String apiKey = envOr("OPENAI_API_KEY", "");
    private volatile String modelName = envOr("OPENAI_MODEL", "gpt-4o-mini");

    @Override
    public String id() {
        return "openai-compatible";
    }

    @Override
    public String displayName() {
        return "OpenAI 兼容 API (OpenAI / DeepSeek / Qwen / Ollama)";
    }

    @Override
    public ProviderKind kind() {
        return ProviderKind.LLM_API;
    }

    @Override
    public List<ConfigField> configSchema() {
        return List.of(
                new ConfigField("baseUrl", "API Base URL", "如 https://api.openai.com/v1 或 http://127.0.0.1:11434/v1", false),
                new ConfigField("apiKey", "API Key (本地 Ollama 可留空)", "sk-...", true),
                new ConfigField("modelName", "默认模型名称", "如 gpt-4o-mini / deepseek-chat / qwen2.5-coder", false)
        );
    }

    @Override
    public void applyConfig(Map<String, String> settings) {
        if (settings == null) return;
        if (settings.containsKey("baseUrl")) this.baseUrl = settings.get("baseUrl").trim();
        if (settings.containsKey("apiKey") && !settings.get("apiKey").isBlank()) {
            this.apiKey = settings.get("apiKey").trim();
        }
        if (settings.containsKey("modelName") && !settings.get("modelName").isBlank()) {
            this.modelName = settings.get("modelName").trim();
        }
    }

    @Override
    public boolean isReady() {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        boolean isLocal = baseUrl.contains("127.0.0.1") || baseUrl.contains("localhost");
        return isLocal || (apiKey != null && !apiKey.isBlank());
    }

    @Override
    public String statusDetail() {
        if (!isReady()) {
            return "未配置 baseUrl / apiKey（支持任意 OpenAI 兼容接口或本地 Ollama）";
        }
        return "已配置端点: " + baseUrl + " (默认模型: " + modelName + ")";
    }

    @Override
    public PingResult ping() {
        if (!isReady()) {
            return new PingResult(false, "请先填写 API Base URL（远程接口还需填写 API Key）");
        }
        try {
            String url = trimSlash(baseUrl) + "/models";
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .GET();
            if (apiKey != null && !apiKey.isBlank()) {
                req.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return new PingResult(true, "成功连通 OpenAI 兼容端点 (" + baseUrl + ")");
            }
            return new PingResult(false, "HTTP " + resp.statusCode() + ": " + resp.body());
        } catch (Exception e) {
            return new PingResult(false, "连接异常: " + e.getMessage());
        }
    }

    @Override
    public DispatchHandle startTurn(TurnRequest request) {
        if (!isReady()) {
            throw new IllegalStateException("OpenAiCompatibleProvider 未就绪：缺少 baseUrl 或 apiKey");
        }
        String sessionId = "oai-" + UUID.randomUUID().toString().substring(0, 8);
        sessionStates.put(sessionId, new PollStatus(RunState.RUNNING, "API_REQUESTING", ""));
        executor.submit(() -> executeChatCompletion(sessionId, request));
        return new DispatchHandle(sessionId, id(), displayName());
    }

    @Override
    public PollStatus checkTurn(String sessionId, Path expectedResultFile) {
        return sessionStates.getOrDefault(sessionId, new PollStatus(RunState.IDLE, "DONE", ""));
    }

    private void executeChatCompletion(String sessionId, TurnRequest req) {
        try {
            String resolvedModel = resolveModel(req.modelProfile());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", resolvedModel);
            body.put("messages", List.of(
                    Map.of("role", "system", "content",
                            "You are an AI collaborator orchestrated by Baton. Respond ONLY with a single valid JSON object matching the schema requested by the user prompt."),
                    Map.of("role", "user", "content", req.promptText())
            ));

            HttpRequest.Builder httpReq = HttpRequest.newBuilder(URI.create(trimSlash(baseUrl) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)));
            if (apiKey != null && !apiKey.isBlank()) {
                httpReq.header("Authorization", "Bearer " + apiKey);
            }

            HttpResponse<String> resp = httpClient.send(httpReq.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                sessionStates.put(sessionId, new PollStatus(
                        RunState.FAILED,
                        "HTTP_" + resp.statusCode(),
                        "调用兼容大模型接口失败 (HTTP " + resp.statusCode() + "): " + resp.body()
                ));
                return;
            }

            Map<String, Object> parsed = Json.parseObject(resp.body());
            String content = extractMessageContent(parsed);
            Map<String, Object> handoff = parseOrWrapJson(content, req.phase());

            if ("PLANNING".equals(req.phase())) {
                String planMd = Json.str(handoff, "planMarkdown", "");
                if (!planMd.isBlank()) {
                    Files.writeString(req.artifactsDir().resolve("plan.md"), planMd, StandardCharsets.UTF_8);
                }
            } else {
                String deliv = Json.str(handoff, "deliverableMarkdown", "");
                if (!deliv.isBlank()) {
                    Files.writeString(req.artifactsDir().resolve("deliverable.md"), deliv, StandardCharsets.UTF_8);
                }
            }

            Files.writeString(req.expectedResultFile(), Json.stringifyPretty(handoff), StandardCharsets.UTF_8);
            sessionStates.put(sessionId, new PollStatus(RunState.IDLE, "API_COMPLETED", ""));
        } catch (Exception e) {
            sessionStates.put(sessionId, new PollStatus(RunState.FAILED, "API_ERROR", e.getMessage()));
        }
    }

    private String resolveModel(String requested) {
        if (requested == null || requested.isBlank() || NEUTRAL_PROFILES.contains(requested.toLowerCase())) {
            return modelName;
        }
        return requested;
    }

    @SuppressWarnings("unchecked")
    private static String extractMessageContent(Map<String, Object> resp) {
        List<Object> choices = Json.arr(resp, "choices");
        if (choices.isEmpty()) return "";
        if (choices.getFirst() instanceof Map<?, ?> c0) {
            Map<String, Object> msg = Json.obj((Map<String, Object>) c0, "message");
            return msg != null ? Json.str(msg, "content", "") : "";
        }
        return "";
    }

    private static Map<String, Object> parseOrWrapJson(String rawContent, String phase) {
        String trimmed = rawContent == null ? "" : rawContent.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }
        try {
            Map<String, Object> obj = Json.parseObject(trimmed);
            if (!obj.isEmpty()) return obj;
        } catch (Exception ignored) {
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("outcome", "PLANNING".equals(phase) ? "READY_FOR_APPROVAL" : "COMPLETED");
        fallback.put("summary", trimmed.lines().findFirst().orElse("模型已完成响应"));
        fallback.put("PLANNING".equals(phase) ? "planMarkdown" : "deliverableMarkdown", trimmed);
        return fallback;
    }

    private static String trimSlash(String u) {
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
