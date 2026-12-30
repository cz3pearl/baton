package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;

import java.util.Objects;

/**
 * 步骤 6.3 第 7 层 {@code unit.impact_scope} 返回值模型：
 * 导出 JSON 固定键序为 {@code ["annotation", "propagate", "regen_start_instance_id", "regen_start_position"]}。
 */
public record ImpactScopeResult(
        AnnotationRowSnapshot annotation,
        boolean propagate,
        String regenStartInstanceId,
        String regenStartPosition
) {

    public ImpactScopeResult {
        Objects.requireNonNull(annotation, "annotation");
        Objects.requireNonNull(regenStartInstanceId, "regenStartInstanceId");
        Objects.requireNonNull(regenStartPosition, "regenStartPosition");
        if (annotation.regenStartInstanceId() != null || annotation.newStartInstanceId() != null) {
            throw new IllegalArgumentException(
                    "unit.impact_scope 仅执行判定落表，注解不得携带 regenStartInstanceId / newStartInstanceId"
            );
        }
        if (propagate) {
            if (annotation.impactStatus() != AnnotationImpactStatus.PROPAGATED) {
                throw new IllegalArgumentException("propagate=true 时注解状态必须为 PROPAGATED");
            }
            if (!regenStartInstanceId.equals(annotation.targetInstanceId())
                    || !regenStartPosition.equals(annotation.targetPosition())) {
                throw new IllegalArgumentException(
                        "propagate=true 时 regenStartInstanceId / regenStartPosition 必须指向传递终点祖先"
                );
            }
        } else {
            if (annotation.impactStatus() != AnnotationImpactStatus.NO_PROPAGATE) {
                throw new IllegalArgumentException("propagate=false 时注解状态必须为 NO_PROPAGATE");
            }
            if (!regenStartInstanceId.equals(annotation.askingInstanceId())
                    || !regenStartPosition.equals(annotation.askingPosition())) {
                throw new IllegalArgumentException(
                        "propagate=false 时 regenStartInstanceId / regenStartPosition 必须指向当次提问实例"
                );
            }
        }
    }

    /**
     * 按固定键序 {@code ["annotation", "propagate", "regen_start_instance_id", "regen_start_position"]} 导出 JSON 对象。
     */
    public ObjectNode toJson() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.set("annotation", RunAnnotationRepository.toAnnotationJson(annotation));
        out.put("propagate", propagate);
        out.put("regen_start_instance_id", regenStartInstanceId);
        out.put("regen_start_position", regenStartPosition);
        return out;
    }
}
