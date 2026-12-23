package me.mzj.baton.lang.inst;

import java.util.List;
import java.util.Objects;

/**
 * 复合实例完整运行态快照（外键链推导 {@code position}、素材列表与按 {@code S4} 排列的全部字段状态）。
 */
public record InstanceSnapshot(
        String instanceId,
        String executionId,
        String position,
        InstanceNodeKind nodeKind,
        InstanceTypeKind typeKind,
        String type,
        String parentInstanceId,
        String parentField,
        Integer itemSeq,
        InstanceStatus status,
        boolean voided,
        String voidReason,
        String voidedBy,
        List<InstanceMaterialEntry> materials,
        List<FieldStateSnapshot> fields
) {

    public InstanceSnapshot {
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(nodeKind, "nodeKind");
        Objects.requireNonNull(typeKind, "typeKind");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(status, "status");
        materials = List.copyOf(Objects.requireNonNull(materials, "materials"));
        fields = List.copyOf(Objects.requireNonNull(fields, "fields"));
    }
}
