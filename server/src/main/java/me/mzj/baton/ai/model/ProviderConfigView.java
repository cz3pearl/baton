package me.mzj.baton.ai.model;

import java.time.LocalDateTime;
import me.mzj.baton.ai.AiProvider;

public record ProviderConfigView(
        Long id,
        String configKey,
        String name,
        AiProvider providerType,
        boolean httpProvider,
        String baseUrl,
        boolean hasApiKey,
        String apiKeyMasked,
        String commandPath,
        int timeoutSeconds,
        Integer maxTokens,
        boolean enabled,
        String description,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static ProviderConfigView fromEntity(ProviderConfigEntity entity) {
        return new ProviderConfigView(
                entity.id(),
                entity.configKey(),
                entity.name(),
                entity.providerType(),
                entity.isHttpProvider(),
                entity.baseUrl(),
                entity.hasApiKey(),
                entity.maskedApiKey(),
                entity.commandPath(),
                entity.timeoutSeconds(),
                entity.maxTokens(),
                entity.enabled(),
                entity.description(),
                entity.createdAt(),
                entity.updatedAt()
        );
    }
}
