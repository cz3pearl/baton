package me.mzj.baton.lang.run;

import java.util.Objects;

/**
 * 单次字段推进轨迹记录（对应 {@code ok.advanced_fields[*]} 的固定 5 键：
 * {@code instance_id}、{@code field}、{@code position}、{@code action}、{@code after_status}）。
 */
public record AdvancedFieldRecord(
        String instanceId,
        String field,
        String position,
        String action,
        String afterStatus
) {

    public AdvancedFieldRecord {
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(afterStatus, "afterStatus");
    }
}
