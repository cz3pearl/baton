package me.mzj.baton.lang.inst;

import java.util.Objects;

/**
 * 实例关联的一条素材位置与并入来源记录（对应 {@code run_instance_material}）。
 */
public record InstanceMaterialEntry(String position, InstanceMaterialSource source) {

    public InstanceMaterialEntry {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(source, "source");
    }
}
