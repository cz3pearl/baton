package me.mzj.baton.lang.run;

import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;
import me.mzj.baton.lang.run.BoundParam.ValData;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.syntax.Template;
import me.mzj.baton.lang.syntax.TemplateParser;
import me.mzj.baton.lang.syntax.TemplatePart;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 复合实例与内联复合参数按值渲染辅助器（规范 {@code 五、14}、{@code DEC-20261226-01} 结论 {@code 1}–{@code 2}，
 * 逐函数对齐 {@code reference_render.py#render_instance} 与 {@code reference_unit.py#_render_inline_comp}）：
 * <ul>
 *   <li>基于 {@link TemplateParser#parse(String)} 单一真源解析 {@code sentence} 定义句，不平行重写句法解析；</li>
 *   <li>{@code def/core/composite_type_def} 与 {@code def/core/value_type_def} 不套用 {@code builtin.json} 的
 *       {@code sentence} 模板，分别按规范 {@code 五、14} 专门规则渲染；</li>
 *   <li>其余 {@code 5} 个内置定义部件复合类型与普通静态复合类型统一经 {@code Template} 树渲染；</li>
 *   <li>下层复合实例句子或指向复合列表项的引用嵌入上层句子时，仅剥离末尾 {@code 1} 个句末点号
 *       （{@code 。！？；.!?; }），保留配对右括号与右引号；顶层渲染保留句末标点。</li>
 * </ul>
 */
public final class InstanceSentenceRenderer {

    private static final Set<Character> TRAILING_SENTENCE_PUNCTS = Set.of(
            '。', '！', '？', '；', '.', '!', '?', ';'
    );

    private static final Map<String, String> BUILTIN_NAME_MAP = buildBuiltinNameMap();

    private InstanceSentenceRenderer() {
    }

    /**
     * 下层复合句子或指向复合列表项的引用嵌入上层句子时，仅剥离末尾 {@code 1} 个句末点号，保留配对 {@code ）} 与 {@code ”} 等符号。
     */
    public static String stripOneTrailingSentencePunct(String rendered) {
        if (rendered != null && !rendered.isEmpty()) {
            char last = rendered.charAt(rendered.length() - 1);
            if (TRAILING_SENTENCE_PUNCTS.contains(last)) {
                return rendered.substring(0, rendered.length() - 1);
            }
        }
        return rendered;
    }

    /**
     * 按规范 {@code 五、14} 与 {@code R6} 顶层渲染指定复合实例（顶层保留句末标点）。
     */
    public static String renderCompositeInstance(InstanceRenderContext ctx, String instanceId) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instanceId, "instanceId");
        return renderInstanceInternal(ctx, instanceId, Set.of());
    }

    /**
     * 按同一定义句规则顶层渲染已通过第 3 层绑定校验的内联复合参数值（顶层保留句末标点）。
     */
    public static String renderInlineComposite(
            InstanceRenderContext ctx,
            ValData.InlineCompVal inlineComp
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inlineComp, "inlineComp");

        CompositeTypeDef compDef = ctx.requireCompositeTypeDef(inlineComp.type());
        Template tmpl = TemplateParser.parse(compDef.sentence());
        Map<String, FieldDef> fDefById = indexFieldsById(compDef);
        return renderInlineTemplateParts(ctx, inlineComp.fields(), tmpl.parts(), fDefById);
    }

    // =========================================================================
    // 1. 复合实例递归渲染
    // =========================================================================

    private static String renderInstanceInternal(
            InstanceRenderContext ctx,
            String instanceId,
            Set<String> visitedIds
    ) {
        InstanceSnapshot inst = ctx.findComposite(instanceId);
        if (inst == null) {
            throw new IllegalArgumentException("未找到复合实例: " + instanceId);
        }
        Set<String> nextVisited = new HashSet<>(visitedIds);
        nextVisited.add(inst.instanceId());

        String ty = inst.type();
        if ("def/core/composite_type_def".equals(ty)) {
            return renderCompositeTypeDef(inst);
        }
        if ("def/core/value_type_def".equals(ty)) {
            return renderValueTypeDef(ctx, inst, nextVisited);
        }

        CompositeTypeDef typeDef = ctx.requireCompositeTypeDef(ty);
        Template tmpl = TemplateParser.parse(typeDef.sentence());
        Map<String, FieldDef> fDefById = indexFieldsById(typeDef);
        return renderInstanceTemplateParts(ctx, inst, tmpl.parts(), fDefById, nextVisited);
    }

    private static String renderCompositeTypeDef(InstanceSnapshot inst) {
        FieldStateSnapshot nameRec = requireFieldState(inst, "name");
        ExtractionResultSnapshot res = nameRec.result();
        if (nameRec.status() == FieldStatus.CONFIRMED
                && res != null
                && res.status() == FieldStatus.CONFIRMED) {
            return res.literalValue();
        }
        return "（待补：名称）";
    }

    private static String renderValueTypeDef(
            InstanceRenderContext ctx,
            InstanceSnapshot inst,
            Set<String> visitedIds
    ) {
        FieldStateSnapshot baseRec = requireFieldState(inst, "base");
        if (baseRec.status() != FieldStatus.CONFIRMED
                || baseRec.result() == null
                || baseRec.result().status() != FieldStatus.CONFIRMED) {
            return "（待补：基础）";
        }
        String baseVal = baseRec.result().literalValue();

        // 1. 可选值部分
        FieldStateSnapshot optsRec = requireFieldState(inst, "options");
        FieldStateSnapshot ooRec = requireFieldState(inst, "options_ordered");
        List<ExtractionResultSnapshot> optsItems = optsRec.items();
        boolean ooConfirmed = ooRec.status() == FieldStatus.CONFIRMED
                && ooRec.result() != null
                && ooRec.result().status() == FieldStatus.CONFIRMED;
        String ooVal = ooConfirmed ? ooRec.result().literalValue() : null;

        String optionsPart;
        if (optsRec.status() == FieldStatus.CONFIRMED && optsItems.isEmpty()) {
            optionsPart = null;
        } else if (optsItems.isEmpty()) {
            optionsPart = (ooConfirmed && "是".equals(ooVal))
                    ? "（待补：可选值）（有序）"
                    : "（待补：可选值）";
        } else {
            List<String> renderedOpts = new ArrayList<>(optsItems.size());
            for (ExtractionResultSnapshot it : optsItems) {
                if (it.status() == FieldStatus.CONFIRMED) {
                    renderedOpts.add(it.literalValue());
                } else {
                    renderedOpts.add("（待补：可选值）");
                }
            }
            String joinedOpts = String.join("、", renderedOpts);
            if (ooConfirmed) {
                optionsPart = "是".equals(ooVal) ? (joinedOpts + "（有序）") : joinedOpts;
            } else {
                optionsPart = joinedOpts + "（（待补：可选值有序））";
            }
        }

        // 2. 上下界部分
        String minStr = boundDisplay(inst, "min_value", "最小值");
        String maxStr = boundDisplay(inst, "max_value", "最大值");
        String boundsPart;
        if (minStr != null && maxStr != null) {
            boundsPart = minStr + " ~ " + maxStr;
        } else if (minStr != null) {
            boundsPart = "不低于 " + minStr;
        } else if (maxStr != null) {
            boundsPart = "不高于 " + maxStr;
        } else {
            boundsPart = null;
        }

        if (optionsPart == null && boundsPart == null) {
            return renderValueTypeDefBaseName(ctx, inst, baseVal, visitedIds);
        }
        if (optionsPart != null && boundsPart != null) {
            return optionsPart + "，" + boundsPart;
        }
        return optionsPart != null ? optionsPart : boundsPart;
    }

    private static String boundDisplay(InstanceSnapshot inst, String fieldIdent, String cnName) {
        FieldStateSnapshot rec = requireFieldState(inst, fieldIdent);
        if (rec.status() == FieldStatus.CONFIRMED) {
            ExtractionResultSnapshot res = rec.result();
            if (res == null) {
                return null;
            }
            if (res.status() == FieldStatus.CONFIRMED) {
                return res.literalValue();
            }
        }
        return "（待补：" + cnName + "）";
    }

    private static String renderValueTypeDefBaseName(
            InstanceRenderContext ctx,
            InstanceSnapshot vtdInst,
            String baseVal,
            Set<String> visitedIds
    ) {
        String builtinName = BUILTIN_NAME_MAP.get(baseVal);
        if (builtinName != null) {
            return builtinName;
        }
        if (baseVal.startsWith("dyn/")) {
            InstanceSnapshot dynVtd = findActiveValueTypeDefForDyn(ctx, vtdInst, baseVal);
            if (dynVtd != null && !visitedIds.contains(dynVtd.instanceId())) {
                return renderInstanceInternal(ctx, dynVtd.instanceId(), visitedIds);
            }
            return baseVal;
        }
        if (baseVal.startsWith("{") && baseVal.endsWith("}")) {
            InstanceSnapshot pathVtd = findActiveValueTypeDefForPath(ctx, vtdInst, baseVal);
            if (pathVtd != null && !visitedIds.contains(pathVtd.instanceId())) {
                return renderInstanceInternal(ctx, pathVtd.instanceId(), visitedIds);
            }
            return baseVal;
        }
        CompositeTypeDef compDef = ctx.getCompositeTypeDef(baseVal);
        if (compDef != null) {
            return compDef.name();
        }
        return baseVal;
    }

    private static InstanceSnapshot findActiveValueTypeDefForDyn(
            InstanceRenderContext ctx,
            InstanceSnapshot vtdInst,
            String dynIdent
    ) {
        String targetFieldPos = "inst/" + dynIdent.substring(4);
        for (InstanceSnapshot row : ctx.queryAllCompositesOrdered()) {
            if (row.voided() || !Objects.equals(row.executionId(), vtdInst.executionId())) {
                continue;
            }
            String hostPos = row.position();
            if (!targetFieldPos.startsWith(hostPos + "/")) {
                continue;
            }
            String rem = targetFieldPos.substring(hostPos.length() + 1);
            if (rem.contains("/") || rem.contains("[")) {
                continue;
            }
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(row, rem);
            if (fRec == null || fRec.status() != FieldStatus.CONFIRMED) {
                return null;
            }
            ExtractionResultSnapshot res = fRec.result();
            if (res == null || res.valueKind() != ValueKind.DEF_DATA || res.status() != FieldStatus.CONFIRMED) {
                return null;
            }
            InstanceSnapshot defInst = ctx.findActiveComposite(res.childInstanceId());
            if (defInst != null
                    && Objects.equals(defInst.executionId(), vtdInst.executionId())
                    && "def/core/value_type_def".equals(defInst.type())) {
                return defInst;
            }
            return null;
        }
        return null;
    }

    private static InstanceSnapshot findActiveValueTypeDefForPath(
            InstanceRenderContext ctx,
            InstanceSnapshot vtdInst,
            String pathExpr
    ) {
        String pid = vtdInst.parentInstanceId();
        if (pid == null) {
            return null;
        }
        InstanceSnapshot cur = ctx.findActiveComposite(pid);
        if (cur == null || !Objects.equals(cur.executionId(), vtdInst.executionId())) {
            return null;
        }
        String[] segs = pathExpr.substring(1, pathExpr.length() - 1).split("\\.", -1);
        if (segs.length == 0) {
            return null;
        }
        for (int i = 0; i < segs.length - 1; i++) {
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(cur, segs[i]);
            if (fRec == null || fRec.status() != FieldStatus.CONFIRMED || fRec.result() == null) {
                return null;
            }
            ExtractionResultSnapshot res = fRec.result();
            if (res.status() != FieldStatus.CONFIRMED) {
                return null;
            }
            if (res.valueKind() == ValueKind.COMPOSITE) {
                InstanceSnapshot nxt = ctx.findActiveComposite(res.childInstanceId());
                if (nxt == null) {
                    return null;
                }
                cur = nxt;
            } else if (res.valueKind() == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(res.refTargetId());
                if (chased == null || !chased.isComposite()) {
                    return null;
                }
                cur = chased.compositeChild();
            } else {
                return null;
            }
        }

        FieldStateSnapshot defRec = DependencyPredicates.findFieldState(cur, segs[segs.length - 1]);
        if (defRec == null || defRec.status() != FieldStatus.CONFIRMED || defRec.result() == null) {
            return null;
        }
        ExtractionResultSnapshot defRes = defRec.result();
        if (defRes.valueKind() != ValueKind.DEF_DATA || defRes.status() != FieldStatus.CONFIRMED) {
            return null;
        }
        InstanceSnapshot target = ctx.findActiveComposite(defRes.childInstanceId());
        if (target != null && "def/core/value_type_def".equals(target.type())) {
            return target;
        }
        return null;
    }

    private static String renderInstanceTemplateParts(
            InstanceRenderContext ctx,
            InstanceSnapshot inst,
            List<TemplatePart> parts,
            Map<String, FieldDef> fDefById,
            Set<String> visitedIds
    ) {
        StringBuilder sb = new StringBuilder();
        for (TemplatePart part : parts) {
            switch (part) {
                case TemplatePart.TextPart tp -> sb.append(tp.text());
                case TemplatePart.SlotPart sp -> {
                    FieldDef fDef = fDefById.get(sp.field());
                    FieldStateSnapshot fRec = requireFieldState(inst, sp.field());
                    sb.append(renderFieldSlot(ctx, inst, fDef, fRec, visitedIds));
                }
                case TemplatePart.FragmentPart fp -> {
                    String nullableFid = findNullableSlotInFragment(fp.fragment(), fDefById);
                    if (nullableFid != null
                            && isFragmentConfirmedEmpty(fDefById.get(nullableFid), requireFieldState(inst, nullableFid))) {
                        sb.append(fp.empty());
                    } else {
                        sb.append(renderInstanceTemplateParts(ctx, inst, fp.fragment(), fDefById, visitedIds));
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String renderFieldSlot(
            InstanceRenderContext ctx,
            InstanceSnapshot inst,
            FieldDef fDef,
            FieldStateSnapshot fRec,
            Set<String> visitedIds
    ) {
        String placeholder = "（待补：" + fDef.name() + "）";
        if (fDef.quantity() != Quantity.LIST) {
            if (fRec.status() != FieldStatus.CONFIRMED) {
                return placeholder;
            }
            ExtractionResultSnapshot er = fRec.result();
            if (er == null || er.status() != FieldStatus.CONFIRMED) {
                return placeholder;
            }
            return renderConfirmedExtraction(ctx, inst, er, visitedIds);
        }

        List<ExtractionResultSnapshot> items = fRec.items();
        if (items.isEmpty()) {
            return fRec.status() == FieldStatus.CONFIRMED ? "" : placeholder;
        }
        List<String> renderedItems = new ArrayList<>(items.size());
        for (ExtractionResultSnapshot it : items) {
            if (it.status() != FieldStatus.CONFIRMED) {
                renderedItems.add(placeholder);
            } else {
                renderedItems.add(renderConfirmedExtraction(ctx, inst, it, visitedIds));
            }
        }
        return String.join("、", renderedItems);
    }

    private static String renderConfirmedExtraction(
            InstanceRenderContext ctx,
            InstanceSnapshot hostInst,
            ExtractionResultSnapshot er,
            Set<String> visitedIds
    ) {
        return switch (er.valueKind()) {
            case LITERAL -> er.literalValue();
            case COMPOSITE -> stripOneTrailingSentencePunct(
                    renderInstanceInternal(ctx, er.childInstanceId(), visitedIds)
            );
            case DEF_DATA -> renderInstanceInternal(ctx, er.childInstanceId(), visitedIds);
            case REF -> renderRefExtraction(ctx, hostInst, er.refTargetId(), visitedIds);
        };
    }

    private static String renderRefExtraction(
            InstanceRenderContext ctx,
            InstanceSnapshot hostInst,
            String refTargetId,
            Set<String> visitedIds
    ) {
        if (!hostInst.voided()) {
            ChasedActiveItem activeChased = ctx.chaseActiveListItem(refTargetId);
            if (activeChased != null && Objects.equals(
                    activeChased.ultimateItem().hostComposite().executionId(),
                    hostInst.executionId()
            )) {
                if (activeChased.isComposite()) {
                    return stripOneTrailingSentencePunct(
                            renderInstanceInternal(ctx, activeChased.compositeChild().instanceId(), visitedIds)
                    );
                }
                if (activeChased.extraction().status() == FieldStatus.CONFIRMED) {
                    return activeChased.extraction().literalValue();
                }
                return placeholderForListItemField(
                        ctx,
                        activeChased.ultimateItem().hostComposite(),
                        activeChased.ultimateItem().hostField()
                );
            }
        }

        // 回退：在同执行包含已作废节点在内的全量复合实例列表中沿引用链追底（对齐 reference_render.py require_active=False 回退）
        ChasedAnyItem anyChased = chaseListItemAcrossAllComposites(ctx, hostInst, refTargetId);
        if (anyChased == null) {
            throw new IllegalStateException("引用目标列表项不存在或引用成环: " + refTargetId);
        }
        if (anyChased.compositeChild() != null) {
            return stripOneTrailingSentencePunct(
                    renderInstanceInternal(ctx, anyChased.compositeChild().instanceId(), visitedIds)
            );
        }
        if (anyChased.extraction().status() == FieldStatus.CONFIRMED) {
            return anyChased.extraction().literalValue();
        }
        return placeholderForListItemField(ctx, anyChased.hostComposite(), anyChased.hostField());
    }

    private static String placeholderForListItemField(
            InstanceRenderContext ctx,
            InstanceSnapshot hostComposite,
            String hostField
    ) {
        CompositeTypeDef hostDef = ctx.requireCompositeTypeDef(hostComposite.type());
        for (FieldDef f : hostDef.fields()) {
            if (f.identifier().value().equals(hostField)) {
                return "（待补：" + f.name() + "）";
            }
        }
        throw new IllegalStateException("未在类型 " + hostComposite.type() + " 中找到字段定义: " + hostField);
    }

    private static boolean isFragmentConfirmedEmpty(FieldDef fDef, FieldStateSnapshot fRec) {
        if (fRec.status() != FieldStatus.CONFIRMED) {
            return false;
        }
        if (fDef.quantity() == Quantity.OPTIONAL) {
            return fRec.result() == null;
        }
        if (fDef.quantity() == Quantity.LIST) {
            return fRec.items().isEmpty();
        }
        return false;
    }

    // =========================================================================
    // 2. 内联复合参数值递归渲染
    // =========================================================================

    private static String renderInlineTemplateParts(
            InstanceRenderContext ctx,
            Map<String, ValData> fieldValues,
            List<TemplatePart> parts,
            Map<String, FieldDef> fDefById
    ) {
        StringBuilder sb = new StringBuilder();
        for (TemplatePart part : parts) {
            switch (part) {
                case TemplatePart.TextPart tp -> sb.append(tp.text());
                case TemplatePart.SlotPart sp -> sb.append(renderInlineSlot(ctx, fieldValues.get(sp.field())));
                case TemplatePart.FragmentPart fp -> {
                    String nullableFid = findNullableSlotInFragment(fp.fragment(), fDefById);
                    if (nullableFid != null && isInlineFieldEmpty(fieldValues.get(nullableFid))) {
                        sb.append(fp.empty());
                    } else {
                        sb.append(renderInlineTemplateParts(ctx, fieldValues, fp.fragment(), fDefById));
                    }
                }
            }
        }
        return sb.toString();
    }

    private static boolean isInlineFieldEmpty(ValData valData) {
        return switch (valData) {
            case ValData.EmptyVal ignored -> true;
            case ValData.ValListVal vlv -> vlv.items().isEmpty();
            case ValData.CompListVal clv -> clv.items().isEmpty();
            case ValData.RefListVal rlv -> rlv.itemIds().isEmpty();
            default -> false;
        };
    }

    private static String renderInlineSlot(InstanceRenderContext ctx, ValData valData) {
        return switch (valData) {
            case ValData.EmptyVal ignored -> "";
            case ValData.ValListVal vlv -> String.join("、", vlv.items());
            case ValData.CompListVal clv -> {
                List<String> out = new ArrayList<>(clv.items().size());
                for (ValData item : clv.items()) {
                    out.add(renderInlineSubItem(ctx, item));
                }
                yield String.join("、", out);
            }
            case ValData.RefListVal rlv -> {
                List<String> out = new ArrayList<>(rlv.itemIds().size());
                for (String iid : rlv.itemIds()) {
                    out.add(encodeActiveRefTargetForEmbed(ctx, iid));
                }
                yield String.join("、", out);
            }
            default -> renderInlineSubItem(ctx, valData);
        };
    }

    private static String renderInlineSubItem(InstanceRenderContext ctx, ValData valData) {
        return switch (valData) {
            case ValData.LiteralVal lv -> lv.value();
            case ValData.InstCompVal icv -> stripOneTrailingSentencePunct(
                    renderCompositeInstance(ctx, icv.instanceId())
            );
            case ValData.InlineCompVal subInline -> stripOneTrailingSentencePunct(
                    renderInlineComposite(ctx, subInline)
            );
            case ValData.RefSingleVal rsv -> encodeActiveRefTargetForEmbed(ctx, rsv.refTargetId());
            default -> throw new IllegalStateException("意外的内联复合单值种类: " + valData);
        };
    }

    private static String encodeActiveRefTargetForEmbed(InstanceRenderContext ctx, String refTargetId) {
        ChasedActiveItem chased = ctx.chaseActiveListItem(refTargetId);
        if (chased == null) {
            throw new IllegalStateException("内联复合引用目标未处于活跃完结态: " + refTargetId);
        }
        if (chased.isComposite()) {
            return stripOneTrailingSentencePunct(
                    renderCompositeInstance(ctx, chased.compositeChild().instanceId())
            );
        }
        return chased.extraction().literalValue();
    }

    // =========================================================================
    // 3. 内部辅助方法
    // =========================================================================

    private static String findNullableSlotInFragment(
            List<TemplatePart> fragmentParts,
            Map<String, FieldDef> fDefById
    ) {
        for (TemplatePart fp : fragmentParts) {
            if (fp instanceof TemplatePart.SlotPart sp) {
                FieldDef fDef = fDefById.get(sp.field());
                if (fDef != null && (fDef.quantity() == Quantity.OPTIONAL || fDef.quantity() == Quantity.LIST)) {
                    return sp.field();
                }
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

    private static FieldStateSnapshot requireFieldState(InstanceSnapshot inst, String fieldIdent) {
        FieldStateSnapshot fRec = DependencyPredicates.findFieldState(inst, fieldIdent);
        if (fRec == null) {
            throw new IllegalStateException("实例 " + inst.instanceId() + " 缺少字段状态: " + fieldIdent);
        }
        return fRec;
    }

    private static ChasedAnyItem chaseListItemAcrossAllComposites(
            InstanceRenderContext ctx,
            InstanceSnapshot hostInst,
            String targetItemId
    ) {
        String executionId = hostInst.executionId();
        Map<String, ChasedAnyItem> allItems = new HashMap<>();
        for (InstanceSnapshot host : ctx.queryAllCompositesOrdered()) {
            if (!Objects.equals(host.executionId(), executionId)) {
                continue;
            }
            for (FieldStateSnapshot fState : host.fields()) {
                if (fState.quantity() != Quantity.LIST) {
                    continue;
                }
                for (ExtractionResultSnapshot it : fState.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        InstanceSnapshot child = ctx.findComposite(it.childInstanceId());
                        if (child != null && Objects.equals(child.executionId(), executionId)) {
                            allItems.put(it.itemId(), new ChasedAnyItem(host, fState.field(), it, child));
                        }
                    } else {
                        allItems.put(it.itemId(), new ChasedAnyItem(host, fState.field(), it, null));
                    }
                }
            }
        }
        Set<String> seen = new HashSet<>();
        String curId = targetItemId;
        while (curId != null) {
            if (!seen.add(curId)) {
                return null;
            }
            ChasedAnyItem entry = allItems.get(curId);
            if (entry == null) {
                return null;
            }
            if (entry.extraction().valueKind() == ValueKind.REF) {
                curId = entry.extraction().refTargetId();
                continue;
            }
            return entry;
        }
        return null;
    }

    private static Map<String, String> buildBuiltinNameMap() {
        TypePackage pkg = BuiltinTypes.packageDef();
        Map<String, String> map = new LinkedHashMap<>();
        for (ValueTypeEntry vt : pkg.valueTypes()) {
            map.put(vt.identifier().format(), vt.name());
        }
        for (CompositeTypeDef ct : pkg.types()) {
            map.put(ct.identifier().format(), ct.name());
        }
        return Collections.unmodifiableMap(map);
    }

    private record ChasedAnyItem(
            InstanceSnapshot hostComposite,
            String hostField,
            ExtractionResultSnapshot extraction,
            InstanceSnapshot compositeChild
    ) {
    }
}
