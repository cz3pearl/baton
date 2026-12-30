package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * {@code unit.lookup} 单值必填内置值字段与单值必填引用字段三段查找链单元的成功输出快照（步骤 6.1）。
 */
public record LookupResult(
        InstanceSnapshot instance,
        String resolution,
        List<DeferredCheckEntry> deferredChecks,
        List<ProblemSnapshot> problems
) {

    public static final Set<String> ALLOWED_RESOLUTIONS = Set.of(
            "原文",
            "用户补充",
            "原文（回查）",
            "推断",
            "待引导"
    );

    public LookupResult {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(resolution, "resolution");
        if (!ALLOWED_RESOLUTIONS.contains(resolution)) {
            throw new IllegalArgumentException("非法 unit.lookup resolution: " + resolution);
        }
        deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }
}
