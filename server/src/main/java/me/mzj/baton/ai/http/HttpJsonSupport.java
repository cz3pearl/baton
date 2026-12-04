package me.mzj.baton.ai.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;

public class HttpJsonSupport {

    private static final int MAX_ERROR_SNIPPET_LENGTH = 500;

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public HttpJsonSupport(HttpClient httpClient, ObjectMapper objectMapper) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
    }

    public static URI buildEndpointUri(String baseUrl, String versionPrefix, String path) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new AiException("Base URL must not be blank");
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        String fullUrl = trimmed.endsWith(versionPrefix)
                ? trimmed + path
                : trimmed + versionPrefix + path;
        URI uri;
        try {
            uri = URI.create(fullUrl);
        } catch (IllegalArgumentException e) {
            throw new AiException("Invalid endpoint URL: " + fullUrl, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new AiException("Endpoint URL must use http or https scheme: " + fullUrl);
        }
        return uri;
    }

    public JsonNode postJson(
            URI uri,
            Map<String, String> headers,
            Object payload,
            Duration timeout,
            AiProvider provider) {
        String bodyJson;
        try {
            bodyJson = objectMapper.writeValueAsString(payload);
        } catch (IOException e) {
            throw new AiException("Failed to serialize request payload for " + provider.code(), e);
        }

        Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
                ? timeout
                : Duration.ofSeconds(120);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(effectiveTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8));

        headers.forEach(builder::header);

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException("HTTP request to " + provider.code() + " was interrupted", e);
        } catch (IOException e) {
            throw new AiException("HTTP request to " + provider.code() + " failed: " + e.getMessage(), e);
        }

        int status = response.statusCode();
        String responseBody = response.body() != null ? response.body() : "";
        if (status < 200 || status >= 300) {
            throw new AiException(provider.code() + " API returned HTTP " + status + ": " + truncate(responseBody));
        }

        try {
            return objectMapper.readTree(responseBody);
        } catch (IOException e) {
            throw new AiException("Failed to parse JSON response from " + provider.code(), e);
        }
    }

    public static String resolveModel(String overrideModel, String defaultModel, String providerName) {
        String candidate = (overrideModel != null && !overrideModel.isBlank()) ? overrideModel : defaultModel;
        if (candidate == null || candidate.isBlank()) {
            throw new AiException(providerName + " model must not be blank");
        }
        return candidate.trim();
    }

    private static String truncate(String text) {
        String trimmed = text.trim();
        if (trimmed.length() <= MAX_ERROR_SNIPPET_LENGTH) {
            return trimmed;
        }
        return trimmed.substring(0, MAX_ERROR_SNIPPET_LENGTH) + "...";
    }
}
