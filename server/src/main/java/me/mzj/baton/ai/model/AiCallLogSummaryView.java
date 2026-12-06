package me.mzj.baton.ai.model;

import java.time.LocalDateTime;

public record AiCallLogSummaryView(
        Long id,
        String requestId,
        String instanceKey,
        String providerType,
        String modelId,
        String promptPreview,
        int promptLength,
        int replyLength,
        String status,
        String errorMessage,
        long durationMs,
        LocalDateTime createdAt
) {
}
