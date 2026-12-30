package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * 步骤 6.2 第 8 层 {@code run.answer_local}（及步骤 6.3 {@code run.answer_with_impact}）返回值模型：
 * 导出 JSON 固定 8 键顺序为
 * {@code ["execution", "annotation", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]}。
 */
public record AnswerRunResult(
        ExecutionRecord execution,
        AnnotationRowSnapshot annotation,
        String rootInstanceId,
        String renderedRoot,
        List<InstanceSnapshot> instances,
        List<ProblemSnapshot> problems,
        List<UnassignedRowSnapshot> unassigned,
        List<AnnotationRowSnapshot> annotations
) {

    public AnswerRunResult {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(annotation, "annotation");
        Objects.requireNonNull(rootInstanceId, "rootInstanceId");
        Objects.requireNonNull(renderedRoot, "renderedRoot");
        instances = List.copyOf(Objects.requireNonNull(instances, "instances"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
        unassigned = List.copyOf(Objects.requireNonNull(unassigned, "unassigned"));
        annotations = List.copyOf(Objects.requireNonNull(annotations, "annotations"));
    }
}
