package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;

import java.util.Map;

/**
 * 核心调度器推进单个依赖已解锁且状态为“待处理”（{@code FieldStatus.PENDING}）字段的策略接口
 *（步骤 5.1 仅提供 {@link StepScriptDriver}，将骨架调度内核与后续 AI 驱动物理隔离）。
 */
public interface FieldAdvanceDriver {

    /**
     * 在当前连接事务内推进单个依赖已解锁且状态为“待处理”（{@code FieldStatus.PENDING}）的字段。
     * 宿主为 R6 内置复合实例时 {@code typePlan} 与 {@code fieldPlan} 为 {@code null}，字段声明取自 {@code typeDef} / {@code fieldDef}。
     */
    FieldAdvanceOutcome advanceField(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            CompositeTypeDef typeDef,
            int fieldIndex,
            FieldDef fieldDef,
            PlanSnapshotIndex.TypePlanEntry typePlan,
            PlanSnapshotIndex.FieldPlanEntry fieldPlan,
            Map<String, BoundParam> boundParams
    );
}
