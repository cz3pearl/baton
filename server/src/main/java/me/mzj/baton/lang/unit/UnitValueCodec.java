package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.eval.EvalEnvironment;
import me.mzj.baton.lang.eval.EvalResult;
import me.mzj.baton.lang.eval.ExpressionEvaluator;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.prob.ProblemFoundAtKind;
import me.mzj.baton.lang.prob.ProblemJudgmentKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.BoundParam;
import me.mzj.baton.lang.run.BoundParam.ValData;
import me.mzj.baton.lang.run.DependencyPredicates;
import me.mzj.baton.lang.run.ExecutionScheduleContext;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.run.ExecutionScheduleContext.LandedListItem;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.ValueNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 阶段 5 运行单元统一值编码、自然语言花括号路径解析、按需 {@link EvalEnvironment} 表达式求值与
 * {@code previous_problem} 确定性投影辅助器（逐函数对齐 {@code reference_unit.py}）。
 */
public final class UnitValueCodec {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final String EMPTY_SINGLE_PLACEHOLDER = "（空）";

    private static final Pattern BRACE_EXTRACT_PATTERN = Pattern.compile("\\{([^{}]+)\\}");
    private static final Pattern NAME_OK_PATTERN =
            Pattern.compile("^\\$?[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$");

    private UnitValueCodec() {
    }

    /**
     * 自然语言校验文本中成对花括号内的合法名字路径。
     */
    public record BracePath(String rawRef, List<String> segments) {
        public BracePath {
            Objects.requireNonNull(rawRef, "rawRef");
            segments = List.copyOf(Objects.requireNonNull(segments, "segments"));
        }
    }

    /**
     * 自然语言校验当前被判定候选字段覆盖绑定。
     */
    public record SelfOverride(String field, JsonNode value, InstanceSnapshot compInst) {
        public SelfOverride {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * 自然语言校验花括号路径解析结果（中文显示名 + AI 确定性编码值）。
     */
    public record ResolvedPathBinding(String displayName, JsonNode encodedValue) {
        public ResolvedPathBinding {
            Objects.requireNonNull(displayName, "displayName");
            Objects.requireNonNull(encodedValue, "encodedValue");
        }
    }

    /**
     * 表达式语法树中实际引用的本类型字段首段集合与 {@code $参数} 首段集合。
     */
    public record ExprReferencedHeads(ExprNode ast, Set<String> fieldHeads, Set<String> paramHeads) {
        public ExprReferencedHeads {
            Objects.requireNonNull(ast, "ast");
            fieldHeads = Collections.unmodifiableSet(new LinkedHashSet<>(fieldHeads));
            paramHeads = Collections.unmodifiableSet(new LinkedHashSet<>(paramHeads));
        }
    }

    // =========================================================================
    // 1. 统一 AI 输入值编码（encodeBoundParamForAi / encodeInstanceFieldForAi）
    // =========================================================================

    /**
     * 引用目标统一值编码（顶层保留完整渲染句句末标点）。
     */
    public static String encodeRefTargetTopValue(ExecutionScheduleContext ctx, String refTargetId) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(refTargetId, "refTargetId");
        ChasedActiveItem chased = ctx.chaseActiveListItem(refTargetId);
        if (chased == null) {
            throw new IllegalStateException("引用目标列表项不存在或未处于活跃态: " + refTargetId);
        }
        if (chased.isComposite()) {
            return InstanceSentenceRenderer.renderCompositeInstance(ctx, chased.compositeChild().instanceId());
        }
        return chased.extraction().literalValue();
    }

    public static String encodeCompBoundTopValue(ExecutionScheduleContext ctx, ValData compVal) {
        return switch (compVal) {
            case ValData.InstCompVal icv -> InstanceSentenceRenderer.renderCompositeInstance(ctx, icv.instanceId());
            case ValData.InlineCompVal inlineCv -> InstanceSentenceRenderer.renderInlineComposite(ctx, inlineCv);
            default -> throw new IllegalArgumentException("预期复合参数值节点，实际为: " + compVal);
        };
    }

    /**
     * 将已完结就绪的 {@link BoundParam} 按统一确定性编码转为 JSON 字符串或字符串数组。
     */
    public static JsonNode encodeBoundParamForAi(ExecutionScheduleContext ctx, BoundParam bp) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(bp, "bp");
        if (BoundParam.PASSING_BY_REF.equals(bp.passingMode())) {
            ArrayNode arr = NF.arrayNode(bp.itemIds().size());
            for (String iid : bp.itemIds()) {
                arr.add(encodeRefTargetTopValue(ctx, iid));
            }
            return arr;
        }
        return switch (bp.valData()) {
            case ValData.EmptyVal ignored -> NF.textNode(EMPTY_SINGLE_PLACEHOLDER);
            case ValData.LiteralVal lv -> NF.textNode(lv.value());
            case ValData.InstCompVal icv -> NF.textNode(encodeCompBoundTopValue(ctx, icv));
            case ValData.InlineCompVal inlineCv -> NF.textNode(encodeCompBoundTopValue(ctx, inlineCv));
            case ValData.ValListVal vlv -> {
                ArrayNode arr = NF.arrayNode(vlv.items().size());
                for (String item : vlv.items()) {
                    arr.add(item);
                }
                yield arr;
            }
            case ValData.CompListVal clv -> {
                ArrayNode arr = NF.arrayNode(clv.items().size());
                for (ValData item : clv.items()) {
                    arr.add(encodeCompBoundTopValue(ctx, item));
                }
                yield arr;
            }
            default -> throw new IllegalStateException("未知的顶层按值参数种类: " + bp.valData());
        };
    }

    /**
     * 将已满足 {@link DependencyPredicates#isFieldValueReady} 的实例字段按统一确定性编码转为 JSON 字符串或字符串数组。
     */
    public static JsonNode encodeInstanceFieldForAi(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            String fieldIdent
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(fieldIdent, "fieldIdent");

        FieldStateSnapshot fRec = findFieldState(inst, fieldIdent);
        if (fRec == null) {
            throw new IllegalArgumentException("实例 " + inst.instanceId() + " 中未找到字段: " + fieldIdent);
        }
        if (fRec.quantity() != Quantity.LIST) {
            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                return NF.textNode(EMPTY_SINGLE_PLACEHOLDER);
            }
            return switch (er.valueKind()) {
                case LITERAL -> NF.textNode(er.literalValue());
                case COMPOSITE, DEF_DATA -> NF.textNode(
                        InstanceSentenceRenderer.renderCompositeInstance(ctx, er.childInstanceId())
                );
                case REF -> NF.textNode(encodeRefTargetTopValue(ctx, er.refTargetId()));
            };
        }

        ArrayNode arr = NF.arrayNode(fRec.items().size());
        for (ExtractionResultSnapshot it : fRec.items()) {
            switch (it.valueKind()) {
                case LITERAL -> arr.add(it.literalValue());
                case COMPOSITE -> arr.add(
                        InstanceSentenceRenderer.renderCompositeInstance(ctx, it.childInstanceId())
                );
                case REF -> arr.add(encodeRefTargetTopValue(ctx, it.refTargetId()));
                default -> throw new IllegalStateException("未知的列表项 valueKind: " + it.valueKind());
            }
        }
        return arr;
    }

    /**
     * 按 {@code typeDef.params()} 声明顺序组装 {@code "抽取"} 输入的 {@code params} 数组（仅纳入已完结参数）。
     */
    public static ArrayNode buildParamsForExtract(
            ExecutionScheduleContext ctx,
            CompositeTypeDef typeDef,
            Map<String, BoundParam> boundParams
    ) {
        ArrayNode out = NF.arrayNode();
        for (ParamDef pDef : typeDef.params()) {
            String pid = pDef.identifier().value();
            BoundParam bp = boundParams.get(pid);
            if (bp != null && DependencyPredicates.isParamValueReady(ctx, bp)) {
                ObjectNode item = NF.objectNode();
                item.put("name", pDef.name());
                item.set("value", encodeBoundParamForAi(ctx, bp));
                out.add(item);
            }
        }
        return out;
    }

    /**
     * 按 {@code typePlan.fieldOrder()} 扫描排在当前字段之前的前序字段，组装 {@code "抽取"} 输入的 {@code prior_fields} 数组（仅纳入已完结前序字段）。
     */
    public static ArrayNode buildPriorFieldsForExtract(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            String currentFieldIdent
    ) {
        Map<String, FieldDef> fDefMap = indexFieldsById(typeDef);
        ArrayNode priors = NF.arrayNode();
        for (String fid : typePlan.fieldOrder()) {
            if (fid.equals(currentFieldIdent)) {
                break;
            }
            if (DependencyPredicates.isFieldValueReady(ctx, inst, fid)) {
                FieldDef fDef = fDefMap.get(fid);
                ObjectNode item = NF.objectNode();
                item.put("name", fDef.name());
                item.set("value", encodeInstanceFieldForAi(ctx, inst, fid));
                priors.add(item);
            }
        }
        return priors;
    }

    // =========================================================================
    // 2. 自然语言校验花括号 {...} 路径提取与 (displayName, encodedValue) 解析
    // =========================================================================

    /**
     * 按首次出现顺序去重提取自然语言校验文本中成对花括号 {@code {...}} 内的规范名字路径列表。
     */
    public static List<BracePath> extractNlBracePaths(String checkText) {
        Objects.requireNonNull(checkText, "checkText");
        List<BracePath> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher matcher = BRACE_EXTRACT_PATTERN.matcher(checkText);
        while (matcher.find()) {
            String rawRef = matcher.group(1);
            if (NAME_OK_PATTERN.matcher(rawRef).matches() && seen.add(rawRef)) {
                out.add(new BracePath(rawRef, List.of(rawRef.split("\\."))));
            }
        }
        return List.copyOf(out);
    }

    /**
     * 解析自然语言校验花括号路径 {@code segs}，返回 {@code (displayName, encodedValue)}。
     */
    public static ResolvedPathBinding resolvePathDisplayAndEncodedValue(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            Map<String, BoundParam> boundParams,
            List<String> segs,
            SelfOverride selfOverride
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(typeDef, "typeDef");
        Objects.requireNonNull(boundParams, "boundParams");
        if (segs == null || segs.isEmpty()) {
            throw new IllegalArgumentException("segs 不能为空");
        }

        String head = segs.get(0);
        if (selfOverride != null && head.equals(selfOverride.field())) {
            FieldDef fDef = requireDeclaredField(typeDef, head);
            if (segs.size() == 1) {
                return new ResolvedPathBinding(fDef.name(), selfOverride.value());
            }
            InstanceSnapshot curInst = Objects.requireNonNull(
                    selfOverride.compInst(),
                    "引用 {本字段.子字段} 时候选复合实例不能为空: " + segs
            );
            CompositeTypeDef curDef = ctx.requireCompositeTypeDef(curInst.type());
            List<String> nameParts = new ArrayList<>();
            nameParts.add(fDef.name());
            return walkCompositePathForAi(ctx, curInst, curDef, segs.subList(1, segs.size()), nameParts);
        }

        if (head.startsWith("$")) {
            String pid = head.substring(1);
            BoundParam bp = Objects.requireNonNull(boundParams.get(pid), "未找到参数绑定: $" + pid);
            if (segs.size() == 1) {
                return new ResolvedPathBinding(bp.name(), encodeBoundParamForAi(ctx, bp));
            }
            List<String> nameParts = new ArrayList<>();
            nameParts.add(bp.name());
            CompositeTypeDef curDef = ctx.requireCompositeTypeDef(bp.type());
            List<String> remSegs = segs.subList(1, segs.size());
            return switch (bp.valData()) {
                case ValData.EmptyVal ignored -> walkEmptySchemaTailForAi(ctx, curDef, remSegs, nameParts);
                case ValData.InstCompVal icv -> walkCompositePathForAi(
                        ctx,
                        Objects.requireNonNull(ctx.findComposite(icv.instanceId())),
                        curDef,
                        remSegs,
                        nameParts
                );
                case ValData.InlineCompVal inlineCv -> walkInlineCompPathForAi(
                        ctx,
                        inlineCv,
                        curDef,
                        remSegs,
                        nameParts
                );
                default -> throw new IllegalStateException("多段参数路径首段必须为单值复合参数: " + segs);
            };
        }

        FieldDef fDef = requireDeclaredField(typeDef, head);
        if (segs.size() == 1) {
            return new ResolvedPathBinding(fDef.name(), encodeInstanceFieldForAi(ctx, inst, head));
        }

        List<String> nameParts = new ArrayList<>();
        nameParts.add(fDef.name());
        List<String> remSegs = segs.subList(1, segs.size());
        FieldStateSnapshot fRec = Objects.requireNonNull(findFieldState(inst, head));
        ExtractionResultSnapshot er = fRec.result();
        CompositeTypeDef subDef = resolveSingleFieldTargetCompositeDef(ctx, typeDef, fDef);
        if (er == null) {
            return walkEmptySchemaTailForAi(ctx, subDef, remSegs, nameParts);
        }
        InstanceSnapshot curInst;
        if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
            curInst = Objects.requireNonNull(ctx.findComposite(er.childInstanceId()));
        } else {
            ChasedActiveItem chased = Objects.requireNonNull(ctx.chaseActiveListItem(er.refTargetId()));
            curInst = Objects.requireNonNull(chased.compositeChild());
        }
        return walkCompositePathForAi(ctx, curInst, subDef, remSegs, nameParts);
    }

    private static CompositeTypeDef resolveSingleFieldTargetCompositeDef(
            ExecutionScheduleContext ctx,
            CompositeTypeDef ownerDef,
            FieldDef fDef
    ) {
        RefTarget rt = fDef.refTarget();
        if (rt != null) {
            if (rt.param()) {
                ParamDef pDef = requireDeclaredParam(ownerDef, rt.identifier().value());
                return ctx.requireCompositeTypeDef(pDef.type().format());
            }
            FieldDef prevField = requireDeclaredField(ownerDef, rt.identifier().value());
            return resolveSingleFieldTargetCompositeDef(ctx, ownerDef, prevField);
        }
        return ctx.requireCompositeTypeDef(fDef.type().format());
    }

    private static ResolvedPathBinding walkEmptySchemaTailForAi(
            ExecutionScheduleContext ctx,
            CompositeTypeDef curDef,
            List<String> remSegs,
            List<String> nameParts
    ) {
        CompositeTypeDef cur = curDef;
        FieldDef lastFieldDef = null;
        for (int i = 0; i < remSegs.size(); i++) {
            String seg = remSegs.get(i);
            lastFieldDef = requireDeclaredField(cur, seg);
            nameParts.add(lastFieldDef.name());
            if (i < remSegs.size() - 1) {
                cur = resolveSingleFieldTargetCompositeDef(ctx, cur, lastFieldDef);
            }
        }
        JsonNode emptyEncoded = (lastFieldDef != null && lastFieldDef.quantity() == Quantity.LIST)
                ? NF.arrayNode()
                : NF.textNode(EMPTY_SINGLE_PLACEHOLDER);
        return new ResolvedPathBinding(String.join(".", nameParts), emptyEncoded);
    }

    private static ResolvedPathBinding walkCompositePathForAi(
            ExecutionScheduleContext ctx,
            InstanceSnapshot curInst,
            CompositeTypeDef curDef,
            List<String> remSegs,
            List<String> nameParts
    ) {
        InstanceSnapshot inst = curInst;
        CompositeTypeDef def = curDef;
        for (int idx = 0; idx < remSegs.size(); idx++) {
            String seg = remSegs.get(idx);
            FieldDef fDef = requireDeclaredField(def, seg);
            nameParts.add(fDef.name());
            if (idx == remSegs.size() - 1) {
                return new ResolvedPathBinding(
                        String.join(".", nameParts),
                        encodeInstanceFieldForAi(ctx, inst, seg)
                );
            }
            FieldStateSnapshot fRec = Objects.requireNonNull(findFieldState(inst, seg));
            ExtractionResultSnapshot er = fRec.result();
            CompositeTypeDef nxtDef = resolveSingleFieldTargetCompositeDef(ctx, def, fDef);
            if (er == null) {
                return walkEmptySchemaTailForAi(ctx, nxtDef, remSegs.subList(idx + 1, remSegs.size()), nameParts);
            }
            if (er.valueKind() == ValueKind.COMPOSITE || er.valueKind() == ValueKind.DEF_DATA) {
                inst = Objects.requireNonNull(ctx.findComposite(er.childInstanceId()));
            } else {
                ChasedActiveItem chased = Objects.requireNonNull(ctx.chaseActiveListItem(er.refTargetId()));
                inst = Objects.requireNonNull(chased.compositeChild());
            }
            def = nxtDef;
        }
        throw new IllegalArgumentException("remSegs 不能为空");
    }

    private static ResolvedPathBinding walkInlineCompPathForAi(
            ExecutionScheduleContext ctx,
            ValData.InlineCompVal inlineComp,
            CompositeTypeDef curDef,
            List<String> remSegs,
            List<String> nameParts
    ) {
        ValData.InlineCompVal curCb = inlineComp;
        CompositeTypeDef def = curDef;
        for (int idx = 0; idx < remSegs.size(); idx++) {
            String seg = remSegs.get(idx);
            FieldDef fDef = requireDeclaredField(def, seg);
            nameParts.add(fDef.name());
            ValData fv = Objects.requireNonNull(curCb.fields().get(seg));
            if (idx == remSegs.size() - 1) {
                JsonNode encoded = switch (fv) {
                    case ValData.EmptyVal ignored -> NF.textNode(EMPTY_SINGLE_PLACEHOLDER);
                    case ValData.LiteralVal lv -> NF.textNode(lv.value());
                    case ValData.InstCompVal icv -> NF.textNode(encodeCompBoundTopValue(ctx, icv));
                    case ValData.InlineCompVal subInline -> NF.textNode(encodeCompBoundTopValue(ctx, subInline));
                    case ValData.RefSingleVal rsv -> NF.textNode(encodeRefTargetTopValue(ctx, rsv.refTargetId()));
                    case ValData.ValListVal vlv -> {
                        ArrayNode arr = NF.arrayNode(vlv.items().size());
                        for (String item : vlv.items()) {
                            arr.add(item);
                        }
                        yield arr;
                    }
                    case ValData.CompListVal clv -> {
                        ArrayNode arr = NF.arrayNode(clv.items().size());
                        for (ValData item : clv.items()) {
                            arr.add(encodeCompBoundTopValue(ctx, item));
                        }
                        yield arr;
                    }
                    case ValData.RefListVal rlv -> {
                        ArrayNode arr = NF.arrayNode(rlv.itemIds().size());
                        for (String rid : rlv.itemIds()) {
                            arr.add(encodeRefTargetTopValue(ctx, rid));
                        }
                        yield arr;
                    }
                };
                return new ResolvedPathBinding(String.join(".", nameParts), encoded);
            }

            CompositeTypeDef nxtDef = resolveSingleFieldTargetCompositeDef(ctx, def, fDef);
            List<String> tail = remSegs.subList(idx + 1, remSegs.size());
            switch (fv) {
                case ValData.EmptyVal ignored -> {
                    return walkEmptySchemaTailForAi(ctx, nxtDef, tail, nameParts);
                }
                case ValData.InstCompVal icv -> {
                    InstanceSnapshot cInst = Objects.requireNonNull(ctx.findComposite(icv.instanceId()));
                    return walkCompositePathForAi(ctx, cInst, nxtDef, tail, nameParts);
                }
                case ValData.RefSingleVal rsv -> {
                    ChasedActiveItem chased = Objects.requireNonNull(ctx.chaseActiveListItem(rsv.refTargetId()));
                    return walkCompositePathForAi(
                            ctx,
                            Objects.requireNonNull(chased.compositeChild()),
                            nxtDef,
                            tail,
                            nameParts
                    );
                }
                case ValData.InlineCompVal nextInline -> {
                    curCb = nextInline;
                    def = nxtDef;
                }
                default -> throw new IllegalStateException("内联复合中间段类型意外: " + fv);
            }
        }
        throw new IllegalArgumentException("remSegs 不能为空");
    }

    // =========================================================================
    // 3. 按需构造 4.3 EvalEnvironment 绑定与表达式求值
    // =========================================================================

    /**
     * 解析表达式句法树并提取其中实际引用的本类型字段首段集合与 {@code $参数} 首段集合。
     */
    public static ExprReferencedHeads extractExprReferencedHeads(String exprText) {
        Objects.requireNonNull(exprText, "exprText");
        ExprNode ast = ExpressionParser.parse(exprText);
        Set<String> fieldHeads = new LinkedHashSet<>();
        Set<String> paramHeads = new LinkedHashSet<>();
        collectReferencedHeads(ast, fieldHeads, paramHeads);
        return new ExprReferencedHeads(ast, fieldHeads, paramHeads);
    }

    /**
     * 按需构造仅包含表达式实际引用的本类型字段与 {@code $参数} 绑定及计划静态类型闭包的 {@link EvalEnvironment}，
     * 调用 {@link ExpressionEvaluator#evaluate(ExprNode, EvalEnvironment)} 返回四值结果。
     */
    public static EvalResult evaluateExpressionOnDemand(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef ownerDef,
            Map<String, BoundParam> boundParams,
            String exprText,
            String selfFieldForEach,
            String selfOverrideField,
            ObjectNode selfOverrideBinding
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(ownerDef, "ownerDef");
        Objects.requireNonNull(boundParams, "boundParams");
        Objects.requireNonNull(exprText, "exprText");

        ExprReferencedHeads refs = extractExprReferencedHeads(exprText);
        Map<String, FieldDef> fDefMap = indexFieldsById(ownerDef);
        ObjectNode bindings = NF.objectNode();

        for (String fid : new TreeSet<>(refs.fieldHeads())) {
            if (selfOverrideField != null && fid.equals(selfOverrideField)) {
                bindings.set(fid, Objects.requireNonNull(selfOverrideBinding, "selfOverrideBinding"));
            } else {
                FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid), "未找到表达式引用的字段定义: " + fid);
                bindings.set(fid, fieldToEvalBinding(ctx, inst, ownerDef, fDef, true));
            }
        }
        for (String pid : new TreeSet<>(refs.paramHeads())) {
            BoundParam bp = Objects.requireNonNull(boundParams.get(pid), "未找到表达式引用的参数绑定: $" + pid);
            bindings.set("$" + pid, boundParamToEvalBinding(ctx, bp));
        }

        ArrayNode typesNode = collectPlanFinalizedEntriesJson(ctx);
        EvalEnvironment env = EvalEnvironment.fromJson(
                typesNode,
                null,
                bindings.isEmpty() ? null : bindings,
                selfFieldForEach
        );
        return ExpressionEvaluator.evaluate(refs.ast(), env);
    }

    /**
     * 将已落地列表字段单项提取结果转换为顶层 {@code self_override} 求值绑定对象
     *（供已落地列表字段 {@code "每项"} 表达式校验使用，对齐 {@code reference_unit.py#_landed_list_item_to_top_eval_binding}）。
     */
    public static ObjectNode landedListItemToTopEvalBinding(
            ExecutionScheduleContext ctx,
            FieldDef fieldDef,
            ExtractionResultSnapshot item
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(fieldDef, "fieldDef");
        Objects.requireNonNull(item, "item");
        return switch (item.valueKind()) {
            case LITERAL -> {
                ObjectNode out = NF.objectNode();
                out.put("type", fieldDef.type().format());
                out.put("value", item.literalValue());
                yield out;
            }
            case COMPOSITE -> {
                InstanceSnapshot childInst = Objects.requireNonNull(ctx.findComposite(item.childInstanceId()));
                yield instToEvalCompBinding(ctx, childInst, true, false, null);
            }
            case REF -> refRowToEvalRefBinding(ctx, item.refTargetId(), true, false, null);
            default -> throw new IllegalStateException("意外的已落地列表项 valueKind: " + item.valueKind());
        };
    }

    public static ObjectNode refRowToEvalRefBinding(
            ExecutionScheduleContext ctx,
            String refTargetId,
            boolean isTop,
            boolean optional,
            String itemId
    ) {
        LandedListItem landed = ctx.findActiveListItem(refTargetId);
        if (landed == null) {
            throw new IllegalStateException("未找到活跃引用目标列表项: " + refTargetId);
        }
        CompositeTypeDef parentDef = ctx.requireCompositeTypeDef(landed.hostComposite().type());
        FieldDef parentFieldDef = requireDeclaredField(parentDef, landed.hostField());
        ExtractionResultSnapshot er = landed.extraction();

        ObjectNode targetNode;
        if (er.valueKind() == ValueKind.LITERAL) {
            targetNode = NF.objectNode();
            targetNode.put("type", parentFieldDef.type().format());
            targetNode.put("value", er.literalValue());
            targetNode.put("item_id", refTargetId);
        } else if (er.valueKind() == ValueKind.COMPOSITE) {
            InstanceSnapshot childInst = Objects.requireNonNull(landed.compositeChild());
            targetNode = instToEvalCompBinding(ctx, childInst, false, false, refTargetId);
        } else if (er.valueKind() == ValueKind.REF) {
            targetNode = refRowToEvalRefBinding(ctx, er.refTargetId(), false, false, refTargetId);
        } else {
            throw new IllegalStateException("意外的列表项提取种类: " + er.valueKind());
        }

        ObjectNode out = NF.objectNode();
        out.put("kind", "ref");
        out.put("target_id", refTargetId);
        out.set("target", targetNode);
        if (isTop && optional) {
            out.put("optional", true);
        }
        if (itemId != null) {
            out.put("item_id", itemId);
        }
        return out;
    }

    private static ObjectNode instToEvalCompBinding(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            boolean isTop,
            boolean optional,
            String itemId
    ) {
        CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
        ObjectNode fieldsObj = NF.objectNode();
        for (FieldDef fDef : tDef.fields()) {
            fieldsObj.set(fDef.identifier().value(), fieldToEvalBinding(ctx, inst, tDef, fDef, false));
        }
        ObjectNode out = NF.objectNode();
        out.put("type", inst.type());
        out.set("fields", fieldsObj);
        if (isTop && optional) {
            out.put("optional", true);
        }
        if (itemId != null) {
            out.put("item_id", itemId);
        }
        return out;
    }

    private static ObjectNode fieldToEvalBinding(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef ownerDef,
            FieldDef fDef,
            boolean isTop
    ) {
        String fid = fDef.identifier().value();
        Quantity fq = fDef.quantity();
        FieldStateSnapshot fRec = Objects.requireNonNull(findFieldState(inst, fid));
        boolean isOpt = (fq == Quantity.OPTIONAL);

        if (fDef.refTarget() != null) {
            String tgtTy = resolveRefUltimateElemType(ownerDef, fDef);
            if (fq == Quantity.LIST) {
                ArrayNode items = NF.arrayNode(fRec.items().size());
                for (ExtractionResultSnapshot it : fRec.items()) {
                    items.add(refRowToEvalRefBinding(ctx, it.refTargetId(), false, false, it.itemId()));
                }
                ObjectNode out = NF.objectNode();
                out.put("kind", "ref_list");
                out.put("target_type", tgtTy);
                out.set("items", items);
                return out;
            }
            ExtractionResultSnapshot er = fRec.result();
            if (er == null) {
                ObjectNode out = NF.objectNode();
                out.put("kind", "ref");
                out.put("target_type", tgtTy);
                out.put("empty", true);
                if (isTop) {
                    out.put("optional", true);
                }
                return out;
            }
            return refRowToEvalRefBinding(ctx, er.refTargetId(), isTop, isOpt, null);
        }

        String ft = fDef.type().format();
        if (fq == Quantity.LIST) {
            ArrayNode items = NF.arrayNode(fRec.items().size());
            if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(ft)) {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    ObjectNode elem = NF.objectNode();
                    elem.put("type", ft);
                    elem.put("value", it.literalValue());
                    elem.put("item_id", it.itemId());
                    items.add(elem);
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    InstanceSnapshot cInst = Objects.requireNonNull(ctx.findComposite(it.childInstanceId()));
                    items.add(instToEvalCompBinding(ctx, cInst, false, false, it.itemId()));
                }
            }
            ObjectNode out = NF.objectNode();
            out.put("type", ft);
            out.set("items", items);
            return out;
        }

        ExtractionResultSnapshot er = fRec.result();
        if (er == null) {
            ObjectNode out = NF.objectNode();
            out.put("type", ft);
            out.put("empty", true);
            if (isTop) {
                out.put("optional", true);
            }
            return out;
        }
        if (InstRuntimeService.BUILTIN_LITERAL_TYPES.contains(ft)) {
            ObjectNode out = NF.objectNode();
            out.put("type", ft);
            out.put("value", er.literalValue());
            if (isTop && isOpt) {
                out.put("optional", true);
            }
            return out;
        }
        InstanceSnapshot cInst = Objects.requireNonNull(ctx.findComposite(er.childInstanceId()));
        return instToEvalCompBinding(ctx, cInst, isTop, isOpt, null);
    }

    private static ObjectNode inlineCompToEvalBinding(
            ExecutionScheduleContext ctx,
            ValData.InlineCompVal cb,
            boolean isTop,
            boolean optional
    ) {
        CompositeTypeDef compDef = ctx.requireCompositeTypeDef(cb.type());
        ObjectNode fOut = NF.objectNode();
        for (FieldDef fDef : compDef.fields()) {
            String fid = fDef.identifier().value();
            ValData fv = Objects.requireNonNull(cb.fields().get(fid));
            if (fDef.refTarget() != null) {
                String tgtTy = resolveRefUltimateElemType(compDef, fDef);
                if (fDef.quantity() == Quantity.LIST) {
                    ValData.RefListVal rlv = (ValData.RefListVal) fv;
                    ArrayNode items = NF.arrayNode(rlv.itemIds().size());
                    for (String rid : rlv.itemIds()) {
                        items.add(refRowToEvalRefBinding(ctx, rid, false, false, null));
                    }
                    ObjectNode node = NF.objectNode();
                    node.put("kind", "ref_list");
                    node.put("target_type", tgtTy);
                    node.set("items", items);
                    fOut.set(fid, node);
                } else if (fv instanceof ValData.EmptyVal) {
                    ObjectNode node = NF.objectNode();
                    node.put("kind", "ref");
                    node.put("target_type", tgtTy);
                    node.put("empty", true);
                    fOut.set(fid, node);
                } else {
                    ValData.RefSingleVal rsv = (ValData.RefSingleVal) fv;
                    fOut.set(fid, refRowToEvalRefBinding(ctx, rsv.refTargetId(), false, false, null));
                }
                continue;
            }

            String ft = fDef.type().format();
            switch (fv) {
                case ValData.EmptyVal ignored -> {
                    ObjectNode node = NF.objectNode();
                    node.put("type", ft);
                    node.put("empty", true);
                    fOut.set(fid, node);
                }
                case ValData.LiteralVal lv -> {
                    ObjectNode node = NF.objectNode();
                    node.put("type", ft);
                    node.put("value", lv.value());
                    fOut.set(fid, node);
                }
                case ValData.InstCompVal icv -> {
                    InstanceSnapshot cInst = Objects.requireNonNull(ctx.findComposite(icv.instanceId()));
                    fOut.set(fid, instToEvalCompBinding(ctx, cInst, false, false, null));
                }
                case ValData.InlineCompVal subInline -> fOut.set(
                        fid,
                        inlineCompToEvalBinding(ctx, subInline, false, false)
                );
                case ValData.ValListVal vlv -> {
                    ArrayNode items = NF.arrayNode(vlv.items().size());
                    for (String v : vlv.items()) {
                        ObjectNode elem = NF.objectNode();
                        elem.put("type", ft);
                        elem.put("value", v);
                        items.add(elem);
                    }
                    ObjectNode node = NF.objectNode();
                    node.put("type", ft);
                    node.set("items", items);
                    fOut.set(fid, node);
                }
                case ValData.CompListVal clv -> {
                    ArrayNode items = NF.arrayNode(clv.items().size());
                    for (ValData item : clv.items()) {
                        if (item instanceof ValData.InstCompVal icv) {
                            InstanceSnapshot cInst = Objects.requireNonNull(ctx.findComposite(icv.instanceId()));
                            items.add(instToEvalCompBinding(ctx, cInst, false, false, null));
                        } else {
                            items.add(inlineCompToEvalBinding(ctx, (ValData.InlineCompVal) item, false, false));
                        }
                    }
                    ObjectNode node = NF.objectNode();
                    node.put("type", ft);
                    node.set("items", items);
                    fOut.set(fid, node);
                }
                default -> throw new IllegalStateException("意外的内联字段绑定种类: " + fv);
            }
        }
        ObjectNode out = NF.objectNode();
        out.put("type", cb.type());
        out.set("fields", fOut);
        if (isTop && optional) {
            out.put("optional", true);
        }
        return out;
    }

    private static ObjectNode boundParamToEvalBinding(ExecutionScheduleContext ctx, BoundParam bp) {
        String pty = bp.type();
        boolean isOpt = (bp.quantity() == Quantity.OPTIONAL);
        if (BoundParam.PASSING_BY_REF.equals(bp.passingMode())) {
            ArrayNode items = NF.arrayNode(bp.itemIds().size());
            for (String iid : bp.itemIds()) {
                items.add(refRowToEvalRefBinding(ctx, iid, false, false, null));
            }
            ObjectNode out = NF.objectNode();
            out.put("kind", "ref_list");
            out.put("target_type", pty);
            out.set("items", items);
            return out;
        }
        return switch (bp.valData()) {
            case ValData.EmptyVal ignored -> {
                ObjectNode out = NF.objectNode();
                out.put("type", pty);
                out.put("empty", true);
                out.put("optional", true);
                yield out;
            }
            case ValData.LiteralVal lv -> {
                ObjectNode out = NF.objectNode();
                out.put("type", pty);
                out.put("value", lv.value());
                if (isOpt) {
                    out.put("optional", true);
                }
                yield out;
            }
            case ValData.InstCompVal icv -> instToEvalCompBinding(
                    ctx,
                    Objects.requireNonNull(ctx.findComposite(icv.instanceId())),
                    true,
                    isOpt,
                    null
            );
            case ValData.InlineCompVal inlineCv -> inlineCompToEvalBinding(ctx, inlineCv, true, isOpt);
            case ValData.ValListVal vlv -> {
                ArrayNode items = NF.arrayNode(vlv.items().size());
                for (String v : vlv.items()) {
                    ObjectNode elem = NF.objectNode();
                    elem.put("type", pty);
                    elem.put("value", v);
                    items.add(elem);
                }
                ObjectNode out = NF.objectNode();
                out.put("type", pty);
                out.set("items", items);
                yield out;
            }
            case ValData.CompListVal clv -> {
                ArrayNode items = NF.arrayNode(clv.items().size());
                for (ValData item : clv.items()) {
                    if (item instanceof ValData.InstCompVal icv) {
                        InstanceSnapshot cInst = Objects.requireNonNull(ctx.findComposite(icv.instanceId()));
                        items.add(instToEvalCompBinding(ctx, cInst, false, false, null));
                    } else {
                        items.add(inlineCompToEvalBinding(ctx, (ValData.InlineCompVal) item, false, false));
                    }
                }
                ObjectNode out = NF.objectNode();
                out.put("type", pty);
                out.set("items", items);
                yield out;
            }
            default -> throw new IllegalStateException("未知的顶层按值参数绑定: " + bp.valData());
        };
    }

    private static ArrayNode collectPlanFinalizedEntriesJson(ExecutionScheduleContext ctx) {
        JsonNode staticTypes = ctx.planIndex().rawPlan().get("static_types");
        ArrayNode typesNode = NF.arrayNode();
        if (staticTypes != null && staticTypes.isArray()) {
            for (JsonNode stNode : staticTypes) {
                String versionedType = stNode.get("type").textValue();
                CatalogEntry entry = ctx.typeCatalog().findByName(versionedType, null).orElse(null);
                if (!(entry instanceof CatalogEntry.FinalizedEntry fin)) {
                    throw new StateRejectedException("类型库中未找到计划引用的已定稿类型版本: " + versionedType);
                }
                typesNode.add(LibraryStateExporter.finalizedEntryJson(
                        new FinalizedEntrySpec(fin, FinalizedEntryReader.UPGRADE_SELF, List.of())
                ));
            }
        }
        return typesNode;
    }

    public static String resolveRefUltimateElemType(CompositeTypeDef ownerDef, FieldDef fieldDef) {
        RefTarget rt = Objects.requireNonNull(fieldDef.refTarget(), "fieldDef 不是引用字段");
        if (rt.param()) {
            ParamDef pDef = requireDeclaredParam(ownerDef, rt.identifier().value());
            return pDef.type().format();
        }
        FieldDef prevField = requireDeclaredField(ownerDef, rt.identifier().value());
        if (prevField.refTarget() != null) {
            return resolveRefUltimateElemType(ownerDef, prevField);
        }
        return prevField.type().format();
    }

    private static void collectReferencedHeads(
            ExprNode node,
            Set<String> fieldHeads,
            Set<String> paramHeads
    ) {
        switch (node) {
            case ExprNode.BinaryCondition bc -> {
                collectValueHead(bc.left(), fieldHeads, paramHeads);
                collectValueHead(bc.right(), fieldHeads, paramHeads);
            }
            case ExprNode.EmptyCondition ec -> collectValueHead(ec.operand(), fieldHeads, paramHeads);
            case ExprNode.NotExpr ne -> collectReferencedHeads(ne.operand(), fieldHeads, paramHeads);
            case ExprNode.AndExpr ae -> {
                for (ExprNode child : ae.operands()) {
                    collectReferencedHeads(child, fieldHeads, paramHeads);
                }
            }
            case ExprNode.OrExpr oe -> {
                for (ExprNode child : oe.operands()) {
                    collectReferencedHeads(child, fieldHeads, paramHeads);
                }
            }
            case ExprNode.GroupExpr ge -> collectReferencedHeads(ge.inner(), fieldHeads, paramHeads);
        }
    }

    private static void collectValueHead(
            ValueNode valueNode,
            Set<String> fieldHeads,
            Set<String> paramHeads
    ) {
        if (valueNode instanceof ValueNode.NameValue nv && !nv.segments().isEmpty()) {
            String head = nv.segments().get(0);
            if (head.startsWith("$")) {
                paramHeads.add(head.substring(1));
            } else {
                fieldHeads.add(head);
            }
        }
    }

    // =========================================================================
    // 4. previous_problem 确定性投影
    // =========================================================================

    /**
     * 将 {@link ProblemSnapshot} 按确定性规则投影为 AI 调用输入的 {@code previous_problem} 对象
     *（固定键序 {@code ["kind", "position", "found_at", "reason"]}）。
     */
    public static ObjectNode projectPreviousProblem(ProblemSnapshot probSnap) {
        return projectPreviousProblem(probSnap, false);
    }

    /**
     * 将 {@link ProblemSnapshot} 按确定性规则投影为 AI 调用输入的 {@code previous_problem} 对象
     *（{@code includeCandidateSources == true} 且含非空 {@code candidateSources} 时固定键序为
     * {@code ["kind", "position", "candidate_sources", "found_at", "reason"]}）。
     */
    public static ObjectNode projectPreviousProblem(ProblemSnapshot probSnap, boolean includeCandidateSources) {
        Objects.requireNonNull(probSnap, "probSnap");
        String foundAtStr = probSnap.foundAt().kind() == ProblemFoundAtKind.CHECK
                ? probSnap.foundAt().position()
                : probSnap.foundAt().name();
        String reasonStr;
        if (probSnap.judgment().kind() == ProblemJudgmentKind.AI_OR_MECHANICAL) {
            reasonStr = probSnap.judgment().reason();
        } else {
            reasonStr = "表达式 " + probSnap.judgment().expression()
                    + " 计算结果为：" + probSnap.judgment().result().label();
        }

        ObjectNode out = NF.objectNode();
        out.put("kind", probSnap.kind().label());
        out.put("position", probSnap.position());
        if (includeCandidateSources
                && probSnap.candidateSources() != null
                && !probSnap.candidateSources().isEmpty()) {
            ArrayNode csArr = NF.arrayNode(probSnap.candidateSources().size());
            for (String cs : probSnap.candidateSources()) {
                csArr.add(cs);
            }
            out.set("candidate_sources", csArr);
        }
        out.put("found_at", foundAtStr);
        out.put("reason", reasonStr);
        return out;
    }

    static FieldStateSnapshot findFieldState(InstanceSnapshot inst, String fieldIdent) {
        if (inst == null || fieldIdent == null) {
            return null;
        }
        for (FieldStateSnapshot f : inst.fields()) {
            if (fieldIdent.equals(f.field())) {
                return f;
            }
        }
        return null;
    }

    private static Map<String, FieldDef> indexFieldsById(CompositeTypeDef def) {
        Map<String, FieldDef> map = new LinkedHashMap<>(def.fields().size());
        for (FieldDef f : def.fields()) {
            map.put(f.identifier().value(), f);
        }
        return map;
    }

    private static FieldDef requireDeclaredField(CompositeTypeDef def, String fieldIdent) {
        for (FieldDef f : def.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        throw new IllegalStateException("未在复合类型 " + def.identifier().format() + " 中找到字段: " + fieldIdent);
    }

    private static ParamDef requireDeclaredParam(CompositeTypeDef def, String paramIdent) {
        for (ParamDef p : def.params()) {
            if (p.identifier().value().equals(paramIdent)) {
                return p;
            }
        }
        throw new IllegalStateException("未在复合类型 " + def.identifier().format() + " 中找到参数: $" + paramIdent);
    }
}
