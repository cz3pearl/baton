package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 纯内核层执行器调度引擎（规范五、4，五、16，{@code DEC-20261226-01}）：
 * <ol>
 *   <li>按 {@code baton-plan/1} 的 {@code S4} {@code field_order}（R6 内置复合实例按自身字段声明序）深度优先逐字段推进；</li>
 *   <li>新建复合或定义数据子实例后立即深度优先进入子实例推进，随后回到父实例继续后序字段；</li>
 *   <li>从活跃根实例起循环执行深度优先扫描直至到达不动点（整棵活跃树无新的依赖已解锁“待处理”字段）；</li>
 *   <li>不动点后执行一次自底向上后序完成收口（仅当全部字段已确认且全部未作废子复合实例均已完成时置为“已完成”），
 *       最后委托 {@link ExecutionCompletionPolicy} 执行整体收口判定。</li>
 * </ol>
 */
public final class ExecutionEngine {

    private ExecutionEngine() {
    }

    public static void runSchedule(
            ExecutionScheduleContext ctx,
            String rootInstanceId,
            FieldAdvanceDriver driver,
            ExecutionCompletionPolicy completionPolicy
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(rootInstanceId, "rootInstanceId");
        Objects.requireNonNull(driver, "driver");
        Objects.requireNonNull(completionPolicy, "completionPolicy");

        while (true) {
            InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
            if (activeRoot == null) {
                throw new IllegalStateException("调度推进期间未找到存活根实例: " + ctx.executionId());
            }
            if (!visitInstance(ctx, activeRoot.instanceId(), driver)) {
                break;
            }
        }

        InstanceSnapshot settledRoot = ctx.findActiveRootInstance();
        if (settledRoot == null) {
            throw new IllegalStateException("到达不动点后未找到存活根实例: " + ctx.executionId());
        }
        completeBottomUp(ctx, settledRoot.instanceId());
        completionPolicy.settleAtFixedPoint(ctx, settledRoot.instanceId());
    }

    private static boolean visitInstance(
            ExecutionScheduleContext ctx,
            String instanceId,
            FieldAdvanceDriver driver
    ) {
        InstanceSnapshot inst = ctx.findComposite(instanceId);
        if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
            return false;
        }

        boolean isR6Host = InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type());
        CompositeTypeDef typeDef = ctx.requireCompositeTypeDef(inst.type());
        Map<String, Integer> fieldIdxByIdent = new HashMap<>(typeDef.fields().size());
        Map<String, FieldDef> fieldDefByIdent = new HashMap<>(typeDef.fields().size());
        for (int idx = 0; idx < typeDef.fields().size(); idx++) {
            FieldDef fd = typeDef.fields().get(idx);
            String fid = fd.identifier().value();
            fieldIdxByIdent.put(fid, idx);
            fieldDefByIdent.put(fid, fd);
        }

        TypePlanEntry typePlan = null;
        List<String> fieldOrder;
        if (isR6Host) {
            fieldOrder = typeDef.fields().stream().map(f -> f.identifier().value()).toList();
        } else {
            typePlan = ctx.planIndex().typePlan(inst.type());
            if (typePlan == null) {
                throw new StateRejectedException("活跃实例类型不在执行计划 type_plans 中: " + inst.type());
            }
            fieldOrder = typePlan.fieldOrder();
        }

        boolean progressed = false;
        for (String fid : fieldOrder) {
            inst = ctx.findComposite(instanceId);
            if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
                break;
            }
            FieldStateSnapshot fState = DependencyPredicates.findFieldState(inst, fid);
            Integer fIdxObj = fieldIdxByIdent.get(fid);
            FieldDef fDef = fieldDefByIdent.get(fid);
            if (fState == null || fIdxObj == null || fDef == null) {
                throw new StateRejectedException("实例字段状态与类型定义不匹配: " + inst.instanceId() + "#" + fid);
            }

            if (fState.status() == FieldStatus.PENDING) {
                Map<String, BoundParam> boundParams = isR6Host
                        ? Map.of()
                        : DependencyPredicates.deriveBoundParamsAlongAncestors(ctx, inst);
                if (!DependencyPredicates.areFieldDependenciesReady(ctx, inst, typePlan, fid, boundParams)) {
                    continue;
                }
                FieldPlanEntry fPlan = typePlan != null ? typePlan.field(fid) : null;
                FieldAdvanceOutcome outcome = driver.advanceField(
                        ctx,
                        inst,
                        typeDef,
                        fIdxObj,
                        fDef,
                        typePlan,
                        fPlan,
                        boundParams
                );
                ctx.recordAdvancedField(new AdvancedFieldRecord(
                        inst.instanceId(),
                        fid,
                        inst.position() + "/" + fid,
                        outcome.action(),
                        outcome.afterStatus().label()
                ));
                progressed = true;

                // 创建子实例后立即按序深度优先深入子实例推进
                for (String childId : outcome.createdChildInstanceIds()) {
                    visitInstance(ctx, childId, driver);
                }
            } else if (fState.status() == FieldStatus.CONFIRMED) {
                // 深入已确认字段下仍处于“处理中”的子实例（跳过已完成子实例）
                if (fState.quantity() != Quantity.LIST) {
                    ExtractionResultSnapshot er = fState.result();
                    if (er != null && (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA)) {
                        if (visitInstance(ctx, er.childInstanceId(), driver)) {
                            progressed = true;
                        }
                    }
                } else {
                    for (ExtractionResultSnapshot item : fState.items()) {
                        if (item.valueKind() == ValueKind.COMPOSITE) {
                            if (visitInstance(ctx, item.childInstanceId(), driver)) {
                                progressed = true;
                            }
                        }
                    }
                }
            }
        }
        return progressed;
    }

    private static boolean completeBottomUp(ExecutionScheduleContext ctx, String instanceId) {
        InstanceSnapshot inst = ctx.findComposite(instanceId);
        if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
            return true;
        }

        boolean allChildrenDone = true;
        for (InstanceSnapshot child : ctx.findActiveChildrenOf(inst.instanceId())) {
            if (!completeBottomUp(ctx, child.instanceId())) {
                allChildrenDone = false;
            }
        }

        inst = ctx.findComposite(instanceId);
        if (inst == null || inst.voided()) {
            return true;
        }
        if (inst.status() == InstanceStatus.COMPLETED) {
            return true;
        }

        boolean allFieldsConfirmed = true;
        for (FieldStateSnapshot fState : inst.fields()) {
            if (fState.status() != FieldStatus.CONFIRMED) {
                allFieldsConfirmed = false;
                break;
            }
        }

        if (allFieldsConfirmed && allChildrenDone) {
            ctx.completeInstanceOnConnection(inst.instanceId());
            return true;
        }
        return false;
    }
}
