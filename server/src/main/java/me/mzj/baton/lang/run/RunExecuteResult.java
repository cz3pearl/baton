package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * 步骤 5.8 第 8 层 {@code run.execute} 与 {@code run.resume} 返回值模型：
 * 导出 JSON 固定 6 键顺序为
 * {@code ["execution", "root_instance_id", "rendered_root", "instances", "problems", "unassigned"]}。
 */
public record RunExecuteResult(
        ExecutionRecord execution,
        String rootInstanceId,
        String renderedRoot,
        List<InstanceSnapshot> instances,
        List<ProblemSnapshot> problems,
        List<UnassignedRowSnapshot> unassigned
) {

    public RunExecuteResult {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(rootInstanceId, "rootInstanceId");
        Objects.requireNonNull(renderedRoot, "renderedRoot");
        instances = List.copyOf(Objects.requireNonNull(instances, "instances"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
        unassigned = List.copyOf(Objects.requireNonNull(unassigned, "unassigned"));
    }
}
