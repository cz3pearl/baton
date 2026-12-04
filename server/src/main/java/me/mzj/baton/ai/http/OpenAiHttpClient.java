package me.mzj.baton.ai.http;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.List;
import java.util.Map;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;

public class OpenAiHttpClient implements AiClient {

    private final HttpProviderProperties properties;
    private final HttpJsonSupport httpSupport;

    public OpenAiHttpClient(HttpProviderProperties properties, HttpJsonSupport httpSupport) {
        this.properties = properties;
        this.httpSupport = httpSupport;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.OPENAI;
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
            throw new AiException("OpenAI API key is not configured");
        }
        String effectiveModel = HttpJsonSupport.resolveModel(model, properties.getModel(), "OpenAI");
        URI uri = HttpJsonSupport.buildEndpointUri(properties.getBaseUrl(), "/v1", "/chat/completions");

        Map<String, Object> payload = Map.of(
                "model", effectiveModel,
                "messages", List.of(Map.of("role", "user", "content", prompt))
        );

        JsonNode root = httpSupport.postJson(
                uri,
                Map.of("Authorization", "Bearer " + apiKey.trim()),
                payload,
                properties.getTimeout(),
                AiProvider.OPENAI
        );

        JsonNode contentNode = root.path("choices").path(0).path("message").path("content");
        if (contentNode.isMissingNode() || contentNode.isNull()) {
            throw new AiException("OpenAI response missing choices[0].message.content");
        }
        return contentNode.asText();
    }
}
