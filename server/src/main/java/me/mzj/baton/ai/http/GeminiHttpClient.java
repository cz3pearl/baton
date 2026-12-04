package me.mzj.baton.ai.http;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;

public class GeminiHttpClient implements AiClient {

    private static final Pattern GEMINI_4_EFFORT_SUFFIX = Pattern.compile(
            "^(gemini-4-(?:carbon|neon|hydrogen|argon))-(low|medium|high)$",
            Pattern.CASE_INSENSITIVE
    );

    private final HttpProviderProperties properties;
    private final HttpJsonSupport httpSupport;

    public GeminiHttpClient(HttpProviderProperties properties, HttpJsonSupport httpSupport) {
        this.properties = properties;
        this.httpSupport = httpSupport;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.GEMINI;
    }

    @Override
    public String defaultModel() {
        return properties.getModel();
    }

    @Override
    public String resolveModel(String modelOverride) {
        String raw = HttpJsonSupport.resolveModel(modelOverride, properties.getModel(), "Gemini");
        return stripModelsPrefix(raw);
    }

    @Override
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new AiException("Gemini API key is not configured");
        }

        String requestedModel = resolveModel(model);
        String apiModel = requestedModel;
        String thinkingLevel = null;

        Matcher matcher = GEMINI_4_EFFORT_SUFFIX.matcher(requestedModel);
        if (matcher.matches()) {
            apiModel = matcher.group(1).toLowerCase(Locale.ROOT);
            thinkingLevel = matcher.group(2).toLowerCase(Locale.ROOT);
        }

        URI uri = HttpJsonSupport.buildEndpointUri(
                properties.getBaseUrl(),
                "/v1beta",
                "/interactions"
        );

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", apiModel);
        payload.put("input", prompt);
        if (thinkingLevel != null) {
            payload.put("generation_config", Map.of("thinking_level", thinkingLevel));
        }

        JsonNode root = httpSupport.postJson(
                uri,
                Map.of("x-goog-api-key", apiKey.trim()),
                payload,
                properties.getTimeout(),
                AiProvider.GEMINI
        );

        String status = root.path("status").asText("");
        if ("failed".equalsIgnoreCase(status)
                || "cancelled".equalsIgnoreCase(status)
                || "error".equalsIgnoreCase(status)) {
            String errorMsg = root.path("error").path("message").asText(status);
            throw new AiException("Gemini interaction " + status + ": " + errorMsg);
        }

        String reply = extractReplyText(root);
        if (reply.isEmpty()) {
            throw new AiException("Gemini Interactions response missing model_output text");
        }
        return reply;
    }

    private static String extractReplyText(JsonNode root) {
        StringBuilder reply = new StringBuilder();

        JsonNode steps = root.path("steps");
        if (steps.isArray()) {
            for (JsonNode step : steps) {
                if ("model_output".equals(step.path("type").asText())) {
                    appendContentItems(reply, step.path("content"));
                }
            }
        }

        if (reply.isEmpty() && root.path("outputs").isArray()) {
            appendContentItems(reply, root.path("outputs"));
        }

        if (reply.isEmpty() && root.hasNonNull("output_text")) {
            reply.append(root.get("output_text").asText());
        }

        return reply.toString();
    }

    private static void appendContentItems(StringBuilder target, JsonNode items) {
        if (!items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            String type = item.path("type").asText("text");
            if ("text".equals(type) && !item.path("thought").asBoolean(false) && item.hasNonNull("text")) {
                target.append(item.get("text").asText());
            }
        }
    }

    private static String stripModelsPrefix(String model) {
        return model.startsWith("models/") ? model.substring("models/".length()) : model;
    }
}
