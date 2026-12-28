package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * 步骤 5.6 {@code unit.regenerate} 运行单元执行结果模型：
 * <ul>
 *   <li>{@code regenerated == true} 时，导出 JSON 固定 7 键顺序为
 *       {@code ["regenerated", "new_target_instance_id", "voided_ids", "regenerated_fields", "cache_hit_count", "instances", "problems"]}；</li>
 *   <li>{@code regenerated == false} 时，导出 JSON 固定 6 键顺序为
 *       {@code ["regenerated", "voided_ids", "regenerated_fields", "cache_hit_count", "instances", "problems"]}；</li>
 *   <li>{@code regenerated_fields[*]} 固定 5 键顺序为
 *       {@code ["instance_id", "field", "position", "reason", "after_status"]}。</li>
 * </ul>
 */
public record RegenerateResult(
        boolean regenerated,
        String newTargetInstanceId,
        List<String> voidedIds,
        List<RegeneratedFieldEntry> regeneratedFields,
        int cacheHitCount,
        List<InstanceSnapshot> instances,
        List<ProblemSnapshot> problems
) {

    public RegenerateResult {
        Objects.requireNonNull(voidedIds, "voidedIds");
        Objects.requireNonNull(regeneratedFields, "regeneratedFields");
        Objects.requireNonNull(instances, "instances");
        Objects.requireNonNull(problems, "problems");
        if (cacheHitCount < 0) {
            throw new IllegalArgumentException("cacheHitCount 不能为负数: " + cacheHitCount);
        }
        if (regenerated) {
            if (newTargetInstanceId == null || newTargetInstanceId.isBlank()) {
                throw new IllegalArgumentException("regenerated=true 时必须提供非空 newTargetInstanceId");
            }
        } else {
            if (newTargetInstanceId != null) {
                throw new IllegalArgumentException("regenerated=false 时 newTargetInstanceId 必须为 null");
            }
            if (!voidedIds.isEmpty()) {
                throw new IllegalArgumentException("regenerated=false 时 voidedIds 必须为空");
            }
            if (!regeneratedFields.isEmpty()) {
                throw new IllegalArgumentException("regenerated=false 时 regeneratedFields 必须为空");
            }
        }
        voidedIds = List.copyOf(voidedIds);
        regeneratedFields = List.copyOf(regeneratedFields);
        instances = List.copyOf(instances);
        problems = List.copyOf(problems);
    }

    /**
     * 上层祖先中因起点换绑或依赖传播而重新处理的字段条目。
     */
    public record RegeneratedFieldEntry(
            String instanceId,
            String field,
            String position,
            String reason,
            String afterStatus
    ) {
        public RegeneratedFieldEntry {
            Objects.requireNonNull(instanceId, "instanceId");
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(afterStatus, "afterStatus");
        }
    }
}
