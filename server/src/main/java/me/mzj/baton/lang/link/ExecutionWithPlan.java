package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Objects;

/**
 * 承载单环节执行记录与可选 {@code baton-plan/1} 执行计划快照的不可变记录（供 {@code link.get_plan} 与状态导出共用）。
 */
public record ExecutionWithPlan(
        ExecutionRecord execution,
        ObjectNode plan
) {

    public ExecutionWithPlan {
        Objects.requireNonNull(execution, "execution");
        plan = plan == null ? null : plan.deepCopy();
    }

    @Override
    public ObjectNode plan() {
        return plan == null ? null : plan.deepCopy();
    }
}
