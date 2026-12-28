package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * {@code unit.ref_field} 运行单元返回结果（固定导出键序 {@code ["instance", "deferred_checks", "problems"]}）。
 */
public record RefFieldResult(
        InstanceSnapshot instance,
        List<DeferredCheckEntry> deferredChecks,
        List<ProblemSnapshot> problems
) {

    public RefFieldResult {
        Objects.requireNonNull(instance, "instance");
        deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }
}
