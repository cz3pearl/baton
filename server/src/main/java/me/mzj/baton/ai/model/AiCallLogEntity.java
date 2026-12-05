package me.mzj.baton.ai.model;

import java.time.LocalDateTime;

public record AiCallLogEntity(
        Long id,
        String requestId,
        String instanceKey,
        String providerType,
        String modelId,
        String prompt,
        String reply,
        String status,
        String errorMessage,
        long durationMs,
        LocalDateTime createdAt
) {
}
