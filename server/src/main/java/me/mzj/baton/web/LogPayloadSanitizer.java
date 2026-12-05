package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class LogPayloadSanitizer {

    static final String MASK = "***";
    static final int DEFAULT_MAX_BODY_CHARS = 1024;
    private static final int MAX_REQUEST_ID_LENGTH = 64;

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "apikey",
            "api_key",
            "password",
            "passwd",
            "secret",
            "token",
            "x-baton-token",
            "baton_token",
            "accesstoken",
            "access_token",
            "refreshtoken",
            "refresh_token",
            "authorization",
            "credential",
            "privatekey",
            "private_key"
    );

    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    private static final Pattern JSON_SENSITIVE_FIELD_PATTERN = Pattern.compile(
            "(?i)(\"(?:api_?key|password|passwd|secret|token|access_?token|refresh_?token|authorization|credential|private_?key)\"\\s*:\\s*\")([^\"]*)(\")"
    );

    private static final Pattern BEARER_TOKEN_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+)([A-Za-z0-9._~+/=-]+)"
    );

    private final ObjectMapper objectMapper;

    public LogPayloadSanitizer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public String resolveOrGenerateRequestId(String headerValue) {
        if (headerValue != null) {
            String trimmed = headerValue.trim();
            if (trimmed.length() <= MAX_REQUEST_ID_LENGTH && REQUEST_ID_PATTERN.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public String sanitizeQueryString(String queryString) {
        if (queryString == null || queryString.isBlank()) {
            return "";
        }
        String[] pairs = queryString.split("&");
        StringBuilder sb = new StringBuilder(queryString.length());
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                sb.append('&');
            }
            String pair = pairs[i];
            int eqIdx = pair.indexOf('=');
            if (eqIdx > 0) {
                String key = pair.substring(0, eqIdx);
                String val = pair.substring(eqIdx + 1);
                sb.append(key).append('=').append(isSensitiveKey(key) ? MASK : val);
            } else {
                sb.append(pair);
            }
        }
        return singleLine(sb.toString());
    }

    public String sanitizeBody(byte[] bytes, String contentType, Charset charset, int maxChars) {
        if (bytes == null || bytes.length == 0) {
            return "<empty>";
        }
        if (isBinaryContentType(contentType)) {
            String safeType = contentType != null ? singleLine(contentType) : "unknown";
            return "<binary contentType=" + safeType + " bytes=" + bytes.length + ">";
        }

        Charset effectiveCharset = charset != null ? charset : StandardCharsets.UTF_8;
        String raw = new String(bytes, effectiveCharset);
        String sanitized = maskPayload(raw, contentType);
        return truncate(singleLine(sanitized), maxChars);
    }

    private String maskPayload(String raw, String contentType) {
        String trimmed = raw.trim();
        boolean looksJson = (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json"))
                || trimmed.startsWith("{")
                || trimmed.startsWith("[");

        if (looksJson && !trimmed.isEmpty()) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                maskJsonNode(root);
                return objectMapper.writeValueAsString(root);
            } catch (Exception ignored) {
                // Malformed JSON still falls through to regex masking below
            }
        }

        String masked = JSON_SENSITIVE_FIELD_PATTERN.matcher(raw).replaceAll("$1" + MASK + "$3");
        return BEARER_TOKEN_PATTERN.matcher(masked).replaceAll("$1" + MASK);
    }

    private void maskJsonNode(JsonNode node) {
        if (node == null) {
            return;
        }
        if (node instanceof ObjectNode objectNode) {
            for (Map.Entry<String, JsonNode> entry : objectNode.properties()) {
                String fieldName = entry.getKey();
                JsonNode value = entry.getValue();
                if (isSensitiveKey(fieldName) && value != null && !value.isNull()) {
                    entry.setValue(TextNode.valueOf(MASK));
                } else {
                    maskJsonNode(value);
                }
            }
        } else if (node instanceof ArrayNode arrayNode) {
            for (JsonNode child : arrayNode) {
                maskJsonNode(child);
            }
        }
    }

    private static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String normalized = key.trim().toLowerCase(Locale.ROOT);
        return SENSITIVE_KEYS.contains(normalized);
    }

    private static boolean isBinaryContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.startsWith("image/")
                || lower.startsWith("audio/")
                || lower.startsWith("video/")
                || lower.contains("application/octet-stream")
                || lower.contains("multipart/form-data")
                || lower.contains("application/pdf");
    }

    private static String singleLine(String text) {
        return text.replace("\r\n", "\\n")
                .replace('\r', ' ')
                .replace('\n', ' ');
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...(truncated, total " + text.length() + " chars)";
    }
}
