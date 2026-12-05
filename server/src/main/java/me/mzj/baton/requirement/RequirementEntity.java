package me.mzj.baton.requirement;

import java.time.LocalDateTime;

public record RequirementEntity(
        Long id,
        String reqCode,
        String title,
        String rawDescription,
        String clarifiedSpec,
        RequirementStatus status,
        RequirementSource source,
        String conversationId,
        String deliveryNote,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
