package me.mzj.baton.lang.inst;

import java.util.Objects;

/**
 * 单条字段提取结果快照（非列表字段 {@code itemSeq/itemId/itemPosition} 为 {@code null}，列表字段均非 {@code null}）。
 */
public record ExtractionResultSnapshot(
        Integer itemSeq,
        String itemId,
        String itemPosition,
        ValueKind valueKind,
        String literalValue,
        String childInstanceId,
        String refPosition,
        String refTargetId,
        ValueSourceSnapshot source,
        FieldStatus status,
        String blockedByProblem,
        String providedBy,
        String provideWhen
) {

    public ExtractionResultSnapshot {
        Objects.requireNonNull(valueKind, "valueKind");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(status, "status");
    }
}
