package me.mzj.baton.lang.prob;

import me.mzj.baton.lang.inst.FieldStatus;

import java.util.Objects;

/**
 * {@code prob.resolve} 返回的受联动字段状态摘要（{@code docs/tests/README.md} 三、8）。
 */
public record FieldStateSummary(
        String instanceId,
        String field,
        String position,
        FieldStatus status,
        String blockedByProblem,
        String providedBy,
        String provideWhen
) {

    public FieldStateSummary {
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(status, "status");
    }
}
