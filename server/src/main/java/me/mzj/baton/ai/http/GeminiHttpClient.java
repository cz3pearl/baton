package me.mzj.baton.ai.http;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;

public class GeminiHttpClient implements AiClient {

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
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new AiException("Gemini API key is not configured");
        }
        String rawModel = HttpJsonSupport.resolveModel(model, properties.getModel(), "Gemini");
        String cleanModel = rawModel.startsWith("models/") ? rawModel.substring("models/".length()) : rawModel;
        String encodedModel = URLEncoder.encode(cleanModel, StandardCharsets.UTF_8).replace("+", "%20");

        URI uri = HttpJsonSupport.buildEndpointUri(
                properties.getBaseUrl(),
                "/v1beta",
                "/models/" + encodedModel + ":generateContent"
        );

        Map<String, Object> payload = Map.of(
                "contents", List.of(
                        Map.of("parts", List.of(Map.of("text", prompt)))
                )
        );

        JsonNode root = httpSupport.postJson(
                uri,
                Map.of("x-goog-api-key", apiKey.trim()),
                payload,
                properties.getTimeout(),
                AiProvider.GEMINI
        );

        JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
        if (!parts.isArray()) {
            throw new AiException("Gemini response missing candidates[0].content.parts");
        }

        StringBuilder reply = new StringBuilder();
        for (JsonNode part : parts) {
            if (!part.path("thought").asBoolean(false) && part.hasNonNull("text")) {
                reply.append(part.get("text").asText());
            }
        }
        if (reply.isEmpty()) {
            throw new AiException("Gemini response missing text content");
        }
        return reply.toString();
    }
}
