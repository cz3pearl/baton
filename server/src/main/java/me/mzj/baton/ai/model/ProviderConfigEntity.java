package me.mzj.baton.ai.model;

import java.time.LocalDateTime;
import me.mzj.baton.ai.AiProvider;

public record ProviderConfigEntity(
        Long id,
        String configKey,
        String name,
        AiProvider providerType,
        String baseUrl,
        String apiKey,
        String commandPath,
        int timeoutSeconds,
        Integer maxTokens,
        boolean enabled,
        String description,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {

    public boolean isHttpProvider() {
        return providerType == AiProvider.OPENAI
                || providerType == AiProvider.ANTHROPIC
                || providerType == AiProvider.GEMINI;
    }

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    public String maskedApiKey() {
        if (!hasApiKey()) {
            return "";
        }
        String trimmed = apiKey.trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        return trimmed.substring(0, 4) + "..." + trimmed.substring(trimmed.length() - 4);
    }
}
