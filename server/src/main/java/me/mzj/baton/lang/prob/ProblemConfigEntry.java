package me.mzj.baton.lang.prob;

import me.mzj.baton.lang.inst.FieldStatus;

import java.util.Objects;

/**
 * 单条问题表配置快照记录（规范五、11，能力 {@code prob.table_config}）。
 */
public record ProblemConfigEntry(
        ProblemKind kind,
        ProblemPhase phase,
        ProblemDefaultAction defaultAction,
        String defaultTreatment,
        ProblemHandTo handTo,
        boolean blocksField,
        FieldStatus targetFieldStatus,
        boolean handlerRegistered
) {

    public ProblemConfigEntry {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(defaultAction, "defaultAction");
        Objects.requireNonNull(defaultTreatment, "defaultTreatment");
        Objects.requireNonNull(handTo, "handTo");
        if (blocksField && targetFieldStatus == null) {
            throw new IllegalArgumentException("blocksField 为 true 时必须携带 targetFieldStatus");
        }
        if (!blocksField && targetFieldStatus != null) {
            throw new IllegalArgumentException("blocksField 为 false 时不能携带 targetFieldStatus");
        }
    }

    public static ProblemConfigEntry of(ProblemKind kind, boolean handlerRegistered) {
        Objects.requireNonNull(kind, "kind");
        return new ProblemConfigEntry(
                kind,
                kind.phase(),
                kind.defaultAction(),
                kind.defaultTreatment(),
                kind.defaultHandTo(),
                kind.blocksField(),
                kind.targetFieldStatus(),
                handlerRegistered
        );
    }
}
