package me.mzj.baton.lang.inst;

import java.util.List;
import java.util.Objects;

/**
 * 字段提取结果的出处快照（{@code kind == INFERENCE} 时 {@code basisPositions} 非 {@code null} 可为空列表，其余为 {@code null}）。
 */
public record ValueSourceSnapshot(
        ValueSourceKind kind,
        List<String> basisPositions,
        List<String> materials
) {

    public ValueSourceSnapshot {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(materials, "materials");
        materials = List.copyOf(materials);
        if (kind == ValueSourceKind.INFERENCE) {
            basisPositions = List.copyOf(Objects.requireNonNull(basisPositions, "basisPositions"));
        } else if (basisPositions != null) {
            throw new IllegalArgumentException("仅推断出处可携带 basisPositions: " + kind);
        }
    }
}
