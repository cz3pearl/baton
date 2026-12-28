package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.check.StaticChecker.DynamicSourceKind;
import me.mzj.baton.lang.check.StaticChecker.FinalizedDynamicFieldSource;
import me.mzj.baton.lang.check.StaticChecker.ResolvedArgumentValue;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CheckScope;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxSymbols;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 执行计划（{@code baton-plan/1}）推导构造器（规范 {@code 五、3}、{@code DEC-20261216-02}，计划 3.3）：
 * <ul>
 *   <li>接收已通过 {@code L1}/{@code L2} 校验且按不带版本 {@code identifier} 升序排列的 {@link LinkCheckResult}；</li>
 *   <li>同源复用 {@link StaticChecker}（{@code S10} 不动点、{@code S16} 动态路径解析、{@code D2} 传参预解析）与句法层
 *       {@link ExpressionParser}、{@link ValueParser}，精确推导全部 7 项内容；</li>
 *   <li>严格按 12 类对象固定规范键序组装（空数组一律保留 {@code []}，10 类条件标量键无值省略、绝不写 {@code null}），
 *       并在返回前执行 {@link ExecutionPlanValidator#validate(JsonNode, boolean)} 出厂自检。</li>
 * </ul>
 */
public final class ExecutionPlanBuilder {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ExecutionPlanBuilder() {
    }

    public static ObjectNode build(LinkCheckResult passedLinkResult) {
        Objects.requireNonNull(passedLinkResult, "passedLinkResult");
        if (!passedLinkResult.linked()) {
            throw new IllegalArgumentException("ExecutionPlanBuilder 仅接受已通过 L1/L2 校验的 LinkCheckResult");
        }

        String entryTypeText = passedLinkResult.entryType().format();
        List<CatalogEntry.FinalizedEntry> resolvedEntries = passedLinkResult.resolvedEntries();

        InMemoryTypeCatalog treeCatalog = InMemoryTypeCatalog.withBuiltins();
        for (CatalogEntry.FinalizedEntry entry : resolvedEntries) {
            treeCatalog.addFinalized(entry);
        }

        Map<String, Set<String>> byRefMap =
                StaticChecker.computeFinalizedTreeByRefParams(resolvedEntries, treeCatalog);

        ArrayNode staticTypes = NF.arrayNode();
        for (CatalogEntry.FinalizedEntry entry : resolvedEntries) {
            staticTypes.add(toStaticTypeSummaryJson(entry));
        }

        // 先按 (owner_identifier, 定义字段 S4 序号) 建立全部动态定义槽位（无使用处时保留 usages: []）
        Map<String, ObjectNode> slotMap = new LinkedHashMap<>();
        for (CatalogEntry.FinalizedEntry entry : resolvedEntries) {
            String ownerLabel = entry.fullName() + "@" + entry.version();
            for (FieldDef f : entry.definition().fields()) {
                if (f.type() instanceof BuiltinTypeRef b
                        && ("def/core/value_type_def".equals(b.name())
                        || "def/core/composite_type_def".equals(b.name()))) {
                    String definedAt = ownerLabel + "#" + f.identifier().value();
                    String defKind = "def/core/value_type_def".equals(b.name()) ? "值类型定义" : "复合类型定义";
                    ObjectNode slot = NF.objectNode();
                    slot.put("defined_at", definedAt);
                    slot.put("owner_type", ownerLabel);
                    slot.put("field", f.identifier().value());
                    slot.put("definition_kind", defKind);
                    slot.putArray("usages");
                    slotMap.put(definedAt, slot);
                }
            }
        }

        // 第一遍：推导各类型 params、field_order、fields、checks、dependencies，并填充 dynamic_slots[*].usages
        Map<String, PerTypeRaw> perTypeRaw = new LinkedHashMap<>();
        Map<String, List<String>> compEdges = new HashMap<>();
        Map<String, Boolean> hasDynComp = new HashMap<>();

        for (CatalogEntry.FinalizedEntry entry : resolvedEntries) {
            String ident = entry.fullName();
            int ver = entry.version();
            String tpLabel = ident + "@" + ver;
            CompositeTypeDef def = entry.definition();

            // 1. 参数传递方式（S10）
            Set<String> typeByRef = byRefMap.getOrDefault(tpLabel, Set.of());
            ArrayNode paramsOut = NF.arrayNode();
            for (ParamDef p : def.params()) {
                String pid = p.identifier().value();
                ObjectNode pNode = NF.objectNode();
                pNode.put("identifier", pid);
                pNode.put("quantity", p.quantity().label());
                pNode.put("type", p.type().format());
                pNode.put("passing_mode", typeByRef.contains(pid) ? "按引用" : "按值");
                paramsOut.add(pNode);
            }

            // 2. 字段处理顺序（S4）
            List<String> fieldOrderList = new ArrayList<>(def.fields().size());
            ArrayNode fieldOrderArr = NF.arrayNode();
            for (FieldDef f : def.fields()) {
                String fid = f.identifier().value();
                fieldOrderList.add(fid);
                fieldOrderArr.add(fid);
            }

            // 3 & 5 & 7. 字段类别/填写方式、动态槽位使用处、重生成依赖关系
            ArrayNode fieldsOut = NF.arrayNode();
            Map<String, String> fieldCategoryById = new HashMap<>(def.fields().size());
            ArrayNode depsOut = NF.arrayNode();
            List<String> curCompTargets = new ArrayList<>();
            boolean curHasDynComp = false;

            List<FieldDef> fields = def.fields();
            for (int fidx = 0; fidx < fields.size(); fidx++) {
                FieldDef f = fields.get(fidx);
                String fid = f.identifier().value();
                String fq = f.quantity().label();
                String cat;
                String vk;
                String target;
                String dynSource = null;
                String fillMode = null;

                if (f.refTarget() != null) {
                    cat = "值或引用";
                    vk = "引用";
                    target = f.refTarget().format();
                    fillMode = "选择";
                } else {
                    TypeRef ft = f.type();
                    if (ft instanceof DynamicFieldTypeRef dynRef) {
                        FinalizedDynamicFieldSource resolvedDyn = StaticChecker.resolveFinalizedDynamicField(
                                entry,
                                fidx,
                                dynRef.path(),
                                treeCatalog
                        );
                        dynSource = resolvedDyn.definedAt();
                        target = dynRef.format();
                        if (resolvedDyn.kind() == DynamicSourceKind.VALUE_DEF) {
                            cat = "值或引用";
                            vk = "动态值类型";
                            fillMode = "运行时确定";
                        } else {
                            cat = "复合";
                            vk = "动态复合类型";
                            curHasDynComp = true;
                        }

                        ArrayNode argPlans = NF.arrayNode();
                        for (ArgumentDef arg : f.arguments()) {
                            ResolvedArgumentValue resolvedArg = StaticChecker.resolveFinalizedArgumentValue(
                                    entry,
                                    fidx,
                                    arg,
                                    treeCatalog
                            );
                            ObjectNode argNode = NF.objectNode();
                            argNode.put("param", resolvedArg.param());
                            argNode.put("value", resolvedArg.value());
                            argNode.put("value_type", resolvedArg.valueType());
                            argNode.put("value_quantity", resolvedArg.valueQuantity().label());
                            argPlans.add(argNode);
                        }

                        ArrayNode sourcePathArr = NF.arrayNode();
                        for (String seg : dynRef.path()) {
                            sourcePathArr.add(seg);
                        }
                        ObjectNode usageNode = NF.objectNode();
                        usageNode.put("used_at", tpLabel + "#" + fid);
                        usageNode.put("owner_type", tpLabel);
                        usageNode.put("field", fid);
                        usageNode.put("quantity", fq);
                        usageNode.set("source_path", sourcePathArr);
                        usageNode.put("via_reference", resolvedDyn.viaReference());
                        usageNode.set("arguments", argPlans);

                        ObjectNode slotNode = slotMap.get(dynSource);
                        if (slotNode == null) {
                            throw new IllegalStateException("未找到动态槽位定义: " + dynSource);
                        }
                        ((ArrayNode) slotNode.get("usages")).add(usageNode);
                    } else if (ft instanceof BuiltinTypeRef b) {
                        String bName = b.name();
                        if (ExecutionPlanValidator.SIX_VALUE_BUILTINS.contains(bName)) {
                            cat = "值或引用";
                            vk = "内置值类型";
                            target = bName;
                            fillMode = ("def/core/boolean".equals(bName) || hasBelongsToSetCheck(fid, f.fieldChecks()))
                                    ? "选择"
                                    : "抽取";
                        } else if ("def/core/value_type_def".equals(bName)) {
                            cat = "定义";
                            vk = "值类型定义";
                            target = bName;
                        } else if ("def/core/composite_type_def".equals(bName)) {
                            cat = "定义";
                            vk = "复合类型定义";
                            target = bName;
                        } else {
                            throw new IllegalStateException("已定稿字段中出现意外的内置类型: " + bName);
                        }
                    } else if (ft instanceof StaticTypeRef st && st.version() != null) {
                        cat = "复合";
                        vk = "静态复合类型";
                        target = st.format();
                        curCompTargets.add(target);
                    } else {
                        throw new IllegalStateException("已定稿字段中出现未锁定版本的类型: " + ft);
                    }
                }

                fieldCategoryById.put(fid, cat);

                ObjectNode fItem = NF.objectNode();
                fItem.put("identifier", fid);
                fItem.put("quantity", fq);
                fItem.put("category", cat);
                fItem.put("value_kind", vk);
                fItem.put("target", target);
                if (dynSource != null) {
                    fItem.put("dynamic_source", dynSource);
                }
                if (fillMode != null) {
                    fItem.put("fill_mode", fillMode);
                }
                fieldsOut.add(fItem);

                // 同一 to_field 的重生成依赖边严格按：动态类型 -> 引用 -> 传参（按 arguments 定义序）
                if (dynSource != null && f.type() instanceof DynamicFieldTypeRef dynRef) {
                    List<String> dSegs = dynRef.path();
                    ArrayNode fpArr = NF.arrayNode();
                    dSegs.forEach(fpArr::add);
                    ObjectNode dep = NF.objectNode();
                    dep.put("kind", "动态类型");
                    dep.put("from_kind", "字段");
                    dep.put("from_field", dSegs.get(0));
                    dep.set("from_path", fpArr);
                    dep.put("to_field", fid);
                    dep.put("defined_at", dynSource);
                    depsOut.add(dep);
                }
                if (f.refTarget() != null) {
                    RefTarget rt = f.refTarget();
                    ArrayNode fpArr = NF.arrayNode();
                    fpArr.add(rt.format());
                    ObjectNode dep = NF.objectNode();
                    dep.put("kind", "引用");
                    if (rt.param()) {
                        dep.put("from_kind", "参数");
                        dep.put("from_param", rt.identifier().value());
                    } else {
                        dep.put("from_kind", "字段");
                        dep.put("from_field", rt.identifier().value());
                    }
                    dep.set("from_path", fpArr);
                    dep.put("to_field", fid);
                    depsOut.add(dep);
                }
                for (ArgumentDef arg : f.arguments()) {
                    ValueNode parsedArg = ValueParser.parseArgValue(arg.value());
                    if (parsedArg instanceof ValueNode.NameValue nv) {
                        List<String> segs = nv.segments();
                        ArrayNode fpArr = NF.arrayNode();
                        segs.forEach(fpArr::add);
                        ObjectNode dep = NF.objectNode();
                        dep.put("kind", "传参");
                        if (segs.get(0).startsWith("$")) {
                            dep.put("from_kind", "参数");
                            dep.put("from_param", segs.get(0).substring(1));
                        } else {
                            dep.put("from_kind", "字段");
                            dep.put("from_field", segs.get(0));
                        }
                        dep.set("from_path", fpArr);
                        dep.put("to_field", fid);
                        dep.put("to_param", arg.param().value());
                        depsOut.add(dep);
                    }
                }
            }

            compEdges.put(tpLabel, curCompTargets);
            hasDynComp.put(tpLabel, curHasDynComp);

            // 4. 校验由谁判、何时判（先按 S4 字段序排 field_checks，再排 type_checks）
            ArrayNode checksOut = NF.arrayNode();
            for (FieldDef f : fields) {
                String fid = f.identifier().value();
                Quantity fq = f.quantity();
                String fcat = fieldCategoryById.get(fid);
                List<CheckDef> fChecks = f.fieldChecks();
                for (int cidx = 0; cidx < fChecks.size(); cidx++) {
                    CheckDef c = fChecks.get(cidx);
                    CheckScope cscope = c.scope();
                    String atPos = tpLabel + "#" + fid + "/字段校验" + (cidx + 1);
                    if (c.form() == CheckForm.EXPRESSION) {
                        List<String> uf = extractUsedFieldsS4(c.content(), fieldOrderList);
                        String trig;
                        String cond;
                        if ("定义".equals(fcat)) {
                            trig = "本字段生成定义数据后立即判定";
                            cond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        } else if (fq == Quantity.LIST && cscope == CheckScope.EACH) {
                            trig = "本字段每项处理完毕后立即判定";
                            cond = "当前项及用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        } else {
                            trig = "本字段处理完毕后立即判定";
                            cond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        }
                        ObjectNode whenObj = NF.objectNode();
                        whenObj.put("trigger", trig);
                        whenObj.put("after_field", fid);
                        whenObj.put("condition", cond);

                        ArrayNode ufArr = NF.arrayNode();
                        uf.forEach(ufArr::add);
                        ObjectNode ckNode = NF.objectNode();
                        ckNode.put("at", atPos);
                        ckNode.put("kind", "字段校验");
                        ckNode.put("field", fid);
                        ckNode.put("scope", cscope.label());
                        ckNode.put("form", "表达式");
                        ckNode.put("judge", "系统");
                        ckNode.set("used_fields", ufArr);
                        ckNode.set("when", whenObj);
                        checksOut.add(ckNode);
                    } else if (c.form() == CheckForm.NATURAL) {
                        String trig;
                        if ("值或引用".equals(fcat)) {
                            if (cscope == CheckScope.SELF) {
                                trig = "内容通过类型检查之后";
                            } else if (cscope == CheckScope.EACH) {
                                trig = "每项内容通过类型检查之后";
                            } else {
                                trig = "全部项通过类型检查之后";
                            }
                        } else if ("复合".equals(fcat)) {
                            if (fq != Quantity.LIST) {
                                trig = "定位出处之后、进入下层实例之前";
                            } else if (cscope == CheckScope.WHOLE) {
                                trig = "列项通过列全核验之后、进入下层实例之前";
                            } else {
                                trig = "列项通过列全核验之后、该项进入下层实例之前";
                            }
                        } else {
                            trig = "生成定义数据之后、静态语义检查之前";
                        }
                        ObjectNode whenObj = NF.objectNode();
                        whenObj.put("trigger", trig);
                        whenObj.put("after_field", fid);

                        ObjectNode ckNode = NF.objectNode();
                        ckNode.put("at", atPos);
                        ckNode.put("kind", "字段校验");
                        ckNode.put("field", fid);
                        ckNode.put("scope", cscope.label());
                        ckNode.put("form", "自然语言");
                        ckNode.put("judge", "AI");
                        ckNode.set("when", whenObj);
                        checksOut.add(ckNode);
                    } else {
                        throw new IllegalStateException("静态类型字段校验不允许出现内置校验: " + atPos);
                    }
                }
            }

            List<CheckDef> tChecks = def.typeChecks();
            for (int cidx = 0; cidx < tChecks.size(); cidx++) {
                CheckDef c = tChecks.get(cidx);
                String atPos = tpLabel + "#类型校验" + (cidx + 1);
                if (c.form() == CheckForm.EXPRESSION) {
                    List<String> uf = extractUsedFieldsS4(c.content(), fieldOrderList);
                    ObjectNode whenObj = NF.objectNode();
                    if (!uf.isEmpty()) {
                        whenObj.put("trigger", "字段就绪后立即判定");
                        whenObj.put("after_field", uf.get(uf.size() - 1));
                        whenObj.put("condition", "用到的字段均已处理完毕且无待引导、受阻、暂缺");
                    } else {
                        whenObj.put("trigger", "实例开始时立即判定");
                        whenObj.put("condition", "用到的字段均已处理完毕且无待引导、受阻、暂缺");
                    }
                    ArrayNode ufArr = NF.arrayNode();
                    uf.forEach(ufArr::add);
                    ObjectNode ckNode = NF.objectNode();
                    ckNode.put("at", atPos);
                    ckNode.put("kind", "类型校验");
                    ckNode.put("scope", "本身");
                    ckNode.put("form", "表达式");
                    ckNode.put("judge", "系统");
                    ckNode.set("used_fields", ufArr);
                    ckNode.set("when", whenObj);
                    checksOut.add(ckNode);
                } else if (c.form() == CheckForm.NATURAL) {
                    ObjectNode whenObj = NF.objectNode();
                    whenObj.put("trigger", "全部字段处理完后、还原检查之前");

                    ObjectNode ckNode = NF.objectNode();
                    ckNode.put("at", atPos);
                    ckNode.put("kind", "类型校验");
                    ckNode.put("scope", "本身");
                    ckNode.put("form", "自然语言");
                    ckNode.put("judge", "AI");
                    ckNode.set("when", whenObj);
                    checksOut.add(ckNode);
                } else {
                    throw new IllegalStateException("静态类型校验不允许出现内置校验: " + atPos);
                }
            }

            perTypeRaw.put(tpLabel, new PerTypeRaw(
                    entry,
                    paramsOut,
                    fieldOrderArr,
                    fieldsOut,
                    checksOut,
                    depsOut
            ));
        }

        // 6. 可能的递归点（基于静态复合子实例图 G_comp 与 CanReachDynComp）
        boolean entryReachesDyn = ExecutionPlanValidator.canReachDynComp(entryTypeText, compEdges, hasDynComp);
        ArrayNode typePlans = NF.arrayNode();
        for (Map.Entry<String, PerTypeRaw> item : perTypeRaw.entrySet()) {
            String tpLabel = item.getKey();
            PerTypeRaw raw = item.getValue();
            ArrayNode rpsOut = NF.arrayNode();
            if (entryReachesDyn) {
                for (JsonNode fp : raw.fieldsOut()) {
                    String fid = fp.get("identifier").textValue();
                    String fVk = fp.get("value_kind").textValue();
                    if ("动态复合类型".equals(fVk)) {
                        ObjectNode rp = NF.objectNode();
                        rp.put("at", tpLabel + "#" + fid);
                        rp.put("field", fid);
                        rp.put("kind", "动态复合类型");
                        rp.put("compare_with", "路径上最近的动态复合类型实例");
                        rpsOut.add(rp);
                    } else if ("静态复合类型".equals(fVk)) {
                        String tgt = fp.get("target").textValue();
                        if (ExecutionPlanValidator.canReachDynComp(tgt, compEdges, hasDynComp)) {
                            ObjectNode rp = NF.objectNode();
                            rp.put("at", tpLabel + "#" + fid);
                            rp.put("field", fid);
                            rp.put("kind", "静态类型重入");
                            rp.put("target_type", tgt);
                            rp.put("compare_with", "该静态类型上一次出现的实例");
                            rpsOut.add(rp);
                        }
                    }
                }
            }

            ObjectNode tpNode = NF.objectNode();
            tpNode.put("type", tpLabel);
            tpNode.put("identifier", raw.entry().fullName());
            tpNode.put("version", raw.entry().version());
            tpNode.put("name", raw.entry().name());
            tpNode.set("params", raw.paramsOut());
            tpNode.set("field_order", raw.fieldOrderArr());
            tpNode.set("fields", raw.fieldsOut());
            tpNode.set("checks", raw.checksOut());
            tpNode.set("recursion_points", rpsOut);
            tpNode.set("dependencies", raw.depsOut());
            typePlans.add(tpNode);
        }

        ArrayNode dynamicSlots = NF.arrayNode();
        for (ObjectNode slot : slotMap.values()) {
            dynamicSlots.add(slot);
        }

        ObjectNode plan = NF.objectNode();
        plan.put("format", ExecutionPlanValidator.FORMAT_VERSION);
        plan.put("entry_type", entryTypeText);
        plan.set("static_types", staticTypes);
        plan.set("dynamic_slots", dynamicSlots);
        plan.set("type_plans", typePlans);

        return ExecutionPlanValidator.validate(plan, true);
    }

    public static ObjectNode toStaticTypeSummaryJson(CatalogEntry.FinalizedEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode dep = NF.objectNode();
        dep.put("type", entry.fullName() + "@" + entry.version());
        dep.put("identifier", entry.fullName());
        dep.put("version", entry.version());
        dep.put("name", entry.name());
        dep.put("deprecated", entry.deprecated());
        return dep;
    }

    private static boolean hasBelongsToSetCheck(String fieldIdent, List<CheckDef> checks) {
        for (CheckDef check : checks) {
            if (isBelongsToSetExpr(fieldIdent, check)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 规范 五、8 与 DEC-20261216-02：循环剥去任意多层外层 {@link ExprNode.GroupExpr} 括号结点后，
     * 根结点恰好为 {@code {本字段} 属于 {集合字面量}}。
     */
    public static boolean isBelongsToSetExpr(String fieldIdent, CheckDef check) {
        Objects.requireNonNull(fieldIdent, "fieldIdent");
        Objects.requireNonNull(check, "check");
        if (check.form() != CheckForm.EXPRESSION
                || (check.scope() != CheckScope.SELF && check.scope() != CheckScope.EACH)) {
            return false;
        }
        ExprNode node = ExpressionParser.parse(check.content());
        while (node instanceof ExprNode.GroupExpr group) {
            node = group.inner();
        }
        return node instanceof ExprNode.BinaryCondition bc
                && bc.op() == SyntaxSymbols.BinaryOp.IN
                && bc.left() instanceof ValueNode.NameValue nv
                && nv.segments().size() == 1
                && nv.segments().get(0).equals(fieldIdent)
                && bc.right() instanceof ValueNode.LiteralNode lit
                && lit.kind() == LiteralKind.SET;
    }

    /**
     * 从表达式语法树提取用到的本类型字段（不含 {@code $参数} 与文本字面量引号内文字），按本类型 S4 顺序去重排列。
     */
    private static List<String> extractUsedFieldsS4(String exprText, List<String> fieldOrder) {
        ExprNode ast = ExpressionParser.parse(exprText);
        Set<String> referenced = new HashSet<>();
        collectReferencedFields(ast, referenced);
        List<String> out = new ArrayList<>();
        for (String fid : fieldOrder) {
            if (referenced.contains(fid)) {
                out.add(fid);
            }
        }
        return out;
    }

    private static void collectReferencedFields(ExprNode node, Set<String> out) {
        switch (node) {
            case ExprNode.BinaryCondition bc -> {
                collectFromValue(bc.left(), out);
                collectFromValue(bc.right(), out);
            }
            case ExprNode.EmptyCondition ec -> collectFromValue(ec.operand(), out);
            case ExprNode.NotExpr ne -> collectReferencedFields(ne.operand(), out);
            case ExprNode.AndExpr ae -> {
                for (ExprNode sub : ae.operands()) {
                    collectReferencedFields(sub, out);
                }
            }
            case ExprNode.OrExpr oe -> {
                for (ExprNode sub : oe.operands()) {
                    collectReferencedFields(sub, out);
                }
            }
            case ExprNode.GroupExpr ge -> collectReferencedFields(ge.inner(), out);
        }
    }

    private static void collectFromValue(ValueNode value, Set<String> out) {
        if (value instanceof ValueNode.NameValue nv) {
            String head = nv.segments().get(0);
            if (!head.startsWith("$")) {
                out.add(head);
            }
        }
    }

    private record PerTypeRaw(
            CatalogEntry.FinalizedEntry entry,
            ArrayNode paramsOut,
            ArrayNode fieldOrderArr,
            ArrayNode fieldsOut,
            ArrayNode checksOut,
            ArrayNode depsOut
    ) {
    }
}
