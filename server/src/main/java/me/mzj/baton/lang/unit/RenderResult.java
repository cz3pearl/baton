package me.mzj.baton.lang.unit;

import java.util.Objects;

/**
 * 步骤 5.7 {@code unit.render} 纯只读按值渲染结果（固定输出 4 键顺序：
 * {@code ["instance_id", "position", "type", "rendered"]}）。
 */
public record RenderResult(
        String instanceId,
        String position,
        String type,
        String rendered
) {
    public RenderResult {
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(rendered, "rendered");
    }
}
