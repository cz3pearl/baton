package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * {@code run.get_state} 的一致性只读状态快照返回记录（无存活根实例时 {@code activeRootInstanceId} 为 {@code null}）。
 */
public record ExecutionStateSnapshot(
        ExecutionRecord execution,
        String activeRootInstanceId,
        List<InstanceSnapshot> instances,
        List<ProblemSnapshot> problems
) {

    public ExecutionStateSnapshot {
        Objects.requireNonNull(execution, "execution");
        instances = List.copyOf(Objects.requireNonNull(instances, "instances"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }
}
