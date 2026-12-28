package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * {@code run.start_skeleton} 与 {@code run.resume_skeleton} 的结构化返回记录。
 */
public record SkeletonRunResult(
        ExecutionRecord execution,
        String rootInstanceId,
        List<AdvancedFieldRecord> advancedFields,
        List<InstanceSnapshot> instances,
        List<ProblemSnapshot> problems
) {

    public SkeletonRunResult {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(rootInstanceId, "rootInstanceId");
        advancedFields = List.copyOf(Objects.requireNonNull(advancedFields, "advancedFields"));
        instances = List.copyOf(Objects.requireNonNull(instances, "instances"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }
}
