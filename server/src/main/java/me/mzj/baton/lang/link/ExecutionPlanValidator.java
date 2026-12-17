package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code baton-plan/1} 执行计划快照全层结构、固定规范键序与跨节自洽校验器（规范 {@code 五、3}，计划 3.3，
 * 对齐 {@code docs/tests/README.md} 三、7（六））。
 */
public final class ExecutionPlanValidator {

    public static final String FORMAT_VERSION = "baton-plan/1";

    public static final Set<String> SIX_VALUE_BUILTINS = Set.of(
            "def/core/text",
            "def/core/number",
            "def/core/time_point",
            "def/core/time_span",
            "def/core/relative_time",
            "def/core/boolean"
    );

    public static final Set<String> COMPONENT_BUILTINS = Set.of(
            "def/core/field",
            "def/core/list_spec",
            "def/core/param",
            "def/core/argument",
            "def/core/check"
    );

    public static final Set<String> ALLOWED_ARG_VALUE_BUILTINS = Set.of(
            "def/core/text",
            "def/core/number",
            "def/core/time_point",
            "def/core/time_span",
            "def/core/relative_time",
            "def/core/boolean",
            "def/core/field",
            "def/core/list_spec",
            "def/core/param",
            "def/core/argument",
            "def/core/check"
    );

    public static final List<String> PLAN_TOP_KEYS = List.of(
            "format", "entry_type", "static_types", "dynamic_slots", "type_plans"
    );
    public static final List<String> STATIC_TYPE_KEYS = List.of(
            "type", "identifier", "version", "name", "deprecated"
    );
    public static final List<String> DYNAMIC_SLOT_KEYS = List.of(
            "defined_at", "owner_type", "field", "definition_kind", "usages"
    );
    public static final List<String> SLOT_USAGE_KEYS = List.of(
            "used_at", "owner_type", "field", "quantity", "source_path", "via_reference", "arguments"
    );
    public static final List<String> USAGE_ARG_KEYS = List.of(
            "param", "value", "value_type", "value_quantity"
    );
    public static final List<String> TYPE_PLAN_KEYS = List.of(
            "type", "identifier", "version", "name",
            "params", "field_order", "fields", "checks", "recursion_points", "dependencies"
    );
    public static final List<String> PARAM_PLAN_KEYS = List.of(
            "identifier", "quantity", "type", "passing_mode"
    );
    public static final List<String> FIELD_PLAN_KEYS = List.of(
            "identifier", "quantity", "category", "value_kind", "target", "dynamic_source", "fill_mode"
    );
    public static final List<String> CHECK_PLAN_KEYS = List.of(
            "at", "kind", "field", "scope", "form", "judge", "used_fields", "when"
    );
    public static final List<String> CHECK_WHEN_KEYS = List.of(
            "trigger", "after_field", "condition"
    );
    public static final List<String> RECURSION_POINT_KEYS = List.of(
            "at", "field", "kind", "target_type", "compare_with"
    );
    public static final List<String> DEPENDENCY_KEYS = List.of(
            "kind", "from_kind", "from_field", "from_param", "from_path", "to_field", "to_param", "defined_at"
    );

    private static final Map<String, Integer> DEP_KIND_RANK = Map.of(
            "动态类型", 0,
            "引用", 1,
            "传参", 2
    );

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ExecutionPlanValidator() {
    }

    public static ObjectNode validate(JsonNode plan, boolean strictKeyOrder) {
        ObjectNode top = checkPlanObj(
                plan,
                PLAN_TOP_KEYS,
                Set.copyOf(PLAN_TOP_KEYS),
                Set.copyOf(PLAN_TOP_KEYS),
                "plan",
                strictKeyOrder
        );
        String format = requireString(top.get("format"), "plan.format");
        if (!FORMAT_VERSION.equals(format)) {
            throw fail("plan.format: 必须为 '" + FORMAT_VERSION + "'，实际为 " + format);
        }
        String entryType = requireVersionedStaticType(top.get("entry_type"), "plan.entry_type").format();

        ArrayNode rawStaticTypes = requireArray(top.get("static_types"), "plan.static_types");
        ArrayNode rawDynamicSlots = requireArray(top.get("dynamic_slots"), "plan.dynamic_slots");
        ArrayNode rawTypePlans = requireArray(top.get("type_plans"), "plan.type_plans");

        // 1. static_types[*]
        ArrayNode outStatic = NF.arrayNode();
        List<StaticHead> staticHeads = new ArrayList<>(rawStaticTypes.size());
        Set<String> staticTypeSet = new LinkedHashSet<>();
        String prevStaticIdent = null;
        for (int idx = 0; idx < rawStaticTypes.size(); idx++) {
            String where = "plan.static_types[" + idx + "]";
            ObjectNode stObj = checkPlanObj(
                    rawStaticTypes.get(idx),
                    STATIC_TYPE_KEYS,
                    Set.copyOf(STATIC_TYPE_KEYS),
                    Set.copyOf(STATIC_TYPE_KEYS),
                    where,
                    strictKeyOrder
            );
            StaticTypeRef typeRef = requireVersionedStaticType(stObj.get("type"), where + ".type");
            String ident = requireUnversionedStaticType(stObj.get("identifier"), where + ".identifier");
            int ver = requirePositiveInt(stObj.get("version"), where + ".version");
            if (!ident.equals(typeRef.name()) || ver != typeRef.version()) {
                throw fail(where + ": type 与 identifier@version 不一致");
            }
            String name = requirePureText(stObj.get("name"), where + ".name");
            requireBoolean(stObj.get("deprecated"), where + ".deprecated");
            if (prevStaticIdent != null && ident.compareTo(prevStaticIdent) <= 0) {
                throw fail("plan.static_types: 必须按 identifier 严格升序排列且不重复");
            }
            prevStaticIdent = ident;
            staticTypeSet.add(typeRef.format());
            staticHeads.add(new StaticHead(typeRef.format(), ident, ver, name));
            outStatic.add(stObj);
        }
        if (staticHeads.isEmpty()) {
            throw fail("plan.static_types: 不能为空（至少包含 entry_type）");
        }
        if (!staticTypeSet.contains(entryType)) {
            throw fail("plan.entry_type: " + entryType + " 必须出现在 plan.static_types 中");
        }

        // 2. dynamic_slots[*]
        ArrayNode outSlots = NF.arrayNode();
        String prevSlotOwner = null;
        for (int idx = 0; idx < rawDynamicSlots.size(); idx++) {
            String where = "plan.dynamic_slots[" + idx + "]";
            ObjectNode slObj = checkPlanObj(
                    rawDynamicSlots.get(idx),
                    DYNAMIC_SLOT_KEYS,
                    Set.copyOf(DYNAMIC_SLOT_KEYS),
                    Set.copyOf(DYNAMIC_SLOT_KEYS),
                    where,
                    strictKeyOrder
            );
            StaticTypeRef ownerRef = requireVersionedStaticType(slObj.get("owner_type"), where + ".owner_type");
            String slotField = requireIdent(slObj.get("field"), where + ".field");
            String definedAt = requireString(slObj.get("defined_at"), where + ".defined_at");
            if (!definedAt.equals(ownerRef.format() + "#" + slotField)) {
                throw fail(where + ".defined_at: 必须等于 owner_type#field");
            }
            String defKind = requireString(slObj.get("definition_kind"), where + ".definition_kind");
            if (!"值类型定义".equals(defKind) && !"复合类型定义".equals(defKind)) {
                throw fail(where + ".definition_kind: 取值不合法 " + defKind);
            }
            ArrayNode rawUsages = requireArray(slObj.get("usages"), where + ".usages");
            if (prevSlotOwner != null && ownerRef.name().compareTo(prevSlotOwner) < 0) {
                throw fail("plan.dynamic_slots: 必须按 owner_type 的 identifier 升序排列");
            }
            prevSlotOwner = ownerRef.name();

            ArrayNode outUsages = NF.arrayNode();
            String prevUsageOwner = null;
            for (int uidx = 0; uidx < rawUsages.size(); uidx++) {
                String uwhere = where + ".usages[" + uidx + "]";
                ObjectNode uObj = checkPlanObj(
                        rawUsages.get(uidx),
                        SLOT_USAGE_KEYS,
                        Set.copyOf(SLOT_USAGE_KEYS),
                        Set.copyOf(SLOT_USAGE_KEYS),
                        uwhere,
                        strictKeyOrder
                );
                StaticTypeRef uOwnerRef = requireVersionedStaticType(uObj.get("owner_type"), uwhere + ".owner_type");
                String uField = requireIdent(uObj.get("field"), uwhere + ".field");
                String usedAt = requireString(uObj.get("used_at"), uwhere + ".used_at");
                if (!usedAt.equals(uOwnerRef.format() + "#" + uField)) {
                    throw fail(uwhere + ".used_at: 必须等于 owner_type#field");
                }
                requireQuantity(uObj.get("quantity"), uwhere + ".quantity");
                ArrayNode rawSourcePath = requireArray(uObj.get("source_path"), uwhere + ".source_path");
                if (rawSourcePath.isEmpty()) {
                    throw fail(uwhere + ".source_path: 必须是非空标识符数组");
                }
                List<String> sourcePathSegs = new ArrayList<>(rawSourcePath.size());
                for (int sidx = 0; sidx < rawSourcePath.size(); sidx++) {
                    sourcePathSegs.add(requireIdent(rawSourcePath.get(sidx), uwhere + ".source_path[" + sidx + "]"));
                }
                if (!sourcePathSegs.get(sourcePathSegs.size() - 1).equals(slotField)) {
                    throw fail(uwhere + ".source_path: 末段必须等于槽位定义字段 " + slotField);
                }
                boolean viaRef = requireBoolean(uObj.get("via_reference"), uwhere + ".via_reference");
                if (sourcePathSegs.size() == 1 && viaRef) {
                    throw fail(uwhere + ".via_reference: 单段路径不能为 true");
                }
                ArrayNode rawArgs = requireArray(uObj.get("arguments"), uwhere + ".arguments");
                if (prevUsageOwner != null && uOwnerRef.name().compareTo(prevUsageOwner) < 0) {
                    throw fail(where + ".usages: 必须按使用处 owner_type 的 identifier 升序排列");
                }
                prevUsageOwner = uOwnerRef.name();

                ArrayNode outArgs = NF.arrayNode();
                Set<String> seenUsageParams = new HashSet<>();
                for (int aidx = 0; aidx < rawArgs.size(); aidx++) {
                    String awhere = uwhere + ".arguments[" + aidx + "]";
                    ObjectNode aObj = checkPlanObj(
                            rawArgs.get(aidx),
                            USAGE_ARG_KEYS,
                            Set.copyOf(USAGE_ARG_KEYS),
                            Set.copyOf(USAGE_ARG_KEYS),
                            awhere,
                            strictKeyOrder
                    );
                    String aparam = requireIdent(aObj.get("param"), awhere + ".param");
                    if (!seenUsageParams.add(aparam)) {
                        throw fail(awhere + ".param: 同一使用处参数 " + aparam + " 传参重复");
                    }
                    String aval = requireString(aObj.get("value"), awhere + ".value");
                    try {
                        ValueParser.parseArgValue(aval);
                    } catch (SyntaxException ex) {
                        throw fail(awhere + ".value: 传参值不合句法 " + aval);
                    }
                    String avt = requireString(aObj.get("value_type"), awhere + ".value_type");
                    TypeRef vtRef;
                    try {
                        vtRef = TypeRef.parse(avt);
                    } catch (LexException ex) {
                        throw fail(awhere + ".value_type: 类型名不合法 " + avt);
                    }
                    if (vtRef instanceof BuiltinTypeRef b) {
                        if (!ALLOWED_ARG_VALUE_BUILTINS.contains(b.name())) {
                            throw fail(awhere + ".value_type: 内置类型须为 6 种内置值类型或 5 种内置定义部件复合类型之一");
                        }
                    } else if (vtRef instanceof StaticTypeRef st && st.version() != null) {
                        if (!staticTypeSet.contains(avt)) {
                            throw fail(awhere + ".value_type: 静态复合类型 " + avt + " 不在 plan.static_types 闭包中");
                        }
                    } else {
                        throw fail(awhere + ".value_type: 复合类型须写带版本静态类型名");
                    }
                    requireQuantity(aObj.get("value_quantity"), awhere + ".value_quantity");
                    outArgs.add(aObj);
                }
                uObj.set("arguments", outArgs);
                outUsages.add(uObj);
            }
            slObj.set("usages", outUsages);
            outSlots.add(slObj);
        }

        // 3. type_plans[*]
        ArrayNode outTypePlans = NF.arrayNode();
        List<StaticHead> tpHeads = new ArrayList<>(rawTypePlans.size());
        String prevTpIdent = null;
        for (int idx = 0; idx < rawTypePlans.size(); idx++) {
            String where = "plan.type_plans[" + idx + "]";
            ObjectNode tpObj = checkPlanObj(
                    rawTypePlans.get(idx),
                    TYPE_PLAN_KEYS,
                    Set.copyOf(TYPE_PLAN_KEYS),
                    Set.copyOf(TYPE_PLAN_KEYS),
                    where,
                    strictKeyOrder
            );
            StaticTypeRef tpRef = requireVersionedStaticType(tpObj.get("type"), where + ".type");
            String tpIdent = requireUnversionedStaticType(tpObj.get("identifier"), where + ".identifier");
            int tpVer = requirePositiveInt(tpObj.get("version"), where + ".version");
            if (!tpIdent.equals(tpRef.name()) || tpVer != tpRef.version()) {
                throw fail(where + ": type 与 identifier@version 不一致");
            }
            String tpName = requirePureText(tpObj.get("name"), where + ".name");
            if (prevTpIdent != null && tpIdent.compareTo(prevTpIdent) <= 0) {
                throw fail("plan.type_plans: 必须按 identifier 严格升序排列且不重复");
            }
            prevTpIdent = tpIdent;
            tpHeads.add(new StaticHead(tpRef.format(), tpIdent, tpVer, tpName));

            ArrayNode rawParams = requireArray(tpObj.get("params"), where + ".params");
            ArrayNode rawFieldOrder = requireArray(tpObj.get("field_order"), where + ".field_order");
            ArrayNode rawFields = requireArray(tpObj.get("fields"), where + ".fields");
            ArrayNode rawChecks = requireArray(tpObj.get("checks"), where + ".checks");
            ArrayNode rawRps = requireArray(tpObj.get("recursion_points"), where + ".recursion_points");
            ArrayNode rawDeps = requireArray(tpObj.get("dependencies"), where + ".dependencies");

            // params[*]
            ArrayNode outParams = NF.arrayNode();
            Map<String, ObjectNode> paramMap = new LinkedHashMap<>();
            for (int pidx = 0; pidx < rawParams.size(); pidx++) {
                String pwhere = where + ".params[" + pidx + "]";
                ObjectNode pmObj = checkPlanObj(
                        rawParams.get(pidx),
                        PARAM_PLAN_KEYS,
                        Set.copyOf(PARAM_PLAN_KEYS),
                        Set.copyOf(PARAM_PLAN_KEYS),
                        pwhere,
                        strictKeyOrder
                );
                String pid = requireIdent(pmObj.get("identifier"), pwhere + ".identifier");
                if (paramMap.containsKey(pid)) {
                    throw fail(pwhere + ".identifier: 参数标识符重复 " + pid);
                }
                String pQty = requireQuantity(pmObj.get("quantity"), pwhere + ".quantity");
                String pType = requireString(pmObj.get("type"), pwhere + ".type");
                TypeRef pTypeRef;
                try {
                    pTypeRef = TypeRef.parse(pType);
                } catch (LexException ex) {
                    throw fail(pwhere + ".type: 参数类型不合法 " + pType);
                }
                if (pTypeRef instanceof DynamicFieldTypeRef) {
                    throw fail(pwhere + ".type: 参数类型不能是动态类型 " + pType);
                }
                if (pTypeRef instanceof BuiltinTypeRef b) {
                    if (!SIX_VALUE_BUILTINS.contains(b.name())) {
                        throw fail(pwhere + ".type: 内置参数类型须为 6 种值类型之一 " + pType);
                    }
                } else if (pTypeRef instanceof StaticTypeRef st) {
                    if (st.version() == null) {
                        throw fail(pwhere + ".type: 静态参数类型须带版本号");
                    }
                    if (!staticTypeSet.contains(pType)) {
                        throw fail(pwhere + ".type: 静态参数类型 " + pType + " 不在 plan.static_types 闭包中");
                    }
                }
                String passingMode = requireString(pmObj.get("passing_mode"), pwhere + ".passing_mode");
                if (!"按值".equals(passingMode) && !"按引用".equals(passingMode)) {
                    throw fail(pwhere + ".passing_mode: 取值不合法 " + passingMode);
                }
                if ("按引用".equals(passingMode) && !"列表".equals(pQty)) {
                    throw fail(pwhere + ".passing_mode: 非列表参数不能按引用传递");
                }
                paramMap.put(pid, pmObj);
                outParams.add(pmObj);
            }
            tpObj.set("params", outParams);

            // field_order
            if (rawFieldOrder.isEmpty()) {
                throw fail(where + ".field_order: 至少须包含 1 个字段");
            }
            List<String> fieldOrderList = new ArrayList<>(rawFieldOrder.size());
            Map<String, Integer> foIndex = new HashMap<>(rawFieldOrder.size());
            for (int fidx = 0; fidx < rawFieldOrder.size(); fidx++) {
                String fid = requireIdent(rawFieldOrder.get(fidx), where + ".field_order[" + fidx + "]");
                if (foIndex.put(fid, fidx) != null) {
                    throw fail(where + ".field_order: 字段标识符重复 " + fid);
                }
                fieldOrderList.add(fid);
            }

            // fields[*]
            ArrayNode outFields = NF.arrayNode();
            Map<String, ObjectNode> fieldMap = new LinkedHashMap<>();
            List<String> actualFieldIds = new ArrayList<>(rawFields.size());
            int lastFoPos = -1;
            Set<String> fieldRequired = Set.of("identifier", "quantity", "category", "value_kind", "target");
            Set<String> fieldAllowed = Set.copyOf(FIELD_PLAN_KEYS);
            for (int fidx = 0; fidx < rawFields.size(); fidx++) {
                String fwhere = where + ".fields[" + fidx + "]";
                ObjectNode fdObj = checkPlanObj(
                        rawFields.get(fidx),
                        FIELD_PLAN_KEYS,
                        fieldRequired,
                        fieldAllowed,
                        fwhere,
                        strictKeyOrder
                );
                String fid = requireIdent(fdObj.get("identifier"), fwhere + ".identifier");
                Integer curFoPos = foIndex.get(fid);
                if (curFoPos == null) {
                    throw fail(fwhere + ".identifier: " + fid + " 不在 field_order 中");
                }
                if (curFoPos <= lastFoPos) {
                    throw fail(fwhere + ": fields 未按 field_order 的 S4 顺序排列");
                }
                lastFoPos = curFoPos;
                String fQty = requireQuantity(fdObj.get("quantity"), fwhere + ".quantity");
                String cat = requireString(fdObj.get("category"), fwhere + ".category");
                String vk = requireString(fdObj.get("value_kind"), fwhere + ".value_kind");
                String tgt = requireString(fdObj.get("target"), fwhere + ".target");

                switch (cat) {
                    case "值或引用" -> {
                        if (!"内置值类型".equals(vk) && !"引用".equals(vk) && !"动态值类型".equals(vk)) {
                            throw fail(fwhere + ".value_kind: 与 category='值或引用' 不匹配 (" + vk + ")");
                        }
                    }
                    case "定义" -> {
                        if (!"值类型定义".equals(vk) && !"复合类型定义".equals(vk)) {
                            throw fail(fwhere + ".value_kind: 与 category='定义' 不匹配 (" + vk + ")");
                        }
                        if (!"必填".equals(fQty)) {
                            throw fail(fwhere + ".quantity: 定义字段必须为 '必填'");
                        }
                    }
                    case "复合" -> {
                        if (!"静态复合类型".equals(vk) && !"动态复合类型".equals(vk)) {
                            throw fail(fwhere + ".value_kind: 与 category='复合' 不匹配 (" + vk + ")");
                        }
                    }
                    default -> throw fail(fwhere + ".category: 取值不合法 " + cat);
                }

                boolean needDynSrc = "动态值类型".equals(vk) || "动态复合类型".equals(vk);
                if (fdObj.has("dynamic_source") != needDynSrc) {
                    throw fail(fwhere + ".dynamic_source: 条件键出现与否不符合 value_kind=" + vk);
                }
                if (needDynSrc) {
                    requireDefFieldPos(fdObj.get("dynamic_source"), fwhere + ".dynamic_source");
                }

                boolean needFill = "值或引用".equals(cat);
                if (fdObj.has("fill_mode") != needFill) {
                    throw fail(fwhere + ".fill_mode: 仅当 category=='值或引用' 时写出");
                }
                if (needFill) {
                    String fm = requireString(fdObj.get("fill_mode"), fwhere + ".fill_mode");
                    if ("动态值类型".equals(vk) && !"运行时确定".equals(fm)) {
                        throw fail(fwhere + ".fill_mode: 动态值类型必须为 '运行时确定'");
                    } else if ("引用".equals(vk) && !"选择".equals(fm)) {
                        throw fail(fwhere + ".fill_mode: 引用字段必须为 '选择'");
                    } else if ("内置值类型".equals(vk) && !"选择".equals(fm) && !"抽取".equals(fm)) {
                        throw fail(fwhere + ".fill_mode: 内置值类型必须为 '选择' 或 '抽取'");
                    }
                }

                switch (vk) {
                    case "引用" -> {
                        RefTarget refTarget;
                        try {
                            refTarget = RefTarget.parse(tgt);
                        } catch (LexException ex) {
                            throw fail(fwhere + ".target: 引用目标不合法 " + tgt);
                        }
                        if (refTarget.param()) {
                            ObjectNode pref = paramMap.get(refTarget.identifier().value());
                            if (pref == null || !"列表".equals(pref.get("quantity").textValue())) {
                                throw fail(fwhere + ".target: 引用目标 " + tgt + " 必须是本类型已声明的列表参数");
                            }
                        } else {
                            String refFieldId = refTarget.identifier().value();
                            Integer refPos = foIndex.get(refFieldId);
                            if (refPos == null || refPos >= curFoPos) {
                                throw fail(fwhere + ".target: 引用目标 " + tgt + " 必须是排在本字段前面的本类型字段");
                            }
                            ObjectNode prevFd = fieldMap.get(refFieldId);
                            if (prevFd == null || !"列表".equals(prevFd.get("quantity").textValue())) {
                                throw fail(fwhere + ".target: 被引用字段 " + tgt + " 必须是列表字段");
                            }
                        }
                    }
                    case "动态值类型", "动态复合类型" -> {
                        TypeRef parsedDyn;
                        try {
                            parsedDyn = TypeRef.parse(tgt);
                        } catch (LexException ex) {
                            throw fail(fwhere + ".target: 动态类型路径不合法 " + tgt);
                        }
                        if (!(parsedDyn instanceof DynamicFieldTypeRef dynRef)) {
                            throw fail(fwhere + ".target: 动态类型路径不合法 " + tgt);
                        }
                        List<String> dPath = dynRef.path();
                        Integer headPos = foIndex.get(dPath.get(0));
                        if (headPos == null || headPos >= curFoPos) {
                            throw fail(fwhere + ".target: 动态路径首段 " + dPath.get(0) + " 必须是排在本字段前面的字段");
                        }
                        String dynSrcText = fdObj.get("dynamic_source").textValue();
                        int hash = dynSrcText.indexOf('#');
                        String dsOwner = dynSrcText.substring(0, hash);
                        String dsField = dynSrcText.substring(hash + 1);
                        if (!staticTypeSet.contains(dsOwner)) {
                            throw fail(fwhere + ".dynamic_source: 所属类型 " + dsOwner + " 不在 plan.static_types 闭包中");
                        }
                        if (!dPath.get(dPath.size() - 1).equals(dsField)) {
                            throw fail(fwhere + ".target: 动态路径末段 " + dPath.get(dPath.size() - 1)
                                    + " 与 dynamic_source 定义字段 " + dsField + " 不一致");
                        }
                    }
                    case "内置值类型" -> {
                        if (!SIX_VALUE_BUILTINS.contains(tgt)) {
                            throw fail(fwhere + ".target: 内置值类型不合法 " + tgt);
                        }
                    }
                    case "值类型定义" -> {
                        if (!"def/core/value_type_def".equals(tgt)) {
                            throw fail(fwhere + ".target: 必须为 def/core/value_type_def");
                        }
                    }
                    case "复合类型定义" -> {
                        if (!"def/core/composite_type_def".equals(tgt)) {
                            throw fail(fwhere + ".target: 必须为 def/core/composite_type_def");
                        }
                    }
                    case "静态复合类型" -> {
                        requireVersionedStaticType(fdObj.get("target"), fwhere + ".target");
                        if (!staticTypeSet.contains(tgt)) {
                            throw fail(fwhere + ".target: 静态复合类型 " + tgt + " 不在 plan.static_types 闭包中");
                        }
                    }
                    default -> throw fail(fwhere + ".value_kind: 未知种类 " + vk);
                }

                actualFieldIds.add(fid);
                fieldMap.put(fid, fdObj);
                outFields.add(fdObj);
            }
            if (!actualFieldIds.equals(fieldOrderList)) {
                throw fail(where + ".fields: 必须与 field_order 按 S4 顺序完整对应，不得缺项或为空");
            }
            tpObj.set("fields", outFields);

            // checks[*]
            ArrayNode outChecks = NF.arrayNode();
            boolean seenTypeCheck = false;
            int lastCheckFieldPos = -1;
            int fieldCheckSeq = 0;
            int typeCheckSeq = 0;
            Set<String> checkRequired = Set.of("at", "kind", "scope", "form", "judge", "when");
            Set<String> checkAllowed = Set.copyOf(CHECK_PLAN_KEYS);
            for (int cidx = 0; cidx < rawChecks.size(); cidx++) {
                String cwhere = where + ".checks[" + cidx + "]";
                ObjectNode ckObj = checkPlanObj(
                        rawChecks.get(cidx),
                        CHECK_PLAN_KEYS,
                        checkRequired,
                        checkAllowed,
                        cwhere,
                        strictKeyOrder
                );
                String kind = requireString(ckObj.get("kind"), cwhere + ".kind");
                if (!"字段校验".equals(kind) && !"类型校验".equals(kind)) {
                    throw fail(cwhere + ".kind: 取值不合法 " + kind);
                }
                if (ckObj.has("field") != "字段校验".equals(kind)) {
                    throw fail(cwhere + ".field: 仅当 kind=='字段校验' 时写出");
                }
                String atText = requireString(ckObj.get("at"), cwhere + ".at");
                try {
                    DefPosition.parse(atText);
                } catch (LexException ex) {
                    throw fail(cwhere + ".at: 定义位置不合法 " + atText);
                }
                String scope = requireString(ckObj.get("scope"), cwhere + ".scope");
                if ("字段校验".equals(kind)) {
                    if (seenTypeCheck) {
                        throw fail(cwhere + ": 字段校验必须排在类型校验之前");
                    }
                    String cf = requireIdent(ckObj.get("field"), cwhere + ".field");
                    Integer curCfPos = foIndex.get(cf);
                    if (curCfPos == null) {
                        throw fail(cwhere + ".field: " + cf + " 不在 field_order 中");
                    }
                    if (curCfPos < lastCheckFieldPos) {
                        throw fail(cwhere + ": 字段校验未按 S4 字段顺序排列");
                    }
                    if (curCfPos > lastCheckFieldPos) {
                        lastCheckFieldPos = curCfPos;
                        fieldCheckSeq = 1;
                    } else {
                        fieldCheckSeq++;
                    }
                    String expAt = tpRef.format() + "#" + cf + "/字段校验" + fieldCheckSeq;
                    if (!expAt.equals(atText)) {
                        throw fail(cwhere + ".at: 序号须从 1 连续递增，期望 " + expAt + "，实际 " + atText);
                    }
                    ObjectNode cfPlan = fieldMap.get(cf);
                    if ("列表".equals(cfPlan.get("quantity").textValue())) {
                        if (!"每项".equals(scope) && !"整体".equals(scope)) {
                            throw fail(cwhere + ".scope: 列表字段校验的 scope 须为 '每项' 或 '整体'");
                        }
                    } else if (!"本身".equals(scope)) {
                        throw fail(cwhere + ".scope: 非列表字段校验的 scope 须为 '本身'");
                    }
                } else {
                    seenTypeCheck = true;
                    typeCheckSeq++;
                    String expAt = tpRef.format() + "#类型校验" + typeCheckSeq;
                    if (!expAt.equals(atText)) {
                        throw fail(cwhere + ".at: 序号须从 1 连续递增，期望 " + expAt + "，实际 " + atText);
                    }
                    if (!"本身".equals(scope)) {
                        throw fail(cwhere + ".scope: 类型校验的 scope 必须恒为 '本身'");
                    }
                }

                String form = requireString(ckObj.get("form"), cwhere + ".form");
                if (!"表达式".equals(form) && !"自然语言".equals(form)) {
                    throw fail(cwhere + ".form: 取值不合法（仅允许 '表达式' 或 '自然语言'，拒绝 '内置' 等）: " + form);
                }
                String expJudge = "表达式".equals(form) ? "系统" : "AI";
                String actualJudge = requireString(ckObj.get("judge"), cwhere + ".judge");
                if (!expJudge.equals(actualJudge)) {
                    throw fail(cwhere + ".judge: 期望 " + expJudge + "，实际 " + actualJudge);
                }

                if (ckObj.has("used_fields") != "表达式".equals(form)) {
                    throw fail(cwhere + ".used_fields: 仅当 form=='表达式' 时写出");
                }
                List<String> ufList = new ArrayList<>();
                if ("表达式".equals(form)) {
                    ArrayNode ufArr = requireArray(ckObj.get("used_fields"), cwhere + ".used_fields");
                    int prevUfPos = -1;
                    for (int uidx = 0; uidx < ufArr.size(); uidx++) {
                        String ufid = requireIdent(ufArr.get(uidx), cwhere + ".used_fields[" + uidx + "]");
                        Integer ufPos = foIndex.get(ufid);
                        if (ufPos == null || ufPos <= prevUfPos) {
                            throw fail(cwhere + ".used_fields: 须属于本类型字段并按 S4 严格升序去重");
                        }
                        if ("字段校验".equals(kind) && ufPos > foIndex.get(ckObj.get("field").textValue())) {
                            throw fail(cwhere + ".used_fields: 字段校验不能引用排在本字段后面的字段");
                        }
                        prevUfPos = ufPos;
                        ufList.add(ufid);
                    }
                }

                ObjectNode wObj = checkPlanObj(
                        ckObj.get("when"),
                        CHECK_WHEN_KEYS,
                        Set.of("trigger"),
                        Set.copyOf(CHECK_WHEN_KEYS),
                        cwhere + ".when",
                        strictKeyOrder
                );
                String actualTrig = requireString(wObj.get("trigger"), cwhere + ".when.trigger");
                if (actualTrig.isEmpty()) {
                    throw fail(cwhere + ".when.trigger: 必须是非空字符串");
                }

                String expTrig;
                String expAfter;
                String expCond;
                if ("字段校验".equals(kind)) {
                    String cf = ckObj.get("field").textValue();
                    expAfter = cf;
                    ObjectNode cfPlan = fieldMap.get(cf);
                    String fcat = cfPlan.get("category").textValue();
                    String fq = cfPlan.get("quantity").textValue();
                    if ("表达式".equals(form)) {
                        if ("定义".equals(fcat)) {
                            expTrig = "本字段生成定义数据后立即判定";
                            expCond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        } else if ("列表".equals(fq) && "每项".equals(scope)) {
                            expTrig = "本字段每项处理完毕后立即判定";
                            expCond = "当前项及用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        } else {
                            expTrig = "本字段处理完毕后立即判定";
                            expCond = "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        }
                    } else {
                        expCond = null;
                        if ("值或引用".equals(fcat)) {
                            if ("本身".equals(scope)) {
                                expTrig = "内容通过类型检查之后";
                            } else if ("每项".equals(scope)) {
                                expTrig = "每项内容通过类型检查之后";
                            } else {
                                expTrig = "全部项通过类型检查之后";
                            }
                        } else if ("复合".equals(fcat)) {
                            if (!"列表".equals(fq)) {
                                expTrig = "定位出处之后、进入下层实例之前";
                            } else if ("整体".equals(scope)) {
                                expTrig = "列项通过列全核验之后、进入下层实例之前";
                            } else {
                                expTrig = "列项通过列全核验之后、该项进入下层实例之前";
                            }
                        } else {
                            expTrig = "生成定义数据之后、静态语义检查之前";
                        }
                    }
                } else {
                    if ("表达式".equals(form)) {
                        expCond = "用到的字段均已处理完毕且无待引导、受阻、暂缺";
                        if (!ufList.isEmpty()) {
                            expAfter = ufList.get(ufList.size() - 1);
                            expTrig = "字段就绪后立即判定";
                        } else {
                            expAfter = null;
                            expTrig = "实例开始时立即判定";
                        }
                    } else {
                        expAfter = null;
                        expCond = null;
                        expTrig = "全部字段处理完后、还原检查之前";
                    }
                }

                if (!expTrig.equals(actualTrig)) {
                    throw fail(cwhere + ".when.trigger: 期望 " + expTrig + "，实际 " + actualTrig);
                }
                if (expAfter == null) {
                    if (wObj.has("after_field")) {
                        throw fail(cwhere + ".when.after_field: 此分支不应写出 after_field");
                    }
                } else {
                    if (!wObj.has("after_field")
                            || !expAfter.equals(requireString(wObj.get("after_field"), cwhere + ".when.after_field"))) {
                        throw fail(cwhere + ".when.after_field: 期望 " + expAfter + "，实际 " + wObj.get("after_field"));
                    }
                }
                if (wObj.has("condition") != "表达式".equals(form)) {
                    throw fail(cwhere + ".when.condition: 仅当 form=='表达式' 时写出");
                }
                if ("表达式".equals(form)) {
                    String actualCond = requireString(wObj.get("condition"), cwhere + ".when.condition");
                    if (!expCond.equals(actualCond)) {
                        throw fail(cwhere + ".when.condition: 期望 " + expCond + "，实际 " + actualCond);
                    }
                }

                ckObj.set("when", wObj);
                outChecks.add(ckObj);
            }
            tpObj.set("checks", outChecks);

            // recursion_points[*]
            ArrayNode outRps = NF.arrayNode();
            int lastRpPos = -1;
            Set<String> rpRequired = Set.of("at", "field", "kind", "compare_with");
            Set<String> rpAllowed = Set.copyOf(RECURSION_POINT_KEYS);
            for (int ridx = 0; ridx < rawRps.size(); ridx++) {
                String rwhere = where + ".recursion_points[" + ridx + "]";
                ObjectNode rpObj = checkPlanObj(
                        rawRps.get(ridx),
                        RECURSION_POINT_KEYS,
                        rpRequired,
                        rpAllowed,
                        rwhere,
                        strictKeyOrder
                );
                String rf = requireIdent(rpObj.get("field"), rwhere + ".field");
                Integer rfPos = foIndex.get(rf);
                if (rfPos == null || rfPos <= lastRpPos) {
                    throw fail(rwhere + ": 须属于本类型字段并按 S4 严格升序排列");
                }
                lastRpPos = rfPos;
                String rpAt = requireString(rpObj.get("at"), rwhere + ".at");
                if (!rpAt.equals(tpRef.format() + "#" + rf)) {
                    throw fail(rwhere + ".at: 必须等于 " + tpRef.format() + "#" + rf);
                }
                String rk = requireString(rpObj.get("kind"), rwhere + ".kind");
                if (!"静态类型重入".equals(rk) && !"动态复合类型".equals(rk)) {
                    throw fail(rwhere + ".kind: 取值不合法 " + rk);
                }
                if (rpObj.has("target_type") != "静态类型重入".equals(rk)) {
                    throw fail(rwhere + ".target_type: 仅当 kind=='静态类型重入' 时写出");
                }
                ObjectNode rfPlan = fieldMap.get(rf);
                String compareWith = requireString(rpObj.get("compare_with"), rwhere + ".compare_with");
                if ("静态类型重入".equals(rk)) {
                    String targetType = requireVersionedStaticType(
                            rpObj.get("target_type"), rwhere + ".target_type"
                    ).format();
                    if (!staticTypeSet.contains(targetType)) {
                        throw fail(rwhere + ".target_type: " + targetType + " 不在 plan.static_types 闭包中");
                    }
                    if (!"静态复合类型".equals(rfPlan.get("value_kind").textValue())
                            || !targetType.equals(rfPlan.get("target").textValue())) {
                        throw fail(rwhere + ": 静态类型重入须对应 value_kind=='静态复合类型' 且 target==" + targetType + " 的字段");
                    }
                    if (!"该静态类型上一次出现的实例".equals(compareWith)) {
                        throw fail(rwhere + ".compare_with: 静态类型重入取值不对");
                    }
                } else {
                    if (!"动态复合类型".equals(rfPlan.get("value_kind").textValue())) {
                        throw fail(rwhere + ": 动态复合类型递归点须对应 value_kind=='动态复合类型' 的字段");
                    }
                    if (!"路径上最近的动态复合类型实例".equals(compareWith)) {
                        throw fail(rwhere + ".compare_with: 动态复合类型取值不对");
                    }
                }
                outRps.add(rpObj);
            }
            tpObj.set("recursion_points", outRps);

            // dependencies[*]
            ArrayNode outDeps = NF.arrayNode();
            int lastDepFieldPos = -1;
            int lastDepRank = -1;
            Set<String> seenArgToParams = new HashSet<>();
            List<String> dynDepFields = new ArrayList<>();
            List<String> refDepFields = new ArrayList<>();
            Set<String> depRequired = Set.of("kind", "from_kind", "from_path", "to_field");
            Set<String> depAllowed = Set.copyOf(DEPENDENCY_KEYS);
            for (int didx = 0; didx < rawDeps.size(); didx++) {
                String dwhere = where + ".dependencies[" + didx + "]";
                ObjectNode dpObj = checkPlanObj(
                        rawDeps.get(didx),
                        DEPENDENCY_KEYS,
                        depRequired,
                        depAllowed,
                        dwhere,
                        strictKeyOrder
                );
                String dk = requireString(dpObj.get("kind"), dwhere + ".kind");
                Integer dkRankObj = DEP_KIND_RANK.get(dk);
                if (dkRankObj == null) {
                    throw fail(dwhere + ".kind: 取值不合法 " + dk);
                }
                int dkRank = dkRankObj;
                String fk = requireString(dpObj.get("from_kind"), dwhere + ".from_kind");
                if (!"字段".equals(fk) && !"参数".equals(fk)) {
                    throw fail(dwhere + ".from_kind: 取值不合法 " + fk);
                }
                if ("动态类型".equals(dk) && !"字段".equals(fk)) {
                    throw fail(dwhere + ".from_kind: 动态类型依赖的起点必须是字段");
                }
                if (dpObj.has("from_field") != "字段".equals(fk) || dpObj.has("from_param") != "参数".equals(fk)) {
                    throw fail(dwhere + ": from_field 与 from_param 必须按 from_kind 二选一");
                }

                ArrayNode fpArr = requireArray(dpObj.get("from_path"), dwhere + ".from_path");
                if (fpArr.isEmpty()) {
                    throw fail(dwhere + ".from_path: 必须是非空字符串数组");
                }
                List<String> fpList = new ArrayList<>(fpArr.size());
                for (int sidx = 0; sidx < fpArr.size(); sidx++) {
                    fpList.add(requireString(fpArr.get(sidx), dwhere + ".from_path[" + sidx + "]"));
                }
                if ("字段".equals(fk)) {
                    String ff = requireIdent(dpObj.get("from_field"), dwhere + ".from_field");
                    if (!foIndex.containsKey(ff)) {
                        throw fail(dwhere + ".from_field: " + ff + " 不在 field_order 中");
                    }
                    if (!fpList.get(0).equals(ff)) {
                        throw fail(dwhere + ".from_path[0]: 必须等于 from_field");
                    }
                    for (int sidx = 0; sidx < fpList.size(); sidx++) {
                        if (!LexChars.isIdentifier(fpList.get(sidx))) {
                            throw fail(dwhere + ".from_path[" + sidx + "]: 标识符不合法 " + fpList.get(sidx));
                        }
                    }
                } else {
                    String fpm = requireIdent(dpObj.get("from_param"), dwhere + ".from_param");
                    if (!paramMap.containsKey(fpm)) {
                        throw fail(dwhere + ".from_param: 参数 " + fpm + " 未在本类型 params 中声明");
                    }
                    if (!fpList.get(0).equals("$" + fpm)) {
                        throw fail(dwhere + ".from_path[0]: 必须等于 '$'+from_param");
                    }
                    for (int sidx = 1; sidx < fpList.size(); sidx++) {
                        if (!LexChars.isIdentifier(fpList.get(sidx))) {
                            throw fail(dwhere + ".from_path[" + sidx + "]: 标识符不合法 " + fpList.get(sidx));
                        }
                    }
                }
                if ("引用".equals(dk) && fpList.size() != 1) {
                    throw fail(dwhere + ".from_path: 引用依赖路径只能有 1 段");
                }

                String tf = requireIdent(dpObj.get("to_field"), dwhere + ".to_field");
                Integer tfPos = foIndex.get(tf);
                if (tfPos == null) {
                    throw fail(dwhere + ".to_field: " + tf + " 不在 field_order 中");
                }
                if ("字段".equals(fk) && foIndex.get(dpObj.get("from_field").textValue()) >= tfPos) {
                    throw fail(dwhere + ": 字段间依赖必须从前序字段指向后续字段");
                }

                if (dpObj.has("to_param") != "传参".equals(dk)) {
                    throw fail(dwhere + ".to_param: 仅当 kind=='传参' 时写出");
                }
                if ("传参".equals(dk)) {
                    String tpParam = requireIdent(dpObj.get("to_param"), dwhere + ".to_param");
                    if (!seenArgToParams.add(tf + "#" + tpParam)) {
                        throw fail(dwhere + ".to_param: 同一字段对同一参数的传参依赖边重复");
                    }
                }

                if (dpObj.has("defined_at") != "动态类型".equals(dk)) {
                    throw fail(dwhere + ".defined_at: 仅当 kind=='动态类型' 时写出");
                }
                if ("动态类型".equals(dk)) {
                    requireDefFieldPos(dpObj.get("defined_at"), dwhere + ".defined_at");
                }

                boolean orderViolation = tfPos < lastDepFieldPos
                        || (tfPos == lastDepFieldPos && dkRank < lastDepRank)
                        || (!"传参".equals(dk) && tfPos == lastDepFieldPos && dkRank == lastDepRank);
                if (orderViolation) {
                    throw fail(dwhere + ": dependencies 排序违反 (to_field S4序, 动态类型->引用->传参)");
                }
                lastDepFieldPos = tfPos;
                lastDepRank = dkRank;

                ObjectNode tfPlan = fieldMap.get(tf);
                String tfVk = tfPlan.get("value_kind").textValue();
                if ("动态类型".equals(dk)) {
                    if (!"动态值类型".equals(tfVk) && !"动态复合类型".equals(tfVk)) {
                        throw fail(dwhere + ": 动态类型依赖的目标字段 " + tf + " 必须是动态类型字段");
                    }
                    if (!dpObj.get("defined_at").textValue().equals(tfPlan.get("dynamic_source").textValue())) {
                        throw fail(dwhere + ".defined_at: 与目标字段 " + tf + " 的 dynamic_source 不一致");
                    }
                    if (!("{" + String.join(".", fpList) + "}").equals(tfPlan.get("target").textValue())) {
                        throw fail(dwhere + ".from_path: 与目标字段 " + tf + " 的 target 不一致");
                    }
                    dynDepFields.add(tf);
                } else if ("引用".equals(dk)) {
                    if (!"引用".equals(tfVk) || !fpList.equals(List.of(tfPlan.get("target").textValue()))) {
                        throw fail(dwhere + ": 引用依赖必须对应引用字段且 from_path 等于其 target");
                    }
                    refDepFields.add(tf);
                } else {
                    if (!"静态复合类型".equals(tfVk) && !"动态复合类型".equals(tfVk)) {
                        throw fail(dwhere + ": 传参依赖的目标字段 " + tf + " 必须是复合类型字段");
                    }
                }
                outDeps.add(dpObj);
            }

            List<String> expDynDepFields = new ArrayList<>();
            List<String> expRefDepFields = new ArrayList<>();
            for (JsonNode fNode : outFields) {
                String fVk = fNode.get("value_kind").textValue();
                String fId = fNode.get("identifier").textValue();
                if ("动态值类型".equals(fVk) || "动态复合类型".equals(fVk)) {
                    expDynDepFields.add(fId);
                } else if ("引用".equals(fVk)) {
                    expRefDepFields.add(fId);
                }
            }
            if (!dynDepFields.equals(expDynDepFields)) {
                throw fail(where + ".dependencies: 动态类型字段与 '动态类型' 依赖边不完整对应");
            }
            if (!refDepFields.equals(expRefDepFields)) {
                throw fail(where + ".dependencies: 引用字段与 '引用' 依赖边不完整对应");
            }

            tpObj.set("dependencies", outDeps);
            outTypePlans.add(tpObj);
        }

        // 4. 跨节结构自洽校验：type_plans <-> static_types、跨类型传参/递归点、dynamic_slots <-> type_plans
        if (tpHeads.size() != staticHeads.size()) {
            throw fail("plan.type_plans: 元素个数 (" + tpHeads.size()
                    + ") 必须与 plan.static_types (" + staticHeads.size() + ") 相等");
        }
        for (int idx = 0; idx < staticHeads.size(); idx++) {
            if (!tpHeads.get(idx).equals(staticHeads.get(idx))) {
                throw fail("plan.type_plans[" + idx + "]: 头部元数据 " + tpHeads.get(idx)
                        + " 与 plan.static_types[" + idx + "] " + staticHeads.get(idx) + " 不一致");
            }
        }

        Map<String, ObjectNode> tpByType = new LinkedHashMap<>();
        for (JsonNode node : outTypePlans) {
            ObjectNode tpObj = (ObjectNode) node;
            tpByType.put(tpObj.get("type").textValue(), tpObj);
        }

        Map<String, List<String>> compEdgesCheck = new HashMap<>();
        Map<String, Boolean> hasDynCompCheck = new HashMap<>();
        for (ObjectNode tpObj : tpByType.values()) {
            String tpType = tpObj.get("type").textValue();
            Map<String, ObjectNode> fMap = new HashMap<>();
            List<String> compTargets = new ArrayList<>();
            boolean hasDyn = false;
            for (JsonNode fNode : tpObj.get("fields")) {
                ObjectNode fd = (ObjectNode) fNode;
                fMap.put(fd.get("identifier").textValue(), fd);
                String vk = fd.get("value_kind").textValue();
                if ("静态复合类型".equals(vk)) {
                    compTargets.add(fd.get("target").textValue());
                } else if ("动态复合类型".equals(vk)) {
                    hasDyn = true;
                }
            }
            compEdgesCheck.put(tpType, compTargets);
            hasDynCompCheck.put(tpType, hasDyn);

            ArrayNode depsArr = (ArrayNode) tpObj.get("dependencies");
            for (int didx = 0; didx < depsArr.size(); didx++) {
                JsonNode dpObj = depsArr.get(didx);
                if ("传参".equals(dpObj.get("kind").textValue())) {
                    ObjectNode tfd = fMap.get(dpObj.get("to_field").textValue());
                    if ("静态复合类型".equals(tfd.get("value_kind").textValue())) {
                        String calleeType = tfd.get("target").textValue();
                        ObjectNode targetTp = tpByType.get(calleeType);
                        Set<String> targetPnames = new HashSet<>();
                        for (JsonNode pNode : targetTp.get("params")) {
                            targetPnames.add(pNode.get("identifier").textValue());
                        }
                        String toParam = dpObj.get("to_param").textValue();
                        if (!targetPnames.contains(toParam)) {
                            throw fail("plan.type_plans(" + tpType + ").dependencies[" + didx + "].to_param: "
                                    + toParam + " 不在目标类型 " + calleeType + " 的 params 中");
                        }
                    }
                }
            }
        }

        boolean entryReachesDynCheck = canReachDynComp(entryType, compEdgesCheck, hasDynCompCheck);
        for (ObjectNode tpObj : tpByType.values()) {
            String tpType = tpObj.get("type").textValue();
            List<RpTuple> expectedRps = new ArrayList<>();
            if (entryReachesDynCheck) {
                for (JsonNode fNode : tpObj.get("fields")) {
                    String fid = fNode.get("identifier").textValue();
                    String vk = fNode.get("value_kind").textValue();
                    if ("动态复合类型".equals(vk)) {
                        expectedRps.add(new RpTuple(fid, "动态复合类型", null));
                    } else if ("静态复合类型".equals(vk)) {
                        String tgt = fNode.get("target").textValue();
                        if (canReachDynComp(tgt, compEdgesCheck, hasDynCompCheck)) {
                            expectedRps.add(new RpTuple(fid, "静态类型重入", tgt));
                        }
                    }
                }
            }
            List<RpTuple> actualRps = new ArrayList<>();
            for (JsonNode rpNode : tpObj.get("recursion_points")) {
                actualRps.add(new RpTuple(
                        rpNode.get("field").textValue(),
                        rpNode.get("kind").textValue(),
                        rpNode.has("target_type") ? rpNode.get("target_type").textValue() : null
                ));
            }
            if (!actualRps.equals(expectedRps)) {
                throw fail("plan.type_plans(" + tpType + ").recursion_points: 与闭包复合可达性不一致，实际 "
                        + actualRps + "，期望 " + expectedRps);
            }
        }

        Map<String, ExpectedSlotDef> expectedDefs = new LinkedHashMap<>();
        for (ObjectNode tpObj : tpByType.values()) {
            String tpType = tpObj.get("type").textValue();
            String tpIdent = tpObj.get("identifier").textValue();
            ArrayNode fieldsArr = (ArrayNode) tpObj.get("fields");
            for (int fidx = 0; fidx < fieldsArr.size(); fidx++) {
                JsonNode fdObj = fieldsArr.get(fidx);
                if ("定义".equals(fdObj.get("category").textValue())) {
                    String fid = fdObj.get("identifier").textValue();
                    String defAt = tpType + "#" + fid;
                    expectedDefs.put(defAt, new ExpectedSlotDef(
                            new OrderKey(tpIdent, fidx),
                            tpType,
                            fid,
                            fdObj.get("value_kind").textValue()
                    ));
                }
            }
        }

        Map<String, List<ExpectedSlotUsage>> expectedUsagesBySlot = new LinkedHashMap<>();
        for (String defAt : expectedDefs.keySet()) {
            expectedUsagesBySlot.put(defAt, new ArrayList<>());
        }
        for (ObjectNode tpObj : tpByType.values()) {
            String tpType = tpObj.get("type").textValue();
            String tpIdent = tpObj.get("identifier").textValue();
            Map<String, List<NameArgPair>> depArgByField = new HashMap<>();
            for (JsonNode dpObj : tpObj.get("dependencies")) {
                if ("传参".equals(dpObj.get("kind").textValue())) {
                    List<String> fp = new ArrayList<>();
                    for (JsonNode s : dpObj.get("from_path")) {
                        fp.add(s.textValue());
                    }
                    depArgByField.computeIfAbsent(dpObj.get("to_field").textValue(), k -> new ArrayList<>())
                            .add(new NameArgPair(dpObj.get("to_param").textValue(), fp));
                }
            }

            ArrayNode fieldsArr = (ArrayNode) tpObj.get("fields");
            for (int fidx = 0; fidx < fieldsArr.size(); fidx++) {
                JsonNode fdObj = fieldsArr.get(fidx);
                if (fdObj.has("dynamic_source")) {
                    String fid = fdObj.get("identifier").textValue();
                    String dsrc = fdObj.get("dynamic_source").textValue();
                    ExpectedSlotDef expDef = expectedDefs.get(dsrc);
                    if (expDef == null) {
                        throw fail("plan.type_plans(" + tpType + ").fields(" + fid + ").dynamic_source: "
                                + dsrc + " 未对应 type_plans 中的定义字段");
                    }
                    String expVk = "值类型定义".equals(expDef.definitionKind()) ? "动态值类型" : "动态复合类型";
                    if (!expVk.equals(fdObj.get("value_kind").textValue())) {
                        throw fail("plan.type_plans(" + tpType + ").fields(" + fid + ").value_kind: 与槽位 "
                                + dsrc + " 的 definition_kind=" + expDef.definitionKind() + " 不匹配");
                    }
                    String tgt = fdObj.get("target").textValue();
                    List<String> srcPath = List.of(tgt.substring(1, tgt.length() - 1).split("\\.", -1));
                    expectedUsagesBySlot.get(dsrc).add(new ExpectedSlotUsage(
                            tpType + "#" + fid,
                            new OrderKey(tpIdent, fidx),
                            tpType,
                            fid,
                            fdObj.get("quantity").textValue(),
                            srcPath,
                            depArgByField.getOrDefault(fid, List.of())
                    ));
                }
            }
        }

        Set<String> seenSlotDefs = new HashSet<>();
        List<String> actualSlotDefs = new ArrayList<>(outSlots.size());
        OrderKey prevSlotOrderKey = null;
        for (int sidx = 0; sidx < outSlots.size(); sidx++) {
            String swhere = "plan.dynamic_slots[" + sidx + "]";
            JsonNode slObj = outSlots.get(sidx);
            String defAt = slObj.get("defined_at").textValue();
            if (!seenSlotDefs.add(defAt)) {
                throw fail(swhere + ".defined_at: 动态槽位重复 " + defAt);
            }
            ExpectedSlotDef expDef = expectedDefs.get(defAt);
            if (expDef == null) {
                throw fail(swhere + ".defined_at: " + defAt + " 未对应 type_plans 中的定义字段");
            }
            if (!expDef.ownerType().equals(slObj.get("owner_type").textValue())
                    || !expDef.field().equals(slObj.get("field").textValue())
                    || !expDef.definitionKind().equals(slObj.get("definition_kind").textValue())) {
                throw fail(swhere + ": 槽位 owner_type/field/definition_kind 与所属 type_plan 定义字段不一致");
            }
            if (prevSlotOrderKey != null && expDef.orderKey().compareTo(prevSlotOrderKey) <= 0) {
                throw fail(swhere + ": dynamic_slots 未按 (owner_identifier, S4 字段序) 严格升序排列");
            }
            prevSlotOrderKey = expDef.orderKey();
            actualSlotDefs.add(defAt);
        }
        if (!actualSlotDefs.equals(List.copyOf(expectedDefs.keySet()))) {
            throw fail("plan.dynamic_slots: 槽位集合或顺序与 type_plans 中全部定义字段不一致");
        }

        for (int sidx = 0; sidx < outSlots.size(); sidx++) {
            String swhere = "plan.dynamic_slots[" + sidx + "]";
            JsonNode slObj = outSlots.get(sidx);
            String defAt = slObj.get("defined_at").textValue();
            String defKind = slObj.get("definition_kind").textValue();
            List<ExpectedSlotUsage> expUlist = expectedUsagesBySlot.get(defAt);
            Map<String, ExpectedSlotUsage> expUmap = new LinkedHashMap<>();
            List<String> expUsedAtList = new ArrayList<>(expUlist.size());
            for (ExpectedSlotUsage eu : expUlist) {
                expUmap.put(eu.usedAt(), eu);
                expUsedAtList.add(eu.usedAt());
            }

            Set<String> seenUsedAt = new HashSet<>();
            List<String> actualUsedAtList = new ArrayList<>();
            OrderKey prevUsageOrderKey = null;
            ArrayNode usagesArr = (ArrayNode) slObj.get("usages");
            for (int uidx = 0; uidx < usagesArr.size(); uidx++) {
                String uwhere = swhere + ".usages[" + uidx + "]";
                JsonNode uObj = usagesArr.get(uidx);
                String uat = uObj.get("used_at").textValue();
                if (!seenUsedAt.add(uat)) {
                    throw fail(uwhere + ".used_at: 使用处重复 " + uat);
                }
                ExpectedSlotUsage eu = expUmap.get(uat);
                if (eu == null) {
                    throw fail(uwhere + ".used_at: " + uat + " 未对应引用槽位 " + defAt + " 的动态字段");
                }
                List<String> uSrcPath = new ArrayList<>();
                for (JsonNode s : uObj.get("source_path")) {
                    uSrcPath.add(s.textValue());
                }
                if (!eu.ownerType().equals(uObj.get("owner_type").textValue())
                        || !eu.field().equals(uObj.get("field").textValue())
                        || !eu.quantity().equals(uObj.get("quantity").textValue())
                        || !eu.sourcePath().equals(uSrcPath)) {
                    throw fail(uwhere + ": 使用处元数据与所属 type_plan 字段不一致");
                }
                if (prevUsageOrderKey != null && eu.orderKey().compareTo(prevUsageOrderKey) <= 0) {
                    throw fail(uwhere + ": usages 未按 (owner_identifier, S4 字段序) 严格升序排列");
                }
                prevUsageOrderKey = eu.orderKey();

                ArrayNode uArgs = (ArrayNode) uObj.get("arguments");
                if ("值类型定义".equals(defKind)) {
                    if (!uArgs.isEmpty()) {
                        throw fail(uwhere + ".arguments: 动态值类型使用处不能带传参");
                    }
                } else {
                    List<NameArgPair> usageNameArgs = new ArrayList<>();
                    for (JsonNode aObj : uArgs) {
                        ValueNode av = ValueParser.parseArgValue(aObj.get("value").textValue());
                        if (av instanceof ValueNode.NameValue nv) {
                            usageNameArgs.add(new NameArgPair(aObj.get("param").textValue(), nv.segments()));
                        }
                    }
                    if (!usageNameArgs.equals(eu.depNameArgs())) {
                        throw fail(uwhere + ".arguments: 名字传参与所属 type_plan 的传参 dependencies 不一致");
                    }
                }
                actualUsedAtList.add(uat);
            }
            if (!actualUsedAtList.equals(expUsedAtList)) {
                throw fail(swhere + ".usages: 使用处集合或顺序与 type_plans 中引用该槽位的字段不一致");
            }
        }

        ObjectNode canon = NF.objectNode();
        canon.put("format", FORMAT_VERSION);
        canon.put("entry_type", entryType);
        canon.set("static_types", outStatic);
        canon.set("dynamic_slots", outSlots);
        canon.set("type_plans", outTypePlans);
        return canon;
    }

    static boolean canReachDynComp(
            String startType,
            Map<String, List<String>> compEdges,
            Map<String, Boolean> hasDynComp
    ) {
        Set<String> seen = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(startType);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            if (!seen.add(cur)) {
                continue;
            }
            if (Boolean.TRUE.equals(hasDynComp.get(cur))) {
                return true;
            }
            for (String nxt : compEdges.getOrDefault(cur, List.of())) {
                if (!seen.contains(nxt)) {
                    stack.push(nxt);
                }
            }
        }
        return false;
    }

    private static ObjectNode checkPlanObj(
            JsonNode node,
            List<String> fullOrder,
            Set<String> required,
            Set<String> allowed,
            String where,
            boolean strictKeyOrder
    ) {
        if (node == null || !node.isObject()) {
            throw fail(where + ": 必须是对象");
        }
        List<String> actualKeys = new ArrayList<>();
        TreeSet<String> unknown = new TreeSet<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            String k = entry.getKey();
            JsonNode v = entry.getValue();
            if (v == null || v.isNull()) {
                throw fail(where + "." + k + ": 不能为 null");
            }
            actualKeys.add(k);
            if (!allowed.contains(k)) {
                unknown.add(k);
            }
        }
        if (!unknown.isEmpty()) {
            throw fail(where + ": 含未知键 " + unknown);
        }
        TreeSet<String> missing = new TreeSet<>();
        for (String req : required) {
            if (!node.has(req)) {
                missing.add(req);
            }
        }
        if (!missing.isEmpty()) {
            throw fail(where + ": 缺少必填键 " + missing);
        }
        List<String> expectedOrder = new ArrayList<>(fullOrder.size());
        for (String k : fullOrder) {
            if (node.has(k)) {
                expectedOrder.add(k);
            }
        }
        if (strictKeyOrder && !actualKeys.equals(expectedOrder)) {
            throw fail(where + ": 键顺序不合规范，实际 " + actualKeys + "，期望 " + expectedOrder);
        }
        ObjectNode out = NF.objectNode();
        for (String k : expectedOrder) {
            out.set(k, node.get(k).deepCopy());
        }
        return out;
    }

    private static ArrayNode requireArray(JsonNode node, String where) {
        if (node == null || !node.isArray()) {
            throw fail(where + ": 必须是数组");
        }
        return (ArrayNode) node;
    }

    private static String requireString(JsonNode node, String where) {
        if (node == null || !node.isTextual()) {
            throw fail(where + ": 必须是字符串");
        }
        return node.textValue();
    }

    private static boolean requireBoolean(JsonNode node, String where) {
        if (node == null || !node.isBoolean()) {
            throw fail(where + ": 必须是布尔值");
        }
        return node.booleanValue();
    }

    private static int requirePositiveInt(JsonNode node, String where) {
        if (node == null
                || !node.isNumber()
                || !node.isIntegralNumber()
                || node.isFloatingPointNumber()
                || !node.canConvertToInt()
                || node.intValue() < 1) {
            throw fail(where + ": 版本号必须是正整数");
        }
        return node.intValue();
    }

    private static String requireIdent(JsonNode node, String where) {
        String s = requireString(node, where);
        if (!LexChars.isIdentifier(s)) {
            throw fail(where + ": 标识符不合法 " + s);
        }
        return s;
    }

    private static String requirePureText(JsonNode node, String where) {
        String s = requireString(node, where);
        if (!LexChars.hasNonWhiteSpace(s) || LexChars.hasControlChar(s) || s.indexOf('"') >= 0) {
            throw fail(where + ": 文本不合法 " + s);
        }
        return s;
    }

    private static String requireQuantity(JsonNode node, String where) {
        String s = requireString(node, where);
        if (Quantity.fromLabel(s).isEmpty()) {
            throw fail(where + ": 数量取值不合法 " + s);
        }
        return s;
    }

    private static StaticTypeRef requireVersionedStaticType(JsonNode node, String where) {
        String s = requireString(node, where);
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(s);
        } catch (LexException ex) {
            throw fail(where + ": 必须是带版本的静态类型名 " + s);
        }
        if (parsed instanceof StaticTypeRef st && st.version() != null) {
            return st;
        }
        throw fail(where + ": 必须是带版本的静态类型名 " + s);
    }

    private static String requireUnversionedStaticType(JsonNode node, String where) {
        String s = requireString(node, where);
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(s);
        } catch (LexException ex) {
            throw fail(where + ": 必须是不带版本的静态类型全名 " + s);
        }
        if (parsed instanceof StaticTypeRef st && st.version() == null) {
            return st.name();
        }
        throw fail(where + ": 必须是不带版本的静态类型全名 " + s);
    }

    private static String requireDefFieldPos(JsonNode node, String where) {
        String s = requireString(node, where);
        DefPosition pos;
        try {
            pos = DefPosition.parse(s);
        } catch (LexException ex) {
            throw fail(where + ": 定义位置不合法 " + s);
        }
        if (pos.type() instanceof StaticTypeRef st
                && st.version() != null
                && pos.member() instanceof DefMember.Field) {
            return s;
        }
        throw fail(where + ": 必须是带版本静态类型的字段定义位置 " + s);
    }

    private static PlanValidationException fail(String message) {
        return new PlanValidationException(message);
    }

    private record StaticHead(String type, String identifier, int version, String name) {
    }

    private record RpTuple(String field, String kind, String targetType) {
    }

    private record OrderKey(String ownerIdent, int fieldIdx) implements Comparable<OrderKey> {
        @Override
        public int compareTo(OrderKey other) {
            int cmp = this.ownerIdent.compareTo(other.ownerIdent);
            return cmp != 0 ? cmp : Integer.compare(this.fieldIdx, other.fieldIdx);
        }
    }

    private record NameArgPair(String param, List<String> fromPath) {
    }

    private record ExpectedSlotDef(OrderKey orderKey, String ownerType, String field, String definitionKind) {
    }

    private record ExpectedSlotUsage(
            String usedAt,
            OrderKey orderKey,
            String ownerType,
            String field,
            String quantity,
            List<String> sourcePath,
            List<NameArgPair> depNameArgs
    ) {
    }
}
