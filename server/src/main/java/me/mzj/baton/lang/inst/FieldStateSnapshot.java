package me.mzj.baton.lang.inst;

import me.mzj.baton.lang.model.Quantity;

import java.util.List;
import java.util.Objects;

/**
 * 实例中单个字段的状态与提取结果快照（列表字段 {@code result == null} 且 {@code items != null}；非列表字段 {@code items == null}）。
 */
public record FieldStateSnapshot(
        String field,
        Quantity quantity,
        FieldStatus status,
        String blockedByProblem,
        String providedBy,
        String provideWhen,
        ExtractionResultSnapshot result,
        List<ExtractionResultSnapshot> items
) {

    public FieldStateSnapshot {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(quantity, "quantity");
        Objects.requireNonNull(status, "status");
        if (quantity == Quantity.LIST) {
            if (result != null) {
                throw new IllegalArgumentException("列表字段不能携带单值 result: " + field);
            }
            items = items == null ? List.of() : List.copyOf(items);
        } else {
            if (items != null) {
                throw new IllegalArgumentException("非列表字段不能携带 items: " + field);
            }
        }
    }
}
