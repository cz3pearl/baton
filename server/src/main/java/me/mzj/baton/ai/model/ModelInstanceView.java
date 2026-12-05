package me.mzj.baton.ai.model;

import java.time.LocalDateTime;
import me.mzj.baton.ai.AiProvider;

public record ModelInstanceView(
        Long id,
        String instanceKey,
        String name,
        Long providerConfigId,
        String providerConfigKey,
        String providerName,
        AiProvider providerType,
        String modelId,
        boolean isDefault,
        boolean enabled,
        boolean available,
        String statusMessage,
        String description,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
