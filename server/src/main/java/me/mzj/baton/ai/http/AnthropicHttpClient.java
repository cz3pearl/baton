package me.mzj.baton.ai.http;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.List;
import java.util.Map;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;

public class AnthropicHttpClient implements AiClient {

    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int DEFAULT_MAX_TOKENS = 4096;

    private final HttpProviderProperties properties;
    private final HttpJsonSupport httpSupport;

    public AnthropicHttpClient(HttpProviderProperties properties, HttpJsonSupport httpSupport) {
        this.properties = properties;
        this.httpSupport = httpSupport;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.ANTHROPIC;
    }

    @Override
    public String defaultModel() {
        return properties.getModel();
    }

    @Override
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new AiException("Anthropic API key is not configured");
        }
        String effectiveModel = HttpJsonSupport.resolveModel(model, properties.getModel(), "Anthropic");
        int maxTokens = (properties.getMaxTokens() != null && properties.getMaxTokens() > 0)
                ? properties.getMaxTokens()
                : DEFAULT_MAX_TOKENS;

        URI uri = HttpJsonSupport.buildEndpointUri(properties.getBaseUrl(), "/v1", "/messages");

        Map<String, Object> payload = Map.of(
                "model", effectiveModel,
                "max_tokens", maxTokens,
                "messages", List.of(Map.of("role", "user", "content", prompt))
        );

        JsonNode root = httpSupport.postJson(
                uri,
                Map.of(
                        "x-api-key", apiKey.trim(),
                        "anthropic-version", ANTHROPIC_VERSION
                ),
                payload,
                properties.getTimeout(),
                AiProvider.ANTHROPIC
        );

        JsonNode contentArray = root.path("content");
        if (!contentArray.isArray()) {
            throw new AiException("Anthropic response missing content array");
        }

        StringBuilder reply = new StringBuilder();
        for (JsonNode item : contentArray) {
            if ("text".equals(item.path("type").asText()) && item.hasNonNull("text")) {
                reply.append(item.get("text").asText());
            }
        }
        if (reply.isEmpty()) {
            throw new AiException("Anthropic response missing text content");
        }
        return reply.toString();
    }
}
