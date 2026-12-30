package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * 步骤 6.2 第 8 层 {@code run.mark_missing_temp} 返回值模型：
 * 导出 JSON 固定 10 键顺序为
 * {@code ["execution", "problem", "missing_fields", "deferred_checks", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]}。
 */
public record MarkMissingTempResult(
        ExecutionRecord execution,
        ProblemSnapshot problem,
        List<String> missingFields,
        List<String> deferredChecks,
        String rootInstanceId,
        String renderedRoot,
        List<InstanceSnapshot> instances,
        List<ProblemSnapshot> problems,
        List<UnassignedRowSnapshot> unassigned,
        List<AnnotationRowSnapshot> annotations
) {

    public MarkMissingTempResult {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(problem, "problem");
        missingFields = List.copyOf(Objects.requireNonNull(missingFields, "missingFields"));
        deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        Objects.requireNonNull(rootInstanceId, "rootInstanceId");
        Objects.requireNonNull(renderedRoot, "renderedRoot");
        instances = List.copyOf(Objects.requireNonNull(instances, "instances"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
        unassigned = List.copyOf(Objects.requireNonNull(unassigned, "unassigned"));
        annotations = List.copyOf(Objects.requireNonNull(annotations, "annotations"));
    }
}
