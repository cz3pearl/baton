package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.run.BoundParam.ValData;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.run.ExecutionScheduleContext.LandedListItem;
import me.mzj.baton.lang.run.PlanSnapshotIndex.DependencyEdge;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.ParamPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 阶段 5（步骤 5.1–5.8）唯一权威的数据完结谓词、{@code baton-plan/1} 三类依赖边解锁判定、
 * {@code params}/{@code root_params} 第 2/3 层绑定校验、向子实例传参求值与沿活跃祖先链参数推导实现
 *（严格对齐 {@code reference_unit.py} 与 {@code reference_run.py}）。
 */
public final class DependencyPredicates {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INLINE_SUBNODE_ALLOWED_KEYS = Set.of(
            "kind", "value", "empty", "instance_id", "fields", "items", "ref_target_id"
    );
    private static final List<String> INLINE_SUBNODE_PAYLOAD_KEYS = List.of(
            "value", "empty", "instance_id", "fields", "items", "ref_target_id"
    );
    private static final Set<String> TOP_VALUE_PARAM_ALLOWED_KEYS = Set.of(
            "kind", "value", "empty", "instance_id", "fields", "items"
    );
    private static final List<String> TOP_VALUE_PARAM_PAYLOAD_KEYS = List.of(
            "value", "empty", "instance_id", "fields", "items"
    );

    private DependencyPredicates() {
    }

    /**
     * {@code params} / {@code root_params} 第 2 层或第 3 层校验不通过异常（对应错误码 {@code PARAM_BINDING_INVALID}）。
     */
    public static final class ParamBindingException extends RuntimeException {
        public static final String ERROR_CODE = "PARAM_BINDING_INVALID";

        public ParamBindingException(String message) {
            super(message);
        }
    }

    /**
     * 单条向子实例传递的参数快照条目（对应 {@code unit.composite_field} 输出的 {@code child_args[*]}）。
     */
    public record ChildArgumentBinding(String param, String passingMode, ObjectNode value) {
        public ChildArgumentBinding {
            Objects.requireNonNull(param, "param");
            Objects.requireNonNull(passingMode, "passingMode");
            value = Objects.requireNonNull(value, "value").deepCopy();
        }

        @Override
        public ObjectNode value() {
            return value.deepCopy();
        }
    }

    /**
     * 向子实例求值全部传参后的绑定结果与有序快照列表。
     */
    public record ComputedChildArguments(
            Map<String, BoundParam> boundParams,
            List<ChildArgumentBinding> childArgs
    ) {
        public ComputedChildArguments {
            boundParams = Collections.unmodifiableMap(
                    new LinkedHashMap<>(Objects.requireNonNull(boundParams, "boundParams"))
            );
            childArgs = List.copyOf(Objects.requireNonNull(childArgs, "childArgs"));
        }
    }

    /**
     * 字段入边依赖三态与 {@code "暂缺"} 机械级联分类枚举（步骤 6.2，对齐 {@code reference_unit.py#_classify_field_dependencies}）。
     */
    public enum DependencyState {
        WAIT,
        CASCADE_MISSING,
        READY
    }

    /**
     * 字段入边依赖三态分类结果：当 {@code state == CASCADE_MISSING} 时携带按计划 {@code dependencies} 声明顺序命中的首个暂缺来源
     * {@code (providedBy, provideWhen)}。
     */
    public record FieldDependencyClassification(
            DependencyState state,
            String providedBy,
            String provideWhen
    ) {
        public FieldDependencyClassification {
            Objects.requireNonNull(state, "state");
            if (state == DependencyState.CASCADE_MISSING) {
                Objects.requireNonNull(providedBy, "providedBy");
                Objects.requireNonNull(provideWhen, "provideWhen");
            } else if (providedBy != null || provideWhen != null) {
                throw new IllegalArgumentException("非 CASCADE_MISSING 状态不得携带暂缺说明");
            }
        }

        public static FieldDependencyClassification waitForReady() {
            return new FieldDependencyClassification(DependencyState.WAIT, null, null);
        }

        public static FieldDependencyClassification cascadeMissing(String providedBy, String provideWhen) {
            return new FieldDependencyClassification(DependencyState.CASCADE_MISSING, providedBy, provideWhen);
        }

        public static FieldDependencyClassification ready() {
            return new FieldDependencyClassification(DependencyState.READY, null, null);
        }

        public boolean isWait() {
            return state == DependencyState.WAIT;
        }

        public boolean isCascadeMissing() {
            return state == DependencyState.CASCADE_MISSING;
        }

        public boolean isReady() {
            return state == DependencyState.READY;
        }
    }

    // =========================================================================
    // 1. 三项数据完结谓词
    // =========================================================================

    public static boolean isCompositeSubtreeDataReady(ExecutionScheduleContext ctx, InstanceSnapshot inst) {
        return isCompositeSubtreeDataReady(ctx, inst, Set.of());
    }

    /**
     * 判断活跃复合实例 {@code inst} 及其整棵复合/引用目标子树是否全部字段已确认完结（不要求 {@code inst.status == COMPLETED}）。
     */
    public static boolean isCompositeSubtreeDataReady(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            Set<String> seen
    ) {
        Objects.requireNonNull(ctx, "ctx");
        if (inst == null || inst.nodeKind() != InstanceNodeKind.COMPOSITE || inst.voided()) {
            return false;
        }
        Set<String> curSeen = seen == null ? Set.of() : seen;
        if (curSeen.contains(inst.instanceId())) {
            return true;
        }
        Set<String> nextSeen = new HashSet<>(curSeen);
        nextSeen.add(inst.instanceId());

        for (FieldStateSnapshot fRec : inst.fields()) {
            if (fRec.status() != FieldStatus.CONFIRMED) {
                return false;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er == null) {
                    continue;
                }
                if (er.status() != FieldStatus.CONFIRMED) {
                    return false;
                }
                ValueKind vk = er.valueKind();
                if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                    InstanceSnapshot child = ctx.findComposite(er.childInstanceId());
                    if (!isCompositeSubtreeDataReady(ctx, child, nextSeen)) {
                        return false;
                    }
                } else if (vk == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                        return false;
                    }
                    if (chased.isComposite()
                            && !isCompositeSubtreeDataReady(ctx, chased.compositeChild(), nextSeen)) {
                        return false;
                    }
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.status() != FieldStatus.CONFIRMED) {
                        return false;
                    }
                    ValueKind vk = it.valueKind();
                    if (vk == ValueKind.COMPOSITE) {
                        InstanceSnapshot child = ctx.findComposite(it.childInstanceId());
                        if (!isCompositeSubtreeDataReady(ctx, child, nextSeen)) {
                            return false;
                        }
                    } else if (vk == ValueKind.REF) {
                        ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                        if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                            return false;
                        }
                        if (chased.isComposite()
                                && !isCompositeSubtreeDataReady(ctx, chased.compositeChild(), nextSeen)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    /**
     * 判断实例 {@code inst} 的字段 {@code fieldIdent} 是否自身已确认且关联/引用的复合子树均完结就绪。
     */
    public static boolean isFieldValueReady(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            String fieldIdent
    ) {
        Objects.requireNonNull(ctx, "ctx");
        if (inst == null || fieldIdent == null) {
            return false;
        }
        FieldStateSnapshot fRec = findFieldState(inst, fieldIdent);
        if (fRec == null || fRec.status() != FieldStatus.CONFIRMED) {
            return false;
        }
        if (fRec.quantity() != Quantity.LIST) {
            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                return true;
            }
            if (er.status() != FieldStatus.CONFIRMED) {
                return false;
            }
            ValueKind vk = er.valueKind();
            if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                return isCompositeSubtreeDataReady(ctx, ctx.findComposite(er.childInstanceId()));
            }
            if (vk == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                    return false;
                }
                if (chased.isComposite()) {
                    return isCompositeSubtreeDataReady(ctx, chased.compositeChild());
                }
                return true;
            }
            return true;
        }

        for (ExtractionResultSnapshot it : fRec.items()) {
            if (it.status() != FieldStatus.CONFIRMED) {
                return false;
            }
            ValueKind vk = it.valueKind();
            if (vk == ValueKind.COMPOSITE) {
                if (!isCompositeSubtreeDataReady(ctx, ctx.findComposite(it.childInstanceId()))) {
                    return false;
                }
            } else if (vk == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                    return false;
                }
                if (chased.isComposite() && !isCompositeSubtreeDataReady(ctx, chased.compositeChild())) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 判断依据参数 {@code $p} 是否完结就绪（按值参数恒就绪；按引用列表参数要求每项活跃列表项子树均完结就绪）。
     */
    public static boolean isParamValueReady(ExecutionScheduleContext ctx, BoundParam boundParam) {
        Objects.requireNonNull(ctx, "ctx");
        if (boundParam == null) {
            return false;
        }
        if (BoundParam.PASSING_BY_VALUE.equals(boundParam.passingMode())) {
            return true;
        }
        for (String iid : boundParam.itemIds()) {
            ChasedActiveItem chased = ctx.chaseActiveListItem(iid);
            if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                return false;
            }
            if (chased.isComposite() && !isCompositeSubtreeDataReady(ctx, chased.compositeChild())) {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // 2. baton-plan/1 三类 dependencies 边解锁判定
    // =========================================================================

    /**
     * 检查目标字段 {@code toField} 的全部入边是否已满足解锁条件（含 R6 {@code def/core/value_type_def} 的 {@code {base}} 特例）。
     */
    public static boolean areFieldDependenciesReady(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            TypePlanEntry typePlan,
            String toField,
            Map<String, BoundParam> boundParams
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(toField, "toField");

        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(instance.type())) {
            if ("def/core/value_type_def".equals(instance.type())
                    && ("options".equals(toField) || "min_value".equals(toField) || "max_value".equals(toField))) {
                FieldStateSnapshot baseField = findFieldState(instance, "base");
                return baseField != null && baseField.status() == FieldStatus.CONFIRMED;
            }
            return true;
        }

        Objects.requireNonNull(typePlan, "静态复合宿主必须提供 typePlan");
        FieldPlanEntry tfPlan = typePlan.field(toField);
        if (tfPlan == null) {
            return false;
        }
        Map<String, BoundParam> effectiveParams = boundParams == null ? Map.of() : boundParams;

        for (DependencyEdge dep : typePlan.dependenciesToField(toField)) {
            String dk = dep.kind();
            String fk = dep.fromKind();
            List<String> fp = dep.fromPath();

            if ("动态类型".equals(dk)) {
                if (!checkPathConfirmedToEnd(ctx, instance, fp, false, false)) {
                    return false;
                }
                continue;
            }

            boolean isByRef = "引用".equals(dk);
            if ("传参".equals(dk)) {
                if ("静态复合类型".equals(tfPlan.valueKind())) {
                    TypePlanEntry targetTp = ctx.planIndex().typePlan(tfPlan.target());
                    if (targetTp == null) {
                        throw new StateRejectedException("执行计划缺少目标静态类型安排: " + tfPlan.target());
                    }
                    ParamPlanEntry pm = targetTp.param(dep.toParam());
                    if (pm == null) {
                        throw new StateRejectedException(
                                "目标类型 " + tfPlan.target() + " 缺少参数安排: " + dep.toParam()
                        );
                    }
                    isByRef = BoundParam.PASSING_BY_REF.equals(pm.passingMode());
                } else {
                    isByRef = false;
                }
            }

            if (isByRef) {
                if ("参数".equals(fk)) {
                    continue;
                }
                if (!checkPathConfirmedToEnd(ctx, instance, fp, false, true)) {
                    return false;
                }
            } else {
                if ("参数".equals(fk)) {
                    BoundParam bp = effectiveParams.get(dep.fromParam());
                    if (!isParamValueReady(ctx, bp)) {
                        return false;
                    }
                } else {
                    if (!checkPathConfirmedToEnd(ctx, instance, fp, true, true)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * 统一依赖三态/暂缺分类器（供 {@link Stage5ExecutionEngine} 第一阶段推进与 {@code run.mark_missing_temp} 不动点级联共用，
     * 严格对齐 {@code reference_unit.py#_classify_field_dependencies}）：
     * <ul>
     *   <li>若任一入边尚触及 {@code 待处理}/{@code 待引导}/{@code 受阻} -> 返回 {@link FieldDependencyClassification#waitForReady()}；</li>
     *   <li>若全部入边均已脱离三态且存在至少一条 {@code 暂缺} 阻塞入边 -> 返回按计划 {@code dependencies} 声明序命中的首条
     *       {@link FieldDependencyClassification#cascadeMissing(String, String)}；</li>
     *   <li>若全部入边均已解锁就绪（含空可选单值正常短路） -> 返回 {@link FieldDependencyClassification#ready()}。</li>
     * </ul>
     */
    public static FieldDependencyClassification classifyFieldDependencies(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instance,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            String toField
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(typePlan, "typePlan");
        Objects.requireNonNull(toField, "toField");

        FieldPlanEntry tfPlan = typePlan.field(toField);
        if (tfPlan == null) {
            return FieldDependencyClassification.waitForReady();
        }
        Map<String, BoundParam> effectiveParams = boundParams == null ? Map.of() : boundParams;
        MissingMetaPair firstMissing = null;

        for (DependencyEdge dep : typePlan.dependenciesToField(toField)) {
            String dk = dep.kind();
            String fk = dep.fromKind();
            List<String> fp = dep.fromPath();

            final EdgeTriClassification edgeCls;
            if ("动态类型".equals(dk)) {
                edgeCls = classifyPathTriOrMissing(ctx, instance, fp, false, false);
            } else {
                boolean isByRef = "引用".equals(dk);
                if ("传参".equals(dk)) {
                    if ("静态复合类型".equals(tfPlan.valueKind())) {
                        TypePlanEntry targetTp = ctx.planIndex().typePlan(tfPlan.target());
                        if (targetTp == null) {
                            throw new StateRejectedException("执行计划缺少目标静态类型安排: " + tfPlan.target());
                        }
                        ParamPlanEntry pm = targetTp.param(dep.toParam());
                        if (pm == null) {
                            throw new StateRejectedException(
                                    "目标类型 " + tfPlan.target() + " 缺少参数安排: " + dep.toParam()
                            );
                        }
                        isByRef = BoundParam.PASSING_BY_REF.equals(pm.passingMode());
                    } else {
                        isByRef = false;
                    }
                }

                if (isByRef) {
                    if ("参数".equals(fk)) {
                        edgeCls = EdgeTriClassification.ready();
                    } else {
                        edgeCls = classifyPathTriOrMissing(ctx, instance, fp, false, true);
                    }
                } else {
                    if ("参数".equals(fk)) {
                        BoundParam bp = effectiveParams.get(dep.fromParam());
                        if (isParamValueReady(ctx, bp)) {
                            edgeCls = EdgeTriClassification.ready();
                        } else if (bp == null) {
                            edgeCls = EdgeTriClassification.undecided();
                        } else {
                            MissingMetaPair pFirstMissing = null;
                            boolean pUndecided = false;
                            for (String iid : bp.itemIds()) {
                                ChasedActiveItem chased = ctx.chaseActiveListItem(iid);
                                if (chased == null || isTriUndecidedStatus(chased.extraction().status())) {
                                    pUndecided = true;
                                    break;
                                }
                                if (chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                                    if (pFirstMissing == null) {
                                        pFirstMissing = new MissingMetaPair(
                                                chased.extraction().providedBy(),
                                                chased.extraction().provideWhen()
                                        );
                                    }
                                } else if (chased.isComposite()) {
                                    EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                            ctx, chased.compositeChild(), Set.of()
                                    );
                                    if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                                        pUndecided = true;
                                        break;
                                    }
                                    if (subCls.kind() == EdgeTriKind.MISSING && pFirstMissing == null) {
                                        pFirstMissing = subCls.missingMeta();
                                    }
                                }
                            }
                            if (pUndecided) {
                                edgeCls = EdgeTriClassification.undecided();
                            } else if (pFirstMissing != null) {
                                edgeCls = EdgeTriClassification.missing(pFirstMissing);
                            } else {
                                edgeCls = EdgeTriClassification.ready();
                            }
                        }
                    } else {
                        edgeCls = classifyPathTriOrMissing(ctx, instance, fp, true, true);
                    }
                }
            }

            if (edgeCls.kind() == EdgeTriKind.UNDECIDED) {
                return FieldDependencyClassification.waitForReady();
            }
            if (edgeCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                firstMissing = edgeCls.missingMeta();
            }
        }

        if (firstMissing != null) {
            return FieldDependencyClassification.cascadeMissing(
                    firstMissing.providedBy(),
                    firstMissing.provideWhen()
            );
        }
        return FieldDependencyClassification.ready();
    }

    private enum EdgeTriKind {
        UNDECIDED,
        MISSING,
        READY
    }

    private record MissingMetaPair(String providedBy, String provideWhen) {
    }

    private record EdgeTriClassification(EdgeTriKind kind, MissingMetaPair missingMeta) {
        static EdgeTriClassification undecided() {
            return new EdgeTriClassification(EdgeTriKind.UNDECIDED, null);
        }

        static EdgeTriClassification missing(MissingMetaPair meta) {
            return new EdgeTriClassification(EdgeTriKind.MISSING, Objects.requireNonNull(meta, "meta"));
        }

        static EdgeTriClassification ready() {
            return new EdgeTriClassification(EdgeTriKind.READY, null);
        }
    }

    private static boolean isTriUndecidedStatus(FieldStatus st) {
        return st == FieldStatus.PENDING || st == FieldStatus.AWAITING_GUIDE || st == FieldStatus.BLOCKED;
    }

    private static EdgeTriClassification inspectCompositeSubtreeTriOrMissing(
            ExecutionScheduleContext ctx,
            InstanceSnapshot compInst,
            Set<String> seen
    ) {
        if (compInst == null || compInst.nodeKind() != InstanceNodeKind.COMPOSITE || compInst.voided()) {
            return EdgeTriClassification.undecided();
        }
        if (seen.contains(compInst.instanceId())) {
            return EdgeTriClassification.ready();
        }
        Set<String> nextSeen = new HashSet<>(seen);
        nextSeen.add(compInst.instanceId());

        TypePlanEntry tPlan = ctx.planIndex().typePlan(compInst.type());
        List<String> fOrder;
        if (tPlan != null) {
            fOrder = tPlan.fieldOrder();
        } else {
            fOrder = new ArrayList<>(compInst.fields().size());
            for (FieldStateSnapshot fs : compInst.fields()) {
                fOrder.add(fs.field());
            }
        }

        MissingMetaPair firstMissing = null;
        for (String fid : fOrder) {
            FieldStateSnapshot fRec = findFieldState(compInst, fid);
            if (fRec == null || isTriUndecidedStatus(fRec.status())) {
                return EdgeTriClassification.undecided();
            }
            if (fRec.status() == FieldStatus.MISSING_TEMP) {
                if (firstMissing == null) {
                    firstMissing = new MissingMetaPair(fRec.providedBy(), fRec.provideWhen());
                }
                continue;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er == null) {
                    continue;
                }
                ValueKind vk = er.valueKind();
                if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                    EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                            ctx, ctx.findComposite(er.childInstanceId()), nextSeen
                    );
                    if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                        return EdgeTriClassification.undecided();
                    }
                    if (subCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                        firstMissing = subCls.missingMeta();
                    }
                } else if (vk == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    if (chased == null || isTriUndecidedStatus(chased.extraction().status())) {
                        return EdgeTriClassification.undecided();
                    }
                    if (chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                        if (firstMissing == null) {
                            firstMissing = new MissingMetaPair(
                                    chased.extraction().providedBy(),
                                    chased.extraction().provideWhen()
                            );
                        }
                    } else if (chased.isComposite()) {
                        EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                ctx, chased.compositeChild(), nextSeen
                        );
                        if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                            return EdgeTriClassification.undecided();
                        }
                        if (subCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                            firstMissing = subCls.missingMeta();
                        }
                    }
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (isTriUndecidedStatus(it.status())) {
                        return EdgeTriClassification.undecided();
                    }
                    if (it.status() == FieldStatus.MISSING_TEMP) {
                        if (firstMissing == null) {
                            firstMissing = new MissingMetaPair(it.providedBy(), it.provideWhen());
                        }
                        continue;
                    }
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                ctx, ctx.findComposite(it.childInstanceId()), nextSeen
                        );
                        if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                            return EdgeTriClassification.undecided();
                        }
                        if (subCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                            firstMissing = subCls.missingMeta();
                        }
                    } else if (it.valueKind() == ValueKind.REF) {
                        ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                        if (chased == null || isTriUndecidedStatus(chased.extraction().status())) {
                            return EdgeTriClassification.undecided();
                        }
                        if (chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                            if (firstMissing == null) {
                                firstMissing = new MissingMetaPair(
                                        chased.extraction().providedBy(),
                                        chased.extraction().provideWhen()
                                );
                            }
                        } else if (chased.isComposite()) {
                            EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                    ctx, chased.compositeChild(), nextSeen
                            );
                            if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                                return EdgeTriClassification.undecided();
                            }
                            if (subCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                                firstMissing = subCls.missingMeta();
                            }
                        }
                    }
                }
            }
        }
        return firstMissing != null ? EdgeTriClassification.missing(firstMissing) : EdgeTriClassification.ready();
    }

    private static EdgeTriClassification classifyPathTriOrMissing(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            List<String> segs,
            boolean requireEndValueReady,
            boolean allowEmptyShortCircuit
    ) {
        if (inst == null || segs == null || segs.isEmpty()) {
            return EdgeTriClassification.undecided();
        }
        InstanceSnapshot cur = inst;
        for (int idx = 0; idx < segs.size(); idx++) {
            String seg = segs.get(idx);
            FieldStateSnapshot fRec = findFieldState(cur, seg);
            if (fRec == null || isTriUndecidedStatus(fRec.status())) {
                return EdgeTriClassification.undecided();
            }
            if (fRec.status() == FieldStatus.MISSING_TEMP) {
                return EdgeTriClassification.missing(
                        new MissingMetaPair(fRec.providedBy(), fRec.provideWhen())
                );
            }

            boolean isLast = (idx == segs.size() - 1);
            if (!isLast) {
                ExtractionResultSnapshot er = fRec.result();
                if (er == null) {
                    return allowEmptyShortCircuit
                            ? EdgeTriClassification.ready()
                            : EdgeTriClassification.undecided();
                }
                if (isTriUndecidedStatus(er.status())) {
                    return EdgeTriClassification.undecided();
                }
                if (er.status() == FieldStatus.MISSING_TEMP) {
                    return EdgeTriClassification.missing(
                            new MissingMetaPair(er.providedBy(), er.provideWhen())
                    );
                }
                if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                    cur = ctx.findComposite(er.childInstanceId());
                } else if (er.valueKind() == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    cur = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
                } else {
                    return EdgeTriClassification.undecided();
                }
                if (cur == null || cur.nodeKind() != InstanceNodeKind.COMPOSITE || cur.voided()) {
                    return EdgeTriClassification.undecided();
                }
                continue;
            }

            if (!requireEndValueReady || isFieldValueReady(ctx, cur, seg)) {
                return EdgeTriClassification.ready();
            }

            MissingMetaPair firstMissing = null;
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er == null) {
                    return EdgeTriClassification.ready();
                }
                if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                    EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                            ctx, ctx.findComposite(er.childInstanceId()), Set.of()
                    );
                    if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                        return EdgeTriClassification.undecided();
                    }
                    if (subCls.kind() == EdgeTriKind.MISSING) {
                        firstMissing = subCls.missingMeta();
                    }
                } else if (er.valueKind() == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    if (chased == null || isTriUndecidedStatus(chased.extraction().status())) {
                        return EdgeTriClassification.undecided();
                    }
                    if (chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                        firstMissing = new MissingMetaPair(
                                chased.extraction().providedBy(),
                                chased.extraction().provideWhen()
                        );
                    } else if (chased.isComposite()) {
                        EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                ctx, chased.compositeChild(), Set.of()
                        );
                        if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                            return EdgeTriClassification.undecided();
                        }
                        if (subCls.kind() == EdgeTriKind.MISSING) {
                            firstMissing = subCls.missingMeta();
                        }
                    }
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                ctx, ctx.findComposite(it.childInstanceId()), Set.of()
                        );
                        if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                            return EdgeTriClassification.undecided();
                        }
                        if (subCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                            firstMissing = subCls.missingMeta();
                        }
                    } else if (it.valueKind() == ValueKind.REF) {
                        ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                        if (chased == null || isTriUndecidedStatus(chased.extraction().status())) {
                            return EdgeTriClassification.undecided();
                        }
                        if (chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                            if (firstMissing == null) {
                                firstMissing = new MissingMetaPair(
                                        chased.extraction().providedBy(),
                                        chased.extraction().provideWhen()
                                );
                            }
                        } else if (chased.isComposite()) {
                            EdgeTriClassification subCls = inspectCompositeSubtreeTriOrMissing(
                                    ctx, chased.compositeChild(), Set.of()
                            );
                            if (subCls.kind() == EdgeTriKind.UNDECIDED) {
                                return EdgeTriClassification.undecided();
                            }
                            if (subCls.kind() == EdgeTriKind.MISSING && firstMissing == null) {
                                firstMissing = subCls.missingMeta();
                            }
                        }
                    }
                }
            }
            return firstMissing != null
                    ? EdgeTriClassification.missing(firstMissing)
                    : EdgeTriClassification.undecided();
        }
        return EdgeTriClassification.ready();
    }

    /**
     * 判断复合实例子树是否包含任何 {@code "暂缺"} 字段或列表项（供 {@code deferred_checks} 判定使用，对齐
     * {@code reference_run.py#_subtree_contains_missing_temp}）。
     */
    public static boolean subtreeContainsMissingTemp(ExecutionScheduleContext ctx, InstanceSnapshot compInst) {
        return subtreeContainsMissingTemp(ctx, compInst, Set.of());
    }

    private static boolean subtreeContainsMissingTemp(
            ExecutionScheduleContext ctx,
            InstanceSnapshot compInst,
            Set<String> seen
    ) {
        if (compInst == null || compInst.nodeKind() != InstanceNodeKind.COMPOSITE || compInst.voided()) {
            return false;
        }
        if (seen.contains(compInst.instanceId())) {
            return false;
        }
        Set<String> nextSeen = new HashSet<>(seen);
        nextSeen.add(compInst.instanceId());

        for (FieldStateSnapshot fRec : compInst.fields()) {
            if (fRec.status() == FieldStatus.MISSING_TEMP) {
                return true;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er == null) {
                    continue;
                }
                if (er.status() == FieldStatus.MISSING_TEMP) {
                    return true;
                }
                if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                    if (subtreeContainsMissingTemp(ctx, ctx.findComposite(er.childInstanceId()), nextSeen)) {
                        return true;
                    }
                } else if (er.valueKind() == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    if (chased != null && chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                        return true;
                    }
                    if (chased != null && chased.isComposite()
                            && subtreeContainsMissingTemp(ctx, chased.compositeChild(), nextSeen)) {
                        return true;
                    }
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.status() == FieldStatus.MISSING_TEMP) {
                        return true;
                    }
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        if (subtreeContainsMissingTemp(ctx, ctx.findComposite(it.childInstanceId()), nextSeen)) {
                            return true;
                        }
                    } else if (it.valueKind() == ValueKind.REF) {
                        ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                        if (chased != null && chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                            return true;
                        }
                        if (chased != null && chased.isComposite()
                                && subtreeContainsMissingTemp(ctx, chased.compositeChild(), nextSeen)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * 判断实例字段 {@code fieldIdent} 是否因自身或下层/引用目标子树含 {@code "暂缺"} 而未能完结就绪
     *（对齐 {@code reference_run.py#_field_touches_missing_temp}）。
     */
    public static boolean fieldTouchesMissingTemp(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            String fieldIdent
    ) {
        if (isFieldValueReady(ctx, inst, fieldIdent)) {
            return false;
        }
        FieldStateSnapshot fRec = findFieldState(inst, fieldIdent);
        if (fRec == null) {
            return false;
        }
        if (fRec.status() == FieldStatus.MISSING_TEMP) {
            return true;
        }
        if (fRec.status() != FieldStatus.CONFIRMED) {
            return false;
        }
        if (fRec.quantity() != Quantity.LIST) {
            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                return false;
            }
            if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                return subtreeContainsMissingTemp(ctx, ctx.findComposite(er.childInstanceId()));
            }
            if (er.valueKind() == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                if (chased != null && chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                    return true;
                }
                if (chased != null && chased.isComposite()) {
                    return subtreeContainsMissingTemp(ctx, chased.compositeChild());
                }
            }
            return false;
        }
        for (ExtractionResultSnapshot it : fRec.items()) {
            if (it.status() == FieldStatus.MISSING_TEMP) {
                return true;
            }
            if (it.valueKind() == ValueKind.COMPOSITE) {
                if (subtreeContainsMissingTemp(ctx, ctx.findComposite(it.childInstanceId()))) {
                    return true;
                }
            } else if (it.valueKind() == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                if (chased != null && chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                    return true;
                }
                if (chased != null && chased.isComposite()
                        && subtreeContainsMissingTemp(ctx, chased.compositeChild())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 判断绑定参数 {@code boundParam} 是否因按引用列表项或目标子树含 {@code "暂缺"} 而未能完结就绪
     *（对齐 {@code reference_run.py#_param_touches_missing_temp}）。
     */
    public static boolean paramTouchesMissingTemp(ExecutionScheduleContext ctx, BoundParam boundParam) {
        if (isParamValueReady(ctx, boundParam)) {
            return false;
        }
        if (boundParam != null && BoundParam.PASSING_BY_REF.equals(boundParam.passingMode())) {
            for (String iid : boundParam.itemIds()) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(iid);
                if (chased != null && chased.extraction().status() == FieldStatus.MISSING_TEMP) {
                    return true;
                }
                if (chased != null && chased.isComposite()
                        && subtreeContainsMissingTemp(ctx, chased.compositeChild())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 沿字段路径 {@code segs}（按 S8/S16 中间段均为单值复合、定义数据或单值引用，不穿过列表）逐段核对是否已确认。
     */
    public static boolean checkPathConfirmedToEnd(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            List<String> segs,
            boolean requireEndValueReady,
            boolean allowEmptyShortCircuit
    ) {
        Objects.requireNonNull(ctx, "ctx");
        if (inst == null || segs == null || segs.isEmpty()) {
            return false;
        }
        InstanceSnapshot cur = inst;
        for (int idx = 0; idx < segs.size(); idx++) {
            String seg = segs.get(idx);
            FieldStateSnapshot fRec = findFieldState(cur, seg);
            if (fRec == null || fRec.status() != FieldStatus.CONFIRMED) {
                return false;
            }
            boolean isLast = (idx == segs.size() - 1);
            if (isLast) {
                if (requireEndValueReady) {
                    return isFieldValueReady(ctx, cur, seg);
                }
                return true;
            }
            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                return allowEmptyShortCircuit;
            }
            if (er.status() != FieldStatus.CONFIRMED) {
                return false;
            }
            if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                cur = ctx.findComposite(er.childInstanceId());
            } else if (er.valueKind() == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                cur = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
            } else {
                return false;
            }
            if (cur == null || cur.nodeKind() != InstanceNodeKind.COMPOSITE || cur.voided()) {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // 3. params / root_params 第 2 层与第 3 层校验绑定
    // =========================================================================

    /**
     * 第 2 层校验 {@code params} / {@code root_params} 的纯 JSON 形态与词法；不合规抛 {@link ParamBindingException}。
     */
    public static void validateParamsLayer2(JsonNode rawParams) {
        if (rawParams == null || !rawParams.isObject() || rawParams.isEmpty()) {
            throw paramInvalid("params 必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : rawParams.properties()) {
            String pIdent = entry.getKey();
            JsonNode pNode = entry.getValue();
            if (!LexChars.isIdentifier(pIdent)) {
                throw paramInvalid("参数标识符词法不合法: " + pIdent);
            }
            if (pNode == null || !pNode.isObject() || pNode.isEmpty()) {
                throw paramInvalid("参数绑定节点必须是非空对象: " + pIdent);
            }
            for (Map.Entry<String, JsonNode> sub : pNode.properties()) {
                String k = sub.getKey();
                JsonNode v = sub.getValue();
                if (v == null || v.isNull() || (v.isObject() && v.isEmpty())) {
                    throw paramInvalid("参数绑定属性值不能为 null 或空对象: " + pIdent + "." + k);
                }
                if (v.isArray() && v.isEmpty() && !"item_ids".equals(k) && !"items".equals(k)) {
                    throw paramInvalid("参数绑定不允许空数组: " + pIdent + "." + k);
                }
            }

            JsonNode kindNode = pNode.get("kind");
            if (kindNode == null || !kindNode.isTextual()) {
                throw paramInvalid("参数绑定缺少字符串 kind: " + pIdent);
            }
            String pkind = kindNode.textValue();
            if ("ref_list".equals(pkind)) {
                if (pNode.size() != 2 || !pNode.has("item_ids")) {
                    throw paramInvalid("ref_list 参数绑定键集合必须精确为 {kind, item_ids}: " + pIdent);
                }
                JsonNode iids = pNode.get("item_ids");
                if (!iids.isArray()) {
                    throw paramInvalid("ref_list.item_ids 必须是数组: " + pIdent);
                }
                Set<String> seenIds = new HashSet<>();
                for (int i = 0; i < iids.size(); i++) {
                    JsonNode elem = iids.get(i);
                    if (elem == null
                            || !elem.isTextual()
                            || !LexChars.isInstanceId(elem.textValue())
                            || !seenIds.add(elem.textValue())) {
                        throw paramInvalid("ref_list.item_ids 元素不合法或存在重复: " + pIdent);
                    }
                }
            } else if ("value".equals(pkind)) {
                Iterator<String> names = pNode.fieldNames();
                while (names.hasNext()) {
                    String k = names.next();
                    if (!TOP_VALUE_PARAM_ALLOWED_KEYS.contains(k)) {
                        throw paramInvalid("value 参数绑定包含未知键: " + k);
                    }
                }
                int payloadCount = 0;
                for (String pk : TOP_VALUE_PARAM_PAYLOAD_KEYS) {
                    if (pNode.has(pk)) {
                        payloadCount++;
                    }
                }
                if (payloadCount != 1) {
                    throw paramInvalid("value 参数绑定必须恰好包含一个载荷键: " + pIdent);
                }
                validateInlineValueSubnodeLayer2(pNode, false);
            } else {
                throw paramInvalid("未知的参数绑定 kind: " + pkind);
            }
        }
    }

    private static void validateInlineValueSubnodeLayer2(JsonNode node, boolean allowPlainStr) {
        if (allowPlainStr && node != null && node.isTextual()) {
            if (node.textValue().isEmpty()) {
                throw paramInvalid("内联列表字符串元素不能为空串");
            }
            return;
        }
        if (node == null || !node.isObject() || node.isEmpty()) {
            throw paramInvalid("内联参数子节点必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            String k = e.getKey();
            JsonNode v = e.getValue();
            if (!INLINE_SUBNODE_ALLOWED_KEYS.contains(k)) {
                throw paramInvalid("内联参数子节点含未知键: " + k);
            }
            if (v == null || v.isNull() || (v.isObject() && v.isEmpty())) {
                throw paramInvalid("内联参数子节点属性不能为 null 或空对象: " + k);
            }
            if (v.isArray() && v.isEmpty() && !"items".equals(k)) {
                throw paramInvalid("内联参数子节点不允许空数组: " + k);
            }
        }
        String kind = null;
        if (node.has("kind")) {
            JsonNode kNode = node.get("kind");
            if (!kNode.isTextual()
                    || (!"value".equals(kNode.textValue()) && !"ref".equals(kNode.textValue()))) {
                throw paramInvalid("内联参数子节点 kind 取值不合法");
            }
            kind = kNode.textValue();
        }

        String payloadKey = null;
        for (String pk : INLINE_SUBNODE_PAYLOAD_KEYS) {
            if (node.has(pk)) {
                if (payloadKey != null) {
                    throw paramInvalid("内联参数子节点不能包含多个载荷键");
                }
                payloadKey = pk;
            }
        }
        if (payloadKey == null) {
            throw paramInvalid("内联参数子节点缺少载荷键");
        }
        if ("ref".equals(kind) && !"ref_target_id".equals(payloadKey) && !"empty".equals(payloadKey)) {
            throw paramInvalid("kind=='ref' 仅允许携带 ref_target_id 或 empty");
        }

        switch (payloadKey) {
            case "ref_target_id" -> {
                JsonNode n = node.get("ref_target_id");
                if (!n.isTextual() || !LexChars.isInstanceId(n.textValue())) {
                    throw paramInvalid("ref_target_id 词法不合法");
                }
            }
            case "value" -> {
                if (!node.get("value").isTextual()) {
                    throw paramInvalid("value 必须为字符串");
                }
            }
            case "empty" -> {
                JsonNode n = node.get("empty");
                if (!n.isBoolean() || !n.booleanValue()) {
                    throw paramInvalid("empty 必须为布尔值 true");
                }
            }
            case "instance_id" -> {
                JsonNode n = node.get("instance_id");
                if (!n.isTextual() || !LexChars.isInstanceId(n.textValue())) {
                    throw paramInvalid("instance_id 词法不合法");
                }
            }
            case "fields" -> {
                JsonNode fdict = node.get("fields");
                if (!fdict.isObject() || fdict.isEmpty()) {
                    throw paramInvalid("fields 必须是非空对象");
                }
                for (Map.Entry<String, JsonNode> fe : fdict.properties()) {
                    if (!LexChars.isIdentifier(fe.getKey())) {
                        throw paramInvalid("内联 fields 字段标识符不合法: " + fe.getKey());
                    }
                    validateInlineValueSubnodeLayer2(fe.getValue(), false);
                }
            }
            case "items" -> {
                JsonNode items = node.get("items");
                if (!items.isArray()) {
                    throw paramInvalid("items 必须是数组");
                }
                for (int i = 0; i < items.size(); i++) {
                    validateInlineValueSubnodeLayer2(items.get(i), true);
                }
            }
            default -> throw new IllegalStateException("未处理的载荷键: " + payloadKey);
        }
    }

    /**
     * 第 3 层对照目标类型 {@link CompositeTypeDef#params()} 与 {@link TypePlanEntry#params()} 核对参数绑定语义与完结性，
     * 返回按参数声明顺序排列的不可变 {@code Map<String, BoundParam>}。
     */
    public static Map<String, BoundParam> validateAndBindParamsLayer3(
            ExecutionScheduleContext ctx,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            ObjectNode rawParams
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(typeDef, "typeDef");
        Objects.requireNonNull(typePlan, "typePlan");

        ObjectNode effectiveRaw = rawParams == null ? NF.objectNode() : rawParams;
        List<ParamPlanEntry> planParams = typePlan.params();
        if (effectiveRaw.size() != planParams.size()) {
            throw paramInvalid("传入参数集合与目标类型声明参数不匹配");
        }
        for (ParamPlanEntry pm : planParams) {
            if (!effectiveRaw.has(pm.identifier())) {
                throw paramInvalid("缺少目标类型声明的参数: " + pm.identifier());
            }
        }

        Map<String, ParamDef> defParamsById = new HashMap<>(typeDef.params().size());
        for (ParamDef p : typeDef.params()) {
            defParamsById.put(p.identifier().value(), p);
        }

        Map<String, BoundParam> bound = new LinkedHashMap<>(planParams.size());
        for (ParamPlanEntry pm : planParams) {
            String pid = pm.identifier();
            Quantity pq = pm.quantity();
            String pty = pm.type();
            String pmode = pm.passingMode();
            ParamDef pDef = defParamsById.get(pid);
            if (pDef == null) {
                throw new StateRejectedException("执行计划参数与类型库定义不一致: " + typePlan.type() + "$" + pid);
            }
            JsonNode pNode = effectiveRaw.get(pid);
            if (pNode == null || !pNode.isObject()) {
                throw paramInvalid("参数绑定必须是对象: " + pid);
            }

            if (BoundParam.PASSING_BY_REF.equals(pmode)) {
                if (!"ref_list".equals(optionalText(pNode, "kind"))
                        || pq != Quantity.LIST
                        || !pNode.has("item_ids")
                        || !pNode.get("item_ids").isArray()) {
                    throw paramInvalid("按引用列表参数必须使用 ref_list 绑定: " + pid);
                }
                JsonNode iidsNode = pNode.get("item_ids");
                List<String> itemIds = new ArrayList<>(iidsNode.size());
                Set<String> seenIds = new HashSet<>();
                ArrayNode snapArr = NF.arrayNode();
                for (int i = 0; i < iidsNode.size(); i++) {
                    JsonNode elem = iidsNode.get(i);
                    if (elem == null || !elem.isTextual()) {
                        throw paramInvalid("ref_list.item_ids 元素必须是字符串: " + pid);
                    }
                    String iid = elem.textValue();
                    if (!seenIds.add(iid) || iid.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                        throw paramInvalid("ref_list.item_ids 重复或长度越界: " + iid);
                    }
                    LandedListItem landed = ctx.findActiveListItem(iid);
                    if (landed == null) {
                        throw paramInvalid("按引用参数目标列表项在本执行中不存在或已作废: " + iid);
                    }
                    String elemTy = ctx.resolveUltimateActiveListItemType(iid);
                    if (!pty.equals(elemTy)) {
                        throw paramInvalid("按引用列表项元素类型 (" + elemTy + ") 与参数类型 (" + pty + ") 不一致");
                    }
                    itemIds.add(iid);
                    snapArr.add(iid);
                }
                ObjectNode snap = NF.objectNode();
                snap.put("kind", "ref_list");
                snap.set("item_ids", snapArr);
                bound.put(pid, BoundParam.byRef(pid, pDef.name(), pty, itemIds, snap));
                continue;
            }

            // passing_mode == "按值"
            if (!"value".equals(optionalText(pNode, "kind"))) {
                throw paramInvalid("按值参数必须使用 kind=='value' 绑定: " + pid);
            }

            if (pq == Quantity.LIST) {
                if (!pNode.has("items") || !pNode.get("items").isArray()) {
                    throw paramInvalid("按值列表参数必须包含 items 数组: " + pid);
                }
                JsonNode rawItems = pNode.get("items");
                if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(pty)) {
                    List<String> vals = new ArrayList<>(rawItems.size());
                    ArrayNode snapItems = NF.arrayNode();
                    for (int i = 0; i < rawItems.size(); i++) {
                        JsonNode it = rawItems.get(i);
                        String vStr = extractScalarLiteralString(it);
                        if (vStr == null || !InstRuntimeService.isBuiltinLiteralValueValid(pty, vStr, false)) {
                            throw paramInvalid("按值列表参数字面量不合规范: " + pid);
                        }
                        vals.add(vStr);
                        snapItems.add(vStr);
                    }
                    ObjectNode snap = NF.objectNode();
                    snap.put("kind", "value");
                    snap.set("items", snapItems);
                    bound.put(pid, BoundParam.byValue(
                            pid, pDef.name(), Quantity.LIST, pty, new ValData.ValListVal(pty, vals), snap
                    ));
                } else {
                    List<ValData> compItems = new ArrayList<>(rawItems.size());
                    ArrayNode snapItems = NF.arrayNode();
                    for (int i = 0; i < rawItems.size(); i++) {
                        ValData cb = validateAndBindSingleCompValue(ctx, pty, rawItems.get(i));
                        compItems.add(cb);
                        snapItems.add(compBoundToParamSubsnapshot(cb));
                    }
                    ObjectNode snap = NF.objectNode();
                    snap.put("kind", "value");
                    snap.set("items", snapItems);
                    bound.put(pid, BoundParam.byValue(
                            pid, pDef.name(), Quantity.LIST, pty, new ValData.CompListVal(pty, compItems), snap
                    ));
                }
            } else {
                if (pNode.has("items")) {
                    throw paramInvalid("非列表参数不能包含 items: " + pid);
                }
                if (pNode.has("empty")) {
                    JsonNode emptyNode = pNode.get("empty");
                    if (pq != Quantity.OPTIONAL || !emptyNode.isBoolean() || !emptyNode.booleanValue()) {
                        throw paramInvalid("仅可选参数允许绑定 empty:true: " + pid);
                    }
                    ObjectNode snap = NF.objectNode();
                    snap.put("kind", "value");
                    snap.put("empty", true);
                    bound.put(pid, BoundParam.byValue(
                            pid, pDef.name(), Quantity.OPTIONAL, pty, new ValData.EmptyVal(pty), snap
                    ));
                } else if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(pty)) {
                    String vStr = optionalText(pNode, "value");
                    if (vStr == null || !InstRuntimeService.isBuiltinLiteralValueValid(pty, vStr, false)) {
                        throw paramInvalid("按值标量参数字面量不合规范: " + pid);
                    }
                    ObjectNode snap = NF.objectNode();
                    snap.put("kind", "value");
                    snap.put("value", vStr);
                    bound.put(pid, BoundParam.byValue(
                            pid, pDef.name(), pq, pty, new ValData.LiteralVal(pty, vStr), snap
                    ));
                } else {
                    ValData cb = validateAndBindSingleCompValue(ctx, pty, pNode);
                    ObjectNode subSnap = compBoundToParamSubsnapshot(cb);
                    ObjectNode snap = NF.objectNode();
                    snap.put("kind", "value");
                    for (Map.Entry<String, JsonNode> e : subSnap.properties()) {
                        snap.set(e.getKey(), e.getValue());
                    }
                    bound.put(pid, BoundParam.byValue(pid, pDef.name(), pq, pty, cb, snap));
                }
            }
        }
        return Collections.unmodifiableMap(bound);
    }

    private static ValData validateAndBindSingleCompValue(
            ExecutionScheduleContext ctx,
            String expectedType,
            JsonNode node
    ) {
        if (node == null || !node.isObject()) {
            throw paramInvalid("复合参数值必须是 JSON 对象");
        }
        if (node.has("instance_id")) {
            String cid = optionalText(node, "instance_id");
            if (cid == null || cid.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                throw paramInvalid("复合参数 instance_id 不合法: " + cid);
            }
            InstanceSnapshot cInst = ctx.findComposite(cid);
            if (cInst == null
                    || cInst.voided()
                    || !expectedType.equals(cInst.type())
                    || !isCompositeSubtreeDataReady(ctx, cInst)) {
                throw paramInvalid("复合参数目标实例不存在、类型不符或子树尚未完结: " + cid);
            }
            return new ValData.InstCompVal(expectedType, cid);
        }
        if (node.has("fields")) {
            JsonNode fieldsNode = node.get("fields");
            if (!fieldsNode.isObject()) {
                throw paramInvalid("内联复合参数 fields 必须是对象");
            }
            return validateAndBindInlineComposite(ctx, expectedType, (ObjectNode) fieldsNode);
        }
        throw paramInvalid("复合参数值必须提供 instance_id 或 fields");
    }

    private static ValData.InlineCompVal validateAndBindInlineComposite(
            ExecutionScheduleContext ctx,
            String typeName,
            ObjectNode rawFields
    ) {
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(typeName)) {
            throw paramInvalid("内联复合参数类型不能为 R6 内置定义类型: " + typeName);
        }
        CompositeTypeDef compDef = ctx.getCompositeTypeDef(typeName);
        if (compDef == null) {
            throw paramInvalid("未找到内联复合参数类型定义: " + typeName);
        }
        if (rawFields.size() != compDef.fields().size()) {
            throw paramInvalid("内联复合参数字段集合与类型定义不匹配: " + typeName);
        }
        for (FieldDef fDef : compDef.fields()) {
            if (!rawFields.has(fDef.identifier().value())) {
                throw paramInvalid("内联复合参数缺少字段: " + fDef.identifier().value());
            }
        }

        Map<String, ValData> parsedFields = new LinkedHashMap<>(compDef.fields().size());
        for (FieldDef fDef : compDef.fields()) {
            String fid = fDef.identifier().value();
            Quantity fq = fDef.quantity();
            JsonNode subNode = rawFields.get(fid);
            if (subNode == null || !subNode.isObject()) {
                throw paramInvalid("内联复合字段值必须是对象: " + fid);
            }

            RefTarget rt = fDef.refTarget();
            if (rt != null) {
                if (rt.param()) {
                    throw paramInvalid("内联复合对象不支持引用参数目标: " + fid);
                }
                if (fq == Quantity.LIST) {
                    if (!subNode.has("items") || !subNode.get("items").isArray()) {
                        throw paramInvalid("内联引用列表字段必须提供 items: " + fid);
                    }
                    JsonNode itemsArr = subNode.get("items");
                    List<String> refIds = new ArrayList<>(itemsArr.size());
                    for (int i = 0; i < itemsArr.size(); i++) {
                        JsonNode rIt = itemsArr.get(i);
                        String rid = (rIt != null && rIt.isObject()) ? optionalText(rIt, "ref_target_id") : null;
                        if (rid == null || rid.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                            throw paramInvalid("内联引用列表项缺少合法 ref_target_id: " + fid);
                        }
                        verifyActiveReadyRefTargetInExec(ctx, rid);
                        refIds.add(rid);
                    }
                    checkListSpecBounds(fDef.listSpec(), refIds.size(), fid);
                    parsedFields.put(fid, new ValData.RefListVal(refIds));
                } else {
                    if (subNode.has("empty")) {
                        JsonNode emp = subNode.get("empty");
                        if (fq == Quantity.REQUIRED || !emp.isBoolean() || !emp.booleanValue()) {
                            throw paramInvalid("必填内联引用字段不能为 empty: " + fid);
                        }
                        parsedFields.put(fid, new ValData.EmptyVal(null));
                    } else if (subNode.has("ref_target_id")) {
                        String rid = optionalText(subNode, "ref_target_id");
                        if (rid == null || rid.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                            throw paramInvalid("内联单值引用 ref_target_id 不合法: " + fid);
                        }
                        verifyActiveReadyRefTargetInExec(ctx, rid);
                        parsedFields.put(fid, new ValData.RefSingleVal(rid));
                    } else {
                        throw paramInvalid("内联引用字段必须提供 ref_target_id 或 empty: " + fid);
                    }
                }
                continue;
            }

            String ft = fDef.type().format();
            if (ft.startsWith("{") || InstRuntimeService.DEF_TYPES.contains(ft)) {
                throw paramInvalid("内联复合对象不支持动态类型或定义字段: " + fid);
            }

            if (fq == Quantity.LIST) {
                if (!subNode.has("items") || !subNode.get("items").isArray()) {
                    throw paramInvalid("内联列表字段必须提供 items: " + fid);
                }
                JsonNode rawItems = subNode.get("items");
                checkListSpecBounds(fDef.listSpec(), rawItems.size(), fid);
                if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(ft)) {
                    List<String> vals = new ArrayList<>(rawItems.size());
                    for (int i = 0; i < rawItems.size(); i++) {
                        String vStr = extractScalarLiteralString(rawItems.get(i));
                        if (vStr == null || !InstRuntimeService.isBuiltinLiteralValueValid(ft, vStr, false)) {
                            throw paramInvalid("内联值列表元素字面量不合法: " + fid);
                        }
                        vals.add(vStr);
                    }
                    parsedFields.put(fid, new ValData.ValListVal(ft, vals));
                } else {
                    List<ValData> compItems = new ArrayList<>(rawItems.size());
                    for (int i = 0; i < rawItems.size(); i++) {
                        compItems.add(validateAndBindSingleCompValue(ctx, ft, rawItems.get(i)));
                    }
                    parsedFields.put(fid, new ValData.CompListVal(ft, compItems));
                }
            } else {
                if (subNode.has("empty")) {
                    JsonNode emp = subNode.get("empty");
                    if (fq == Quantity.REQUIRED || !emp.isBoolean() || !emp.booleanValue()) {
                        throw paramInvalid("必填内联字段不能为 empty: " + fid);
                    }
                    parsedFields.put(fid, new ValData.EmptyVal(ft));
                } else if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(ft)) {
                    String vStr = optionalText(subNode, "value");
                    if (vStr == null || !InstRuntimeService.isBuiltinLiteralValueValid(ft, vStr, false)) {
                        throw paramInvalid("内联标量字段字面量不合法: " + fid);
                    }
                    parsedFields.put(fid, new ValData.LiteralVal(ft, vStr));
                } else {
                    parsedFields.put(fid, validateAndBindSingleCompValue(ctx, ft, subNode));
                }
            }
        }
        return new ValData.InlineCompVal(typeName, parsedFields);
    }

    private static void verifyActiveReadyRefTargetInExec(ExecutionScheduleContext ctx, String refTargetId) {
        ChasedActiveItem chased = ctx.chaseActiveListItem(refTargetId);
        if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
            throw paramInvalid("内联引用目标在本执行中不存在、已作废或未确认: " + refTargetId);
        }
        if (chased.isComposite() && !isCompositeSubtreeDataReady(ctx, chased.compositeChild())) {
            throw paramInvalid("内联引用目标复合子实例尚未完结: " + refTargetId);
        }
    }

    private static void checkListSpecBounds(ListSpec ls, int count, String fid) {
        if (ls == null) {
            return;
        }
        if (count < ls.minItems() || (ls.maxItems() != null && count > ls.maxItems())) {
            throw paramInvalid("内联列表字段项数不满足 list_spec 约束: " + fid);
        }
    }

    public static ObjectNode compBoundToParamSubsnapshot(ValData cb) {
        if (cb instanceof ValData.InstCompVal instComp) {
            ObjectNode out = NF.objectNode();
            out.put("instance_id", instComp.instanceId());
            return out;
        }
        if (cb instanceof ValData.InlineCompVal inlineComp) {
            ObjectNode fOut = NF.objectNode();
            for (Map.Entry<String, ValData> entry : inlineComp.fields().entrySet()) {
                String fk = entry.getKey();
                ValData fv = entry.getValue();
                ObjectNode fieldObj = NF.objectNode();
                if (fv instanceof ValData.EmptyVal) {
                    fieldObj.put("empty", true);
                } else if (fv instanceof ValData.LiteralVal lit) {
                    fieldObj.put("value", lit.value());
                } else if (fv instanceof ValData.RefSingleVal refSingle) {
                    fieldObj.put("ref_target_id", refSingle.refTargetId());
                } else if (fv instanceof ValData.RefListVal refList) {
                    ArrayNode arr = NF.arrayNode();
                    for (String rid : refList.itemIds()) {
                        ObjectNode rObj = NF.objectNode();
                        rObj.put("ref_target_id", rid);
                        arr.add(rObj);
                    }
                    fieldObj.set("items", arr);
                } else if (fv instanceof ValData.ValListVal valList) {
                    ArrayNode arr = NF.arrayNode();
                    for (String s : valList.items()) {
                        arr.add(s);
                    }
                    fieldObj.set("items", arr);
                } else if (fv instanceof ValData.CompListVal compList) {
                    ArrayNode arr = NF.arrayNode();
                    for (ValData x : compList.items()) {
                        arr.add(compBoundToParamSubsnapshot(x));
                    }
                    fieldObj.set("items", arr);
                } else {
                    fieldObj = compBoundToParamSubsnapshot(fv);
                }
                fOut.set(fk, fieldObj);
            }
            ObjectNode out = NF.objectNode();
            out.set("fields", fOut);
            return out;
        }
        throw new IllegalArgumentException("预期 InstCompVal 或 InlineCompVal，实际为: " + cb);
    }

    // =========================================================================
    // 4. 向子实例求值传参（computeChildArguments）与沿活跃祖先链推导参数（deriveBoundParamsAlongAncestors）
    // =========================================================================

    /**
     * 按子类型 {@code params} 声明顺序计算传入参数，返回绑定后的 {@code BoundParam} 映射与有序快照列表。
     */
    public static ComputedChildArguments computeChildArguments(
            ExecutionScheduleContext ctx,
            InstanceSnapshot parentInst,
            CompositeTypeDef parentTypeDef,
            Map<String, BoundParam> parentBoundParams,
            FieldDef fieldDef,
            TypePlanEntry childTypePlan
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(parentInst, "parentInst");
        Objects.requireNonNull(parentTypeDef, "parentTypeDef");
        Objects.requireNonNull(fieldDef, "fieldDef");
        Objects.requireNonNull(childTypePlan, "childTypePlan");

        CompositeTypeDef childTypeDef = ctx.requireCompositeTypeDef(childTypePlan.type());
        Map<String, String> argExprByParam = new HashMap<>(fieldDef.arguments().size());
        for (ArgumentDef arg : fieldDef.arguments()) {
            argExprByParam.put(arg.param().value(), arg.value());
        }
        Map<String, BoundParam> effectiveParentParams = parentBoundParams == null ? Map.of() : parentBoundParams;

        ObjectNode rawChildParams = NF.objectNode();
        List<ChildArgumentBinding> childArgsOut = new ArrayList<>(childTypePlan.params().size());

        for (ParamPlanEntry pm : childTypePlan.params()) {
            String pid = pm.identifier();
            Quantity pq = pm.quantity();
            String pmode = pm.passingMode();
            String argText = argExprByParam.get(pid);
            if (argText == null) {
                throw new StateRejectedException(
                        "父字段 " + parentInst.type() + "#" + fieldDef.identifier().value()
                                + " 缺少传参条目: $" + pid
                );
            }
            ValueNode ast = ValueParser.parseArgValue(argText);
            ObjectNode pSnap;
            if (ast instanceof ValueNode.LiteralNode litNode) {
                pSnap = buildLiteralArgSnapshot(litNode.value());
            } else if (ast instanceof ValueNode.NameValue nameVal) {
                List<String> segs = nameVal.segments();
                if (BoundParam.PASSING_BY_REF.equals(pmode)) {
                    List<String> iids = evalArgPathByRef(ctx, parentInst, effectiveParentParams, segs);
                    pSnap = NF.objectNode();
                    pSnap.put("kind", "ref_list");
                    ArrayNode arr = NF.arrayNode();
                    for (String iid : iids) {
                        arr.add(iid);
                    }
                    pSnap.set("item_ids", arr);
                } else {
                    pSnap = evalArgPathByValue(ctx, parentInst, effectiveParentParams, segs, pq);
                }
            } else {
                throw new StateRejectedException("传参的值不允许出现类型字面量（S8）: " + argText);
            }

            rawChildParams.set(pid, pSnap);
            childArgsOut.add(new ChildArgumentBinding(pid, pmode, pSnap));
        }

        Map<String, BoundParam> childBound = validateAndBindParamsLayer3(
                ctx,
                childTypeDef,
                childTypePlan,
                rawChildParams
        );
        return new ComputedChildArguments(childBound, childArgsOut);
    }

    /**
     * 在当前运行态下沿活跃祖先链推导目标实例的 {@code Map<String, BoundParam>}
     *（R6 内置复合实例无依据参数，直接返回空映射；根实例默认使用空入口参数 {@code {}}）。
     */
    public static Map<String, BoundParam> deriveBoundParamsAlongAncestors(
            ExecutionScheduleContext ctx,
            InstanceSnapshot targetInst
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(targetInst, "targetInst");
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(targetInst.type())) {
            return Map.of();
        }
        Map<String, Map<String, BoundParam>> all = deriveAllBoundParamsAlongAncestors(ctx, targetInst, null);
        return all.get(targetInst.instanceId());
    }

    /**
     * 从 {@code targetInst} 所在活跃树的根实例绑定 {@code rootParamsRaw}，并沿活跃祖先链向下逐级推导各层 {@code boundParams}。
     */
    public static Map<String, Map<String, BoundParam>> deriveAllBoundParamsAlongAncestors(
            ExecutionScheduleContext ctx,
            InstanceSnapshot targetInst,
            ObjectNode rootParamsRaw
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(targetInst, "targetInst");

        List<InstanceSnapshot> chain = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        InstanceSnapshot cur = targetInst;
        while (cur != null) {
            if (!visited.add(cur.instanceId())) {
                throw new StateRejectedException("实例父链存在环: " + cur.instanceId());
            }
            chain.add(cur);
            String pid = cur.parentInstanceId();
            if (pid != null) {
                cur = ctx.findComposite(pid);
                if (cur == null) {
                    throw new StateRejectedException("未找到父复合实例: " + pid);
                }
            } else {
                cur = null;
            }
        }
        Collections.reverse(chain);

        InstanceSnapshot rootInst = chain.get(0);
        CompositeTypeDef rootDef = ctx.requireCompositeTypeDef(rootInst.type());
        TypePlanEntry rootTp = ctx.planIndex().typePlan(rootInst.type());
        if (rootTp == null) {
            throw new StateRejectedException("根实例类型不在执行计划 type_plans 中: " + rootInst.type());
        }

        Map<String, Map<String, BoundParam>> paramsByInst = new LinkedHashMap<>(chain.size());
        paramsByInst.put(
                rootInst.instanceId(),
                validateAndBindParamsLayer3(ctx, rootDef, rootTp, rootParamsRaw)
        );

        for (int idx = 0; idx < chain.size() - 1; idx++) {
            InstanceSnapshot pInst = chain.get(idx);
            InstanceSnapshot cInst = chain.get(idx + 1);
            CompositeTypeDef pDef = ctx.requireCompositeTypeDef(pInst.type());
            FieldDef pfDef = findDeclaredField(pDef, cInst.parentField());
            if (pfDef == null) {
                throw new StateRejectedException(
                        "父实例类型 " + pInst.type() + " 中未找到字段: " + cInst.parentField()
                );
            }
            TypePlanEntry cTp = ctx.planIndex().typePlan(cInst.type());
            if (cTp == null) {
                throw new StateRejectedException("子实例类型不在执行计划 type_plans 中: " + cInst.type());
            }
            ComputedChildArguments computed = computeChildArguments(
                    ctx,
                    pInst,
                    pDef,
                    paramsByInst.get(pInst.instanceId()),
                    pfDef,
                    cTp
            );
            paramsByInst.put(cInst.instanceId(), computed.boundParams());
        }
        return Collections.unmodifiableMap(paramsByInst);
    }

    // ==================== 传参路径求值辅助 ====================

    private static ObjectNode buildLiteralArgSnapshot(LiteralValue litVal) {
        ObjectNode pSnap = NF.objectNode();
        pSnap.put("kind", "value");
        if (litVal instanceof LiteralValue.SetLiteral setLit) {
            ArrayNode elems = NF.arrayNode();
            for (LiteralValue elem : setLit.elements()) {
                elems.add(extractRuntimeLiteralString(elem));
            }
            pSnap.set("items", elems);
        } else {
            pSnap.put("value", extractRuntimeLiteralString(litVal));
        }
        return pSnap;
    }

    private static String extractRuntimeLiteralString(LiteralValue lit) {
        if (lit instanceof LiteralValue.TextLiteral txt) {
            return txt.value();
        }
        return lit.format();
    }

    private static List<String> evalArgPathByRef(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            Map<String, BoundParam> parentBoundParams,
            List<String> segs
    ) {
        String head = segs.get(0);
        if (head.startsWith("$")) {
            BoundParam bp = parentBoundParams.get(head.substring(1));
            if (bp == null) {
                throw new StateRejectedException("未找到父实例绑定参数: " + head);
            }
            if (segs.size() == 1) {
                if (!BoundParam.PASSING_BY_REF.equals(bp.passingMode())) {
                    throw new StateRejectedException("单段按引用转交参数必须为按引用列表参数: " + head);
                }
                return bp.itemIds();
            }
            ValData vd = bp.valData();
            if (vd instanceof ValData.EmptyVal) {
                return List.of();
            }
            if (vd instanceof ValData.InstCompVal instComp) {
                return walkInstPathForRefIds(ctx, ctx.findComposite(instComp.instanceId()), segs.subList(1, segs.size()));
            }
            if (vd instanceof ValData.InlineCompVal inlineComp) {
                return walkInlinePathForRefIds(ctx, inlineComp, segs.subList(1, segs.size()));
            }
            return List.of();
        }
        return walkInstPathForRefIds(ctx, inst, segs);
    }

    private static List<String> walkInstPathForRefIds(
            ExecutionScheduleContext ctx,
            InstanceSnapshot curInst,
            List<String> segs
    ) {
        InstanceSnapshot cur = curInst;
        for (int idx = 0; idx < segs.size(); idx++) {
            if (cur == null) {
                return List.of();
            }
            FieldStateSnapshot fRec = findFieldState(cur, segs.get(idx));
            if (fRec == null) {
                return List.of();
            }
            if (idx == segs.size() - 1) {
                List<String> ids = new ArrayList<>(fRec.items().size());
                for (ExtractionResultSnapshot it : fRec.items()) {
                    ids.add(it.itemId());
                }
                return ids;
            }
            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                return List.of();
            }
            if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                cur = ctx.findComposite(er.childInstanceId());
            } else if (er.valueKind() == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                cur = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
            } else {
                return List.of();
            }
        }
        return List.of();
    }

    private static List<String> walkInlinePathForRefIds(
            ExecutionScheduleContext ctx,
            ValData.InlineCompVal inlineCb,
            List<String> segs
    ) {
        ValData.InlineCompVal curCb = inlineCb;
        for (int idx = 0; idx < segs.size(); idx++) {
            ValData fv = curCb.fields().get(segs.get(idx));
            if (fv == null) {
                return List.of();
            }
            if (idx == segs.size() - 1) {
                if (fv instanceof ValData.RefListVal refList) {
                    return refList.itemIds();
                }
                if (fv instanceof ValData.CompListVal compList) {
                    List<String> ids = new ArrayList<>();
                    for (ValData x : compList.items()) {
                        if (x instanceof ValData.InstCompVal ic) {
                            ids.add(ic.instanceId());
                        }
                    }
                    return ids;
                }
                return List.of();
            }
            if (fv instanceof ValData.EmptyVal) {
                return List.of();
            }
            if (fv instanceof ValData.InstCompVal ic) {
                return walkInstPathForRefIds(
                        ctx,
                        ctx.findComposite(ic.instanceId()),
                        segs.subList(idx + 1, segs.size())
                );
            }
            if (fv instanceof ValData.RefSingleVal rs) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(rs.refTargetId());
                InstanceSnapshot ult = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
                return walkInstPathForRefIds(ctx, ult, segs.subList(idx + 1, segs.size()));
            }
            if (fv instanceof ValData.InlineCompVal nextInline) {
                curCb = nextInline;
            } else {
                return List.of();
            }
        }
        return List.of();
    }

    private static ObjectNode evalArgPathByValue(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            Map<String, BoundParam> parentBoundParams,
            List<String> segs,
            Quantity targetParamQty
    ) {
        String head = segs.get(0);
        if (head.startsWith("$")) {
            BoundParam bp = parentBoundParams.get(head.substring(1));
            if (bp == null) {
                throw new StateRejectedException("未找到父实例绑定参数: " + head);
            }
            if (segs.size() == 1) {
                if (BoundParam.PASSING_BY_VALUE.equals(bp.passingMode())) {
                    return bp.snapshot();
                }
                // 按引用列表参数转按值列表参数
                ArrayNode itemsSnap = NF.arrayNode();
                for (String iid : bp.itemIds()) {
                    appendChasedItemToValueArray(ctx, iid, itemsSnap);
                }
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.set("items", itemsSnap);
                return out;
            }

            ValData vd = bp.valData();
            if (vd instanceof ValData.EmptyVal) {
                return emptyValueSnapshotForTargetQty(targetParamQty);
            }
            if (vd instanceof ValData.InstCompVal ic) {
                return walkInstPathForValueSnap(
                        ctx,
                        ctx.findComposite(ic.instanceId()),
                        segs.subList(1, segs.size()),
                        targetParamQty
                );
            }
            if (vd instanceof ValData.InlineCompVal inlineComp) {
                return walkInlinePathForValueSnap(
                        ctx,
                        inlineComp,
                        segs.subList(1, segs.size()),
                        targetParamQty
                );
            }
            throw new StateRejectedException("无法在标量或列表参数上继续访问子字段路径: " + segs);
        }

        return walkInstPathForValueSnap(ctx, inst, segs, targetParamQty);
    }

    private static ObjectNode walkInstPathForValueSnap(
            ExecutionScheduleContext ctx,
            InstanceSnapshot curInst,
            List<String> segs,
            Quantity targetParamQty
    ) {
        InstanceSnapshot cur = curInst;
        for (int idx = 0; idx < segs.size(); idx++) {
            if (cur == null) {
                throw new StateRejectedException("传参路径求值途中遇到不存在的复合实例");
            }
            FieldStateSnapshot fRec = findFieldState(cur, segs.get(idx));
            if (fRec == null) {
                throw new StateRejectedException("传参路径字段不存在: " + cur.type() + "#" + segs.get(idx));
            }
            boolean isLast = (idx == segs.size() - 1);
            if (!isLast) {
                ExtractionResultSnapshot er = fRec.result();
                if (er == null) {
                    return emptyValueSnapshotForTargetQty(targetParamQty);
                }
                if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                    cur = ctx.findComposite(er.childInstanceId());
                } else if (er.valueKind() == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    cur = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
                } else {
                    throw new StateRejectedException("传参路径中间段不是复合或引用字段: " + segs.get(idx));
                }
                continue;
            }

            if (fRec.quantity() == Quantity.LIST) {
                ArrayNode itemsOut = NF.arrayNode();
                for (ExtractionResultSnapshot it : fRec.items()) {
                    ValueKind vk = it.valueKind();
                    if (vk == ValueKind.LITERAL) {
                        itemsOut.add(it.literalValue());
                    } else if (vk == ValueKind.COMPOSITE) {
                        ObjectNode cObj = NF.objectNode();
                        cObj.put("instance_id", it.childInstanceId());
                        itemsOut.add(cObj);
                    } else {
                        appendChasedItemToValueArray(ctx, it.refTargetId(), itemsOut);
                    }
                }
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.set("items", itemsOut);
                return out;
            }

            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                return emptyValueSnapshotForTargetQty(targetParamQty);
            }
            ValueKind vk = er.valueKind();
            if (vk == ValueKind.LITERAL) {
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.put("value", er.literalValue());
                return out;
            }
            if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.put("instance_id", er.childInstanceId());
                return out;
            }
            return chasedSingleItemValueSnapshot(ctx, er.refTargetId());
        }
        throw new IllegalArgumentException("segs 不能为空");
    }

    private static ObjectNode walkInlinePathForValueSnap(
            ExecutionScheduleContext ctx,
            ValData.InlineCompVal inlineCb,
            List<String> segs,
            Quantity targetParamQty
    ) {
        ValData.InlineCompVal curCb = inlineCb;
        for (int idx = 0; idx < segs.size(); idx++) {
            ValData fv = curCb.fields().get(segs.get(idx));
            if (fv == null) {
                throw new StateRejectedException("内联复合参数缺少路径字段: " + segs.get(idx));
            }
            boolean isLast = (idx == segs.size() - 1);
            if (!isLast) {
                if (fv instanceof ValData.EmptyVal) {
                    return emptyValueSnapshotForTargetQty(targetParamQty);
                }
                if (fv instanceof ValData.InstCompVal ic) {
                    return walkInstPathForValueSnap(
                            ctx,
                            ctx.findComposite(ic.instanceId()),
                            segs.subList(idx + 1, segs.size()),
                            targetParamQty
                    );
                }
                if (fv instanceof ValData.RefSingleVal rs) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(rs.refTargetId());
                    InstanceSnapshot ult = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
                    return walkInstPathForValueSnap(ctx, ult, segs.subList(idx + 1, segs.size()), targetParamQty);
                }
                if (fv instanceof ValData.InlineCompVal nextInline) {
                    curCb = nextInline;
                    continue;
                }
                throw new StateRejectedException("内联复合参数路径中间段不是复合值: " + segs.get(idx));
            }

            if (fv instanceof ValData.EmptyVal) {
                return emptyValueSnapshotForTargetQty(targetParamQty);
            }
            if (fv instanceof ValData.LiteralVal lit) {
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.put("value", lit.value());
                return out;
            }
            if (fv instanceof ValData.ValListVal valList) {
                ArrayNode arr = NF.arrayNode();
                for (String s : valList.items()) {
                    arr.add(s);
                }
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.set("items", arr);
                return out;
            }
            if (fv instanceof ValData.CompListVal compList) {
                ArrayNode arr = NF.arrayNode();
                for (ValData x : compList.items()) {
                    arr.add(compBoundToParamSubsnapshot(x));
                }
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.set("items", arr);
                return out;
            }
            if (fv instanceof ValData.RefListVal refList) {
                ArrayNode arr = NF.arrayNode();
                for (String rid : refList.itemIds()) {
                    appendChasedItemToValueArray(ctx, rid, arr);
                }
                ObjectNode out = NF.objectNode();
                out.put("kind", "value");
                out.set("items", arr);
                return out;
            }
            if (fv instanceof ValData.RefSingleVal rs) {
                return chasedSingleItemValueSnapshot(ctx, rs.refTargetId());
            }
            ObjectNode subSnap = compBoundToParamSubsnapshot(fv);
            ObjectNode out = NF.objectNode();
            out.put("kind", "value");
            for (Map.Entry<String, JsonNode> e : subSnap.properties()) {
                out.set(e.getKey(), e.getValue());
            }
            return out;
        }
        throw new IllegalArgumentException("segs 不能为空");
    }

    private static void appendChasedItemToValueArray(
            ExecutionScheduleContext ctx,
            String itemId,
            ArrayNode targetArray
    ) {
        ChasedActiveItem chased = ctx.chaseActiveListItem(itemId);
        if (chased == null) {
            throw paramInvalid("按值求值时无法解析活跃引用目标: " + itemId);
        }
        if (chased.isComposite()) {
            ObjectNode cObj = NF.objectNode();
            cObj.put("instance_id", chased.compositeChild().instanceId());
            targetArray.add(cObj);
        } else {
            targetArray.add(chased.extraction().literalValue());
        }
    }

    private static ObjectNode chasedSingleItemValueSnapshot(ExecutionScheduleContext ctx, String refTargetId) {
        ChasedActiveItem chased = ctx.chaseActiveListItem(refTargetId);
        if (chased == null) {
            throw paramInvalid("按值求值时无法解析单值引用目标: " + refTargetId);
        }
        ObjectNode out = NF.objectNode();
        out.put("kind", "value");
        if (chased.isComposite()) {
            out.put("instance_id", chased.compositeChild().instanceId());
        } else {
            out.put("value", chased.extraction().literalValue());
        }
        return out;
    }

    private static ObjectNode emptyValueSnapshotForTargetQty(Quantity targetParamQty) {
        ObjectNode out = NF.objectNode();
        out.put("kind", "value");
        if (targetParamQty == Quantity.LIST) {
            out.set("items", NF.arrayNode());
        } else {
            out.put("empty", true);
        }
        return out;
    }

    public static FieldStateSnapshot findFieldState(InstanceSnapshot inst, String fieldIdent) {
        for (FieldStateSnapshot f : inst.fields()) {
            if (f.field().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    private static FieldDef findDeclaredField(CompositeTypeDef typeDef, String fieldIdent) {
        for (FieldDef f : typeDef.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    private static String extractScalarLiteralString(JsonNode itemNode) {
        if (itemNode == null) {
            return null;
        }
        if (itemNode.isTextual()) {
            return itemNode.textValue();
        }
        if (itemNode.isObject()) {
            return optionalText(itemNode, "value");
        }
        return null;
    }

    private static String optionalText(JsonNode obj, String key) {
        JsonNode child = obj.get(key);
        return child != null && child.isTextual() ? child.textValue() : null;
    }

    private static ParamBindingException paramInvalid(String message) {
        return new ParamBindingException(message);
    }
}
