package me.mzj.baton.ai.model;

import java.time.LocalDateTime;

public record ModelInstanceEntity(
        Long id,
        String instanceKey,
        String name,
        Long providerConfigId,
        String modelId,
        boolean isDefault,
        boolean enabled,
        String description,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
