package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 执行到达 {@code S4} 不动点并完成自底向上实例完成收口后的执行结束判定策略接口。
 */
public interface ExecutionCompletionPolicy {

    /**
     * 在 {@code S4} 不动点与自底向上实例完成收口结束后，判定执行是否收口为“已结束 / 完成”以及是否触发额外收尾检查。
     */
    void settleAtFixedPoint(ExecutionScheduleContext ctx, String activeRootInstanceId);

    /**
     * 步骤 5.1 骨架永久固定策略（{@code docs/tests/README.md} 三、9（一）第 1 条及 {@code DEC-20261226-01} 第 6 条）：
     * 当且仅当当前活跃根实例处于 {@link InstanceStatus#COMPLETED}（整棵活跃树全部复合实例已完成、全部字段已确认）
     * 且本执行内不存在任何未结问题（{@code outcome == null} 且未被本执行后续同源问题作为 {@code causeProblemId} 接替）时，
     * 将执行收口为 {@code ENDED / COMPLETED}；否则保持 {@code RUNNING}。
     */
    ExecutionCompletionPolicy SKELETON_FIXED = (ctx, activeRootInstanceId) -> {
        InstanceSnapshot activeRoot = ctx.findComposite(activeRootInstanceId);
        if (activeRoot == null || activeRoot.voided() || activeRoot.status() != InstanceStatus.COMPLETED) {
            return;
        }
        List<ProblemSnapshot> problems = ctx.queryProblems();
        Set<String> supersededProblemIds = new HashSet<>();
        for (ProblemSnapshot p : problems) {
            if (p.causeProblemId() != null) {
                supersededProblemIds.add(p.causeProblemId());
            }
        }
        for (ProblemSnapshot p : problems) {
            if (p.outcome() == null && !supersededProblemIds.contains(p.problemId())) {
                return;
            }
        }
        ctx.completeExecutionOnConnection();
    };
}
