package me.mzj.baton.ai.provider;

import me.mzj.baton.ai.AiCapabilityProvider;
import me.mzj.baton.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Antigravity 本地桌面端适配器（实现通用 AiCapabilityProvider SPI 的具体插件之一）。
 * 通过本地 Connect HTTP+JSON 协议与 ConversationService 通信，所有专有参数与环境变量均收敛在本类内部。
 */
public final class AntigravityLsProvider implements AiCapabilityProvider {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private volatile String lsAddress = envOr("ANTIGRAVITY_LS_ADDRESS", "");
    private volatile String csrfToken = envOr("ANTIGRAVITY_CSRF_TOKEN", "");
    private volatile String projectId = envOr("ANTIGRAVITY_PROJECT_ID", "");

    @Override
    public String id() {
        return "antigravity-ls";
    }

    @Override
    public String displayName() {
        return "Antigravity 本地桌面端 (ConversationService)";
    }

    @Override
    public ProviderKind kind() {
        return ProviderKind.LOCAL_RUNTIME;
    }

    @Override
    public List<ConfigField> configSchema() {
        return List.of(
                new ConfigField("lsAddress", "本地服务地址 (LS Address)", "如 127.0.0.1:50064", false),
                new ConfigField("csrfToken", "CSRF Token", "x-antigravity-csrf-token", true),
                new ConfigField("projectId", "关联项目 ID (可选)", "留空使用默认环境", false)
        );
    }

    @Override
    public void applyConfig(Map<String, String> settings) {
        if (settings == null) return;
        if (settings.containsKey("lsAddress")) this.lsAddress = settings.get("lsAddress").trim();
        if (settings.containsKey("csrfToken") && !settings.get("csrfToken").isBlank()) {
            this.csrfToken = settings.get("csrfToken").trim();
        }
        if (settings.containsKey("projectId")) this.projectId = settings.get("projectId").trim();
    }

    @Override
    public boolean isReady() {
        return lsAddress != null && !lsAddress.isBlank()
                && csrfToken != null && !csrfToken.isBlank();
    }

    @Override
    public String statusDetail() {
        return isReady()
                ? "已连接本地桌面端地址: " + lsAddress
                : "未配置 lsAddress 或 csrfToken";
    }

    @Override
    public PingResult ping() {
        if (!isReady()) {
            return new PingResult(false, "尚未配置 lsAddress 或 csrfToken");
        }
        try {
            Map<String, Object> resp = postConnect("ListConversations", Map.of("pageSize", 3, "includeArchived", false));
            int count = Json.arr(resp, "conversations").size();
            return new PingResult(true, "成功连通本地 ConversationService（最近会话样本数: " + count + "）");
        } catch (Exception e) {
            return new PingResult(false, e.getMessage());
        }
    }

    @Override
    public DispatchHandle startTurn(TurnRequest request) throws Exception {
        if (!isReady()) {
            throw new IllegalStateException("AntigravityLsProvider 未就绪：缺少 lsAddress 或 csrfToken");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", request.title());
        body.put("model", mapModelTier(request.modelProfile()));
        body.put("tags", List.of("baton", request.taskId(), request.phase().toLowerCase()));
        if (projectId != null && !projectId.isBlank() && !"outside-of-project".equals(projectId)) {
            body.put("projectId", projectId);
        }
        body.put("prompt", List.of(Map.of("text", request.promptText())));

        Map<String, Object> resp = postConnect("CreateConversation", body);
        Map<String, Object> conv = Json.obj(resp, "conversation");
        String convId = conv != null ? Json.str(conv, "id", "") : Json.str(resp, "id", "");
        if (convId.isBlank()) {
            throw new IllegalStateException("CreateConversation 未返回有效的 conversation.id: " + Json.stringify(resp));
        }
        return new DispatchHandle(convId, id(), displayName());
    }

    @Override
    public PollStatus checkTurn(String sessionId, Path expectedResultFile) throws Exception {
        Map<String, Object> resp = postConnect("GetConversation", Map.of("conversationId", sessionId));
        Map<String, Object> conv = resp.containsKey("state") ? resp : Json.obj(resp, "conversation");
        Map<String, Object> state = conv != null ? Json.obj(conv, "state") : null;
        String runState = state != null ? Json.str(state, "runState", "RUN_STATE_RUNNING") : "RUN_STATE_RUNNING";

        if ("RUN_STATE_IDLE".equals(runState)) {
            return new PollStatus(RunState.IDLE, runState, "");
        }
        return new PollStatus(RunState.RUNNING, runState, "");
    }

    /** 将 Baton 中立模型档位映射为该提供方支持的 tier，同时兼容显式模型名透传 */
    private static String mapModelTier(String profile) {
        if (profile == null || profile.isBlank()) return "flash";
        return switch (profile.trim().toLowerCase()) {
            case "fast" -> "flash_lite";
            case "balanced" -> "flash";
            case "deep" -> "pro";
            default -> profile.trim();
        };
    }

    private Map<String, Object> postConnect(String method, Map<String, Object> payload) throws Exception {
        String addr = lsAddress.trim();
        if (!addr.startsWith("http://") && !addr.startsWith("https://")) {
            addr = "http://" + addr;
        }
        String url = addr + "/product.v1.ConversationService/" + method;

        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Connect-Protocol-Version", "1")
                .header("x-antigravity-csrf-token", csrfToken.trim())
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(payload)))
                .build();

        HttpResponse<String> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("调用 " + method + " 失败 (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        return Json.parseObject(resp.body());
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
