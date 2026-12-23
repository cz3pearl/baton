package me.mzj.baton.lang.eval;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.DynamicIdentityTypeRef;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.SyntaxSymbols;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 表达式求值环境不可变模型与 JSON 绑定构建校验器（计划 4.3）：
 * <ul>
 *   <li>承载第 {@code 2b} 步对 {@code types}、{@code dynamic_types}、{@code bindings}、{@code self_field} 的全量校验；</li>
 *   <li>承载第 {@code 2c} 步对名字路径的 {@code S11} 解析与静态 {@code S12} 操作数推导；</li>
 *   <li>承载第 {@code 3} 步运行时路径取值与引用链追底。</li>
 * </ul>
 */
public final class EvalEnvironment {

    private static final Set<String> LANGUAGE_RAW_TEXT_FIELD_KEYS = Set.of(
            "def/core/composite_type_def#sentence",
            "def/core/check#content",
            "def/core/argument#value"
    );

    private enum BindingContext {
        TOP,
        SUBFIELD,
        LIST_ITEM,
        REF_TARGET
    }

    private enum TypeCategory {
        BUILTIN_VAL,
        TYPE_REF,
        DEF_TYPE,
        STATIC_COMP,
        BUILTIN_COMP,
        DYN_VAL,
        DYN_COMP
    }

    private enum ElemCategory {
        BUILTIN_VALUE,
        PENDING_VALUE,
        STATIC_COMP,
        DYN_COMP,
        TYPE_META
    }

    private record ClassifiedType(
            TypeCategory category,
            String typeName,
            CompositeTypeDef compositeDef,
            DynamicTypeSpec dynamicSpec
    ) {
    }

    private record StaticElemDesc(
            ElemCategory category,
            String builtinOrStaticName,
            List<String> dynamicKey,
            String elemType
    ) {
        StaticChecker.S12Operand toS12Operand(boolean isList, boolean canBeEmpty) {
            return switch (category) {
                case BUILTIN_VALUE -> new StaticChecker.S12Operand.BuiltinValue(builtinOrStaticName, isList, canBeEmpty);
                case PENDING_VALUE -> new StaticChecker.S12Operand.PendingValue(isList, canBeEmpty);
                case STATIC_COMP -> new StaticChecker.S12Operand.StaticComposite(builtinOrStaticName, isList, canBeEmpty);
                case DYN_COMP -> new StaticChecker.S12Operand.DynamicComposite(dynamicKey, isList, canBeEmpty);
                case TYPE_META -> new StaticChecker.S12Operand.TypeMeta(isList, canBeEmpty);
            };
        }
    }

    private record TopStaticDesc(StaticElemDesc elemDesc, boolean isList, boolean canEmpty) {
    }

    private record ParsedBinding(TopStaticDesc staticDesc, RuntimeValue runtimeValue) {
    }

    private record DeclaredField(String identifier, Quantity quantity, String type, RefTarget refTarget) {
    }

    private record RawDynFieldInput(String identifier, String quantity, String type, String refTarget) {
    }

    record CompositeEntry(String identifier, Integer version, CompositeTypeDef definition) {
    }

    record SchemaStep(CompositeEntry ownerEntry, int fieldIndex, FieldDef fieldDef) {
    }

    record ResolvedPathS12(StaticChecker.S12Operand operand, List<SchemaStep> schemaChain) {
    }

    record ChasedRef(String lastTargetId, RuntimeValue target) {
    }

    private final String selfField;
    private final InMemoryTypeCatalog catalog;
    private final Set<String> builtinAllNames;
    private final Map<String, CompositeTypeDef> builtinComposites;
    private final Map<String, CatalogEntry.FinalizedEntry> finalizedStrMap;
    private final Map<String, DynamicTypeSpec> dynTypes;
    private final Map<String, TopStaticDesc> topStaticDescs;
    private final Map<String, RuntimeValue> topRuntimeVals;

    private EvalEnvironment(
            String selfField,
            InMemoryTypeCatalog catalog,
            Set<String> builtinAllNames,
            Map<String, CompositeTypeDef> builtinComposites,
            Map<String, CatalogEntry.FinalizedEntry> finalizedStrMap,
            Map<String, DynamicTypeSpec> dynTypes,
            Map<String, TopStaticDesc> topStaticDescs,
            Map<String, RuntimeValue> topRuntimeVals
    ) {
        this.selfField = selfField;
        this.catalog = catalog;
        this.builtinAllNames = builtinAllNames;
        this.builtinComposites = builtinComposites;
        this.finalizedStrMap = finalizedStrMap;
        this.dynTypes = dynTypes;
        this.topStaticDescs = topStaticDescs;
        this.topRuntimeVals = topRuntimeVals;
    }

    public static EvalEnvironment empty() {
        return fromJson(null, null, null, null);
    }

    public static EvalEnvironment fromJson(
            JsonNode typesNode,
            JsonNode dynamicTypesNode,
            JsonNode bindingsNode,
            String selfField
    ) {
        if (selfField != null && !LexChars.isIdentifier(selfField)) {
            throw new EvalException(EvalErrorCode.FORMAT_VALUE_INVALID, "self_field 不是合法标识符: " + selfField);
        }
        if (typesNode != null && !typesNode.isArray()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "types 必须是 JSON 数组");
        }
        if (dynamicTypesNode != null && !dynamicTypesNode.isObject()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "dynamic_types 必须是 JSON 对象");
        }
        if (bindingsNode != null && !bindingsNode.isObject()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "bindings 必须是 JSON 对象");
        }

        Builder builder = new Builder(selfField);
        builder.loadTypes(typesNode);
        builder.loadDynamicTypesAndBindings(dynamicTypesNode, bindingsNode);
        return builder.build();
    }

    public String selfField() {
        return selfField;
    }

    boolean isValidAstTypeLiteral(TypeRef ref) {
        if (ref instanceof BuiltinTypeRef b) {
            return builtinAllNames.contains(b.name());
        }
        if (ref instanceof StaticTypeRef s) {
            return s.version() != null && finalizedStrMap.containsKey(s.format());
        }
        return false;
    }

    boolean isStaticOrBuiltinComposite(String typeIdentity) {
        return finalizedStrMap.containsKey(typeIdentity) || builtinComposites.containsKey(typeIdentity);
    }

    DynamicTypeSpec getDynamicTypeSpec(String dynIdentity) {
        return dynTypes.get(dynIdentity);
    }

    ResolvedPathS12 resolvePathS11(List<String> segments) {
        if (segments == null || segments.isEmpty()) {
            throw new EvalException(EvalErrorCode.EVAL_NAME_UNRESOLVED, "空名字路径");
        }
        String head = segments.get(0);
        TopStaticDesc headDesc = topStaticDescs.get(head);
        if (headDesc == null) {
            throw new EvalException(EvalErrorCode.EVAL_NAME_UNRESOLVED, "未绑定的名字: " + head);
        }

        StaticElemDesc curElem = headDesc.elemDesc();
        RuntimeValue curR = topRuntimeVals.get(head);
        boolean isList = headDesc.isList();
        boolean canEmpty = headDesc.canEmpty();
        String curElemType = curElem.elemType();
        List<SchemaStep> schemaChain = new ArrayList<>();
        List<String> prefix = new ArrayList<>();
        prefix.add(head);

        for (int idx = 1; idx < segments.size(); idx++) {
            String seg = segments.get(idx);
            if (isList) {
                throw new EvalException(EvalErrorCode.EVAL_NAME_UNRESOLVED, "名字路径不能穿过列表: " + segments);
            }
            CompositeEntry subEntry = subCompositeEntryForS11(curElemType);
            if (subEntry == null) {
                throw new EvalException(
                        EvalErrorCode.EVAL_NAME_UNRESOLVED,
                        "不能深入非静态/内置复合类型取子字段: " + curElemType
                );
            }
            int fIdx = findFieldIndex(subEntry.definition(), seg);
            if (fIdx < 0) {
                throw new EvalException(
                        EvalErrorCode.EVAL_NAME_UNRESOLVED,
                        "复合类型 " + subEntry.identifier() + " 中不存在子字段: " + seg
                );
            }
            FieldDef fDef = subEntry.definition().fields().get(fIdx);
            schemaChain.add(new SchemaStep(subEntry, fIdx, fDef));

            Map<String, RuntimeValue> compFields = null;
            if (curR != null) {
                if (curR == RuntimeValue.EmptySingle.INSTANCE) {
                    curR = null;
                } else {
                    RuntimeValue unw = (curR instanceof RuntimeValue.RefValue ref)
                            ? chaseRef(ref).target()
                            : curR;
                    if (unw instanceof RuntimeValue.CompositeValue cv) {
                        compFields = cv.fields();
                        curR = compFields.get(seg);
                    } else if (unw instanceof RuntimeValue.TypeValue tv && tv.definitionField()) {
                        compFields = tv.fields();
                        curR = compFields.get(seg);
                    } else {
                        curR = null;
                    }
                }
            }

            boolean isActualCompInstance = compFields != null && subEntry.version() != null;
            curElem = staticFieldElemDescOnEntry(
                    subEntry,
                    fIdx,
                    fDef,
                    isActualCompInstance ? compFields : null,
                    prefix
            );
            curElemType = curElem.elemType();
            prefix.add(seg);
            canEmpty = canEmpty || (fDef.quantity() == Quantity.OPTIONAL);
            isList = (fDef.quantity() == Quantity.LIST);
        }

        StaticChecker.S12Operand operand = curElem.toS12Operand(isList, canEmpty || isList);
        return new ResolvedPathS12(operand, List.copyOf(schemaChain));
    }

    RuntimeValue evalPathRuntime(List<String> segments, ResolvedPathS12 resolvedPath) {
        RuntimeValue cur = topRuntimeVals.get(segments.get(0));
        List<SchemaStep> schemaChain = resolvedPath.schemaChain();

        for (int idx = 1; idx < segments.size(); idx++) {
            String seg = segments.get(idx);
            if (cur == RuntimeValue.EmptySingle.INSTANCE) {
                SchemaStep endStep = schemaChain.get(schemaChain.size() - 1);
                if (endStep.fieldDef().quantity() == Quantity.LIST) {
                    RuntimeValue.RuntimeTypeInfo elemInfo = emptyListElemRinfoFromSchema(
                            endStep.ownerEntry(),
                            endStep.fieldIndex(),
                            endStep.fieldDef()
                    );
                    return new RuntimeValue.ListValue(elemInfo, null, List.of());
                }
                return RuntimeValue.EmptySingle.INSTANCE;
            }

            if (cur instanceof RuntimeValue.RefValue refVal) {
                cur = chaseRef(refVal).target();
            }

            if (cur instanceof RuntimeValue.CompositeValue cv) {
                cur = cv.fields().get(seg);
            } else if (cur instanceof RuntimeValue.TypeValue tv && tv.definitionField()) {
                cur = tv.fields().get(seg);
            } else {
                throw new IllegalStateException("S11 已通过的路径在运行时遇到非复合节点: " + cur);
            }
        }
        return cur;
    }

    static ChasedRef chaseRef(RuntimeValue.RefValue refVal) {
        RuntimeValue cur = refVal;
        String lastId = null;
        Set<String> seen = new HashSet<>();
        while (cur instanceof RuntimeValue.RefValue rv) {
            String tid = rv.targetId();
            if (!seen.add(tid)) {
                throw bindingInvalid("引用链存在环: " + tid);
            }
            lastId = tid;
            cur = rv.target();
        }
        return new ChasedRef(lastId, cur);
    }

    public static EvalResult compareOrderValues(
            SyntaxSymbols.BinaryOp op,
            String baseType,
            String leftText,
            String rightText,
            List<String> orderedOptions
    ) {
        if (orderedOptions != null) {
            int li = orderedOptions.indexOf(leftText);
            int ri = orderedOptions.indexOf(rightText);
            if (li < 0 || ri < 0) {
                throw new EvalException(
                        EvalErrorCode.EVAL_PENDING_TYPE_INCOMPATIBLE,
                        "有序可选值中找不到比较项"
                );
            }
            boolean ok = (op == SyntaxSymbols.BinaryOp.GTE) ? (li >= ri) : (li <= ri);
            return ok ? EvalResult.TRUE : EvalResult.FALSE;
        }
        if ("def/core/number".equals(baseType)) {
            BigDecimal ld = new BigDecimal(leftText);
            BigDecimal rd = new BigDecimal(rightText);
            int cmp = ld.compareTo(rd);
            boolean ok = (op == SyntaxSymbols.BinaryOp.GTE) ? (cmp >= 0) : (cmp <= 0);
            return ok ? EvalResult.TRUE : EvalResult.FALSE;
        }
        if ("def/core/time_point".equals(baseType)) {
            LiteralValue.TimePointLiteral lt = Literals.parseTimePoint(leftText);
            LiteralValue.TimePointLiteral rt = Literals.parseTimePoint(rightText);
            int cmp = compareInstants(
                    lt.date(),
                    lt.time() != null ? lt.time() : "00:00",
                    rt.date(),
                    rt.time() != null ? rt.time() : "00:00"
            );
            boolean ok = (op == SyntaxSymbols.BinaryOp.GTE) ? (cmp >= 0) : (cmp <= 0);
            return ok ? EvalResult.TRUE : EvalResult.FALSE;
        }
        if ("def/core/relative_time".equals(baseType)) {
            return RelativeTimeOrderComparator.compare(op, leftText, rightText);
        }
        throw new EvalException(
                EvalErrorCode.EVAL_PENDING_TYPE_INCOMPATIBLE,
                "类型不支持大小或先后比较: " + baseType
        );
    }

    static int compareInstants(String date1, String time1, String date2, String time2) {
        int cmpDate = date1.compareTo(date2);
        return cmpDate != 0 ? cmpDate : time1.compareTo(time2);
    }

    private CompositeEntry subCompositeEntryForS11(String elemTypeStr) {
        if (elemTypeStr == null) {
            return null;
        }
        CompositeTypeDef builtin = builtinComposites.get(elemTypeStr);
        if (builtin != null) {
            return new CompositeEntry(elemTypeStr, null, builtin);
        }
        CatalogEntry.FinalizedEntry fin = finalizedStrMap.get(elemTypeStr);
        if (fin != null) {
            return new CompositeEntry(fin.fullName(), fin.version(), fin.definition());
        }
        return null;
    }

    private StaticElemDesc staticFieldElemDescOnEntry(
            CompositeEntry ownerEntry,
            int fieldIdx,
            FieldDef fDef,
            Map<String, RuntimeValue> curCompFields,
            List<String> prefix
    ) {
        if (fDef.refTarget() != null) {
            RefTarget rt = fDef.refTarget();
            if (rt.param()) {
                ParamDef targetParam = findParam(ownerEntry.definition(), rt.identifier().value());
                if (targetParam == null) {
                    throw new EvalException(
                            EvalErrorCode.EVAL_NAME_UNRESOLVED,
                            "引用目标参数不存在: " + rt.format()
                    );
                }
                return staticElemDescOfType(
                        targetParam.type().format(),
                        false,
                        builtinAllNames,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
            }
            int prevIdx = findPrecedingFieldIndex(ownerEntry.definition(), fieldIdx, rt.identifier().value());
            if (prevIdx < 0) {
                throw new EvalException(
                        EvalErrorCode.EVAL_NAME_UNRESOLVED,
                        "引用目标前序字段不存在: " + rt.format()
                );
            }
            return staticFieldElemDescOnEntry(
                    ownerEntry,
                    prevIdx,
                    ownerEntry.definition().fields().get(prevIdx),
                    curCompFields,
                    prefix
            );
        }

        TypeRef ftRef = fDef.type();
        if ("def/core/value_type_def".equals(ownerEntry.identifier())
                && ftRef instanceof DynamicFieldTypeRef dynRef
                && dynRef.path().equals(List.of("base"))) {
            return new StaticElemDesc(ElemCategory.PENDING_VALUE, null, null, "{base}");
        }
        if (ftRef instanceof DynamicFieldTypeRef dynRef) {
            StaticChecker.DynamicSourceKind kind = StaticChecker.resolveFinalizedDynamicSourceKind(
                    ownerEntry.definition(),
                    ownerEntry.version(),
                    fieldIdx,
                    dynRef.path(),
                    catalog
            );
            if (kind == StaticChecker.DynamicSourceKind.COMPOSITE_DEF) {
                if (curCompFields != null) {
                    String dynId = resolveDynamicSlotTypeInCompFields(dynRef.path(), curCompFields);
                    return new StaticElemDesc(ElemCategory.DYN_COMP, null, List.of("dyn", dynId), dynId);
                }
                List<String> relKey = new ArrayList<>(1 + prefix.size() + dynRef.path().size());
                relKey.add("dyn_rel");
                relKey.addAll(prefix);
                relKey.addAll(dynRef.path());
                return new StaticElemDesc(
                        ElemCategory.DYN_COMP,
                        null,
                        List.copyOf(relKey),
                        ftRef.format()
                );
            }
            return new StaticElemDesc(ElemCategory.PENDING_VALUE, null, null, ftRef.format());
        }
        return staticElemDescOfType(
                ftRef.format(),
                false,
                builtinAllNames,
                builtinComposites,
                finalizedStrMap,
                dynTypes
        );
    }

    private RuntimeValue.RuntimeTypeInfo emptyListElemRinfoFromSchema(
            CompositeEntry ownerEntry,
            int fieldIdx,
            FieldDef fDef
    ) {
        String elemTy;
        if (fDef.refTarget() != null) {
            RefTarget rt = fDef.refTarget();
            if (rt.param()) {
                ParamDef p = findParam(ownerEntry.definition(), rt.identifier().value());
                elemTy = p.type().format();
            } else {
                int prevIdx = findPrecedingFieldIndex(ownerEntry.definition(), fieldIdx, rt.identifier().value());
                return emptyListElemRinfoFromSchema(
                        ownerEntry,
                        prevIdx,
                        ownerEntry.definition().fields().get(prevIdx)
                );
            }
        } else {
            elemTy = fDef.type().format();
        }
        if (elemTy.startsWith("{")) {
            return RuntimeValue.RuntimeTypeInfo.UninstantiatedPendingInfo.INSTANCE;
        }
        return runtimeTypeInfoOf(elemTy, builtinComposites, finalizedStrMap, dynTypes);
    }

    private static int findFieldIndex(CompositeTypeDef def, String fieldIdent) {
        List<FieldDef> fields = def.fields();
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).identifier().value().equals(fieldIdent)) {
                return i;
            }
        }
        return -1;
    }

    private static int findPrecedingFieldIndex(CompositeTypeDef def, int limitIdx, String fieldIdent) {
        List<FieldDef> fields = def.fields();
        for (int i = 0; i < limitIdx; i++) {
            if (fields.get(i).identifier().value().equals(fieldIdent)) {
                return i;
            }
        }
        return -1;
    }

    private static ParamDef findParam(CompositeTypeDef def, String paramIdent) {
        for (ParamDef p : def.params()) {
            if (p.identifier().value().equals(paramIdent)) {
                return p;
            }
        }
        return null;
    }

    private static ClassifiedType classifyTypeName(
            String typeStr,
            Map<String, CompositeTypeDef> builtinComposites,
            Map<String, CatalogEntry.FinalizedEntry> finalizedStrMap,
            Map<String, DynamicTypeSpec> dynTypes
    ) {
        if (typeStr == null) {
            throw bindingInvalid("类型名为空");
        }
        if (StaticChecker.isBuiltinValueType(typeStr)) {
            return new ClassifiedType(TypeCategory.BUILTIN_VAL, typeStr, null, null);
        }
        if ("def/core/type_ref".equals(typeStr)) {
            return new ClassifiedType(TypeCategory.TYPE_REF, typeStr, null, null);
        }
        if (StaticChecker.isDefinitionType(typeStr)) {
            return new ClassifiedType(TypeCategory.DEF_TYPE, typeStr, builtinComposites.get(typeStr), null);
        }
        if (StaticChecker.isComponentBuiltinType(typeStr)) {
            return new ClassifiedType(TypeCategory.BUILTIN_COMP, typeStr, builtinComposites.get(typeStr), null);
        }
        CatalogEntry.FinalizedEntry fin = finalizedStrMap.get(typeStr);
        if (fin != null) {
            return new ClassifiedType(TypeCategory.STATIC_COMP, typeStr, fin.definition(), null);
        }
        DynamicTypeSpec dspec = dynTypes.get(typeStr);
        if (dspec != null) {
            TypeCategory cat = (dspec instanceof DynamicTypeSpec.ValueTypeSpec)
                    ? TypeCategory.DYN_VAL
                    : TypeCategory.DYN_COMP;
            return new ClassifiedType(cat, typeStr, null, dspec);
        }
        throw bindingInvalid("未知或不合法的绑定类型名: " + typeStr);
    }

    private static RuntimeValue.RuntimeTypeInfo runtimeTypeInfoOf(
            String typeStr,
            Map<String, CompositeTypeDef> builtinComposites,
            Map<String, CatalogEntry.FinalizedEntry> finalizedStrMap,
            Map<String, DynamicTypeSpec> dynTypes
    ) {
        ClassifiedType ct = classifyTypeName(typeStr, builtinComposites, finalizedStrMap, dynTypes);
        return switch (ct.category()) {
            case BUILTIN_VAL -> new RuntimeValue.RuntimeTypeInfo.ValueInfo(typeStr, null, null);
            case DYN_VAL -> {
                DynamicTypeSpec.ValueTypeSpec vs = (DynamicTypeSpec.ValueTypeSpec) ct.dynamicSpec();
                yield new RuntimeValue.RuntimeTypeInfo.ValueInfo(
                        vs.base(),
                        typeStr,
                        vs.optionsOrdered() ? vs.options() : null
                );
            }
            case TYPE_REF, DEF_TYPE -> RuntimeValue.RuntimeTypeInfo.TypeMetaInfo.INSTANCE;
            case STATIC_COMP, BUILTIN_COMP, DYN_COMP ->
                    new RuntimeValue.RuntimeTypeInfo.CompositeInfo(typeStr);
        };
    }

    private static StaticElemDesc staticElemDescOfType(
            String typeStr,
            boolean isPending,
            Set<String> builtinAllNames,
            Map<String, CompositeTypeDef> builtinComposites,
            Map<String, CatalogEntry.FinalizedEntry> finalizedStrMap,
            Map<String, DynamicTypeSpec> dynTypes
    ) {
        Objects.requireNonNull(builtinAllNames, "builtinAllNames");
        ClassifiedType ct = classifyTypeName(typeStr, builtinComposites, finalizedStrMap, dynTypes);
        return switch (ct.category()) {
            case BUILTIN_VAL -> isPending
                    ? new StaticElemDesc(ElemCategory.PENDING_VALUE, null, null, typeStr)
                    : new StaticElemDesc(ElemCategory.BUILTIN_VALUE, typeStr, null, typeStr);
            case DYN_VAL -> new StaticElemDesc(ElemCategory.PENDING_VALUE, null, null, typeStr);
            case TYPE_REF, DEF_TYPE -> {
                if (isPending) {
                    throw bindingInvalid("类型值或定义字段不允许标记 pending: " + typeStr);
                }
                yield new StaticElemDesc(ElemCategory.TYPE_META, null, null, typeStr);
            }
            case STATIC_COMP, BUILTIN_COMP -> {
                if (isPending) {
                    throw bindingInvalid("复合类型不允许标记 pending: " + typeStr);
                }
                yield new StaticElemDesc(ElemCategory.STATIC_COMP, typeStr, null, typeStr);
            }
            case DYN_COMP -> {
                if (isPending) {
                    throw bindingInvalid("动态复合类型不允许标记 pending: " + typeStr);
                }
                yield new StaticElemDesc(ElemCategory.DYN_COMP, null, List.of("dyn", typeStr), typeStr);
            }
        };
    }

    private static String resolveDynamicSlotTypeInCompFields(
            List<String> pathSegs,
            Map<String, RuntimeValue> parsedSubfields
    ) {
        if (pathSegs.isEmpty()) {
            throw bindingInvalid("空的动态类型路径");
        }
        RuntimeValue cur = parsedSubfields.get(pathSegs.get(0));
        if (cur == null) {
            throw bindingInvalid("动态类型路径起点在当前复合实例中未解析: " + pathSegs);
        }
        for (int i = 1; i < pathSegs.size(); i++) {
            if (cur instanceof RuntimeValue.RefValue ref) {
                cur = chaseRef(ref).target();
            }
            if (!(cur instanceof RuntimeValue.CompositeValue cv)) {
                throw bindingInvalid("动态类型路径中间节点不是复合实例: " + pathSegs);
            }
            cur = cv.fields().get(pathSegs.get(i));
            if (cur == null) {
                throw bindingInvalid("动态类型路径子字段不存在: " + pathSegs);
            }
        }
        if (cur instanceof RuntimeValue.RefValue ref) {
            cur = chaseRef(ref).target();
        }
        if (!(cur instanceof RuntimeValue.TypeValue tv) || !tv.definitionField()) {
            throw bindingInvalid("动态类型路径终点不是定义字段绑定: " + pathSegs);
        }
        return tv.typeIdentity();
    }

    private static boolean isValidDynTypeIdentity(String val) {
        if (val == null || !val.startsWith("dyn/")) {
            return false;
        }
        try {
            DefPosition pos = DefPosition.parse(val);
            return pos.member() == null && pos.type() instanceof DynamicIdentityTypeRef;
        } catch (LexException ex) {
            return false;
        }
    }

    private static boolean isLanguageRawTextField(String ownerTypeName, String fieldIdent) {
        if (ownerTypeName == null || fieldIdent == null) {
            return false;
        }
        return LANGUAGE_RAW_TEXT_FIELD_KEYS.contains(ownerTypeName + "#" + fieldIdent);
    }

    private static boolean isValidValueLiteral(String typeName, String val, boolean allowQuotes) {
        if (val == null) {
            return false;
        }
        if ("def/core/text".equals(typeName)) {
            if (!LexChars.hasNonWhiteSpace(val) || LexChars.hasControlChar(val)) {
                return false;
            }
            return allowQuotes || val.indexOf('"') < 0;
        }
        try {
            return switch (typeName) {
                case "def/core/number" -> {
                    Literals.parseNumber(val);
                    yield true;
                }
                case "def/core/boolean" -> {
                    Literals.parseBoolean(val);
                    yield true;
                }
                case "def/core/time_point" -> {
                    Literals.parseTimePoint(val);
                    yield true;
                }
                case "def/core/time_span" -> {
                    Literals.parseTimeSpan(val);
                    yield true;
                }
                case "def/core/relative_time" -> {
                    Literals.parseRelativeTime(val);
                    yield true;
                }
                default -> false;
            };
        } catch (LexException ex) {
            return false;
        }
    }

    private static EvalException bindingInvalid(String message) {
        return new EvalException(EvalErrorCode.EVAL_BINDING_INVALID, message);
    }

    private static final class Builder {

        private final String selfField;
        private final InMemoryTypeCatalog catalog = InMemoryTypeCatalog.withBuiltins();
        private final Set<String> builtinAllNames = new LinkedHashSet<>();
        private final Map<String, CompositeTypeDef> builtinComposites = new LinkedHashMap<>();
        private final Map<String, CatalogEntry.FinalizedEntry> finalizedStrMap = new LinkedHashMap<>();
        private final Map<String, DynamicTypeSpec> dynTypes = new LinkedHashMap<>();
        private final Map<String, TopStaticDesc> topStaticDescs = new LinkedHashMap<>();
        private final Map<String, RuntimeValue> topRuntimeVals = new LinkedHashMap<>();

        private Builder(String selfField) {
            this.selfField = selfField;
            TypePackage builtinPkg = BuiltinTypes.packageDef();
            for (ValueTypeEntry vt : builtinPkg.valueTypes()) {
                builtinAllNames.add(vt.identifier().name());
            }
            for (CompositeTypeDef ct : builtinPkg.types()) {
                String id = ct.identifier().format();
                builtinAllNames.add(id);
                builtinComposites.put(id, ct);
            }
        }

        private EvalEnvironment build() {
            return new EvalEnvironment(
                    selfField,
                    catalog,
                    Collections.unmodifiableSet(builtinAllNames),
                    Collections.unmodifiableMap(builtinComposites),
                    Collections.unmodifiableMap(finalizedStrMap),
                    Collections.unmodifiableMap(dynTypes),
                    Collections.unmodifiableMap(topStaticDescs),
                    Collections.unmodifiableMap(topRuntimeVals)
            );
        }

        // ---------- 第 2b 步：(1) types 校验 ----------

        private void loadTypes(JsonNode typesNode) {
            if (typesNode == null) {
                return;
            }
            List<CatalogEntry.FinalizedEntry> parsedEntries = new ArrayList<>(typesNode.size());
            for (JsonNode rawT : typesNode) {
                if (rawT == null || !rawT.isObject() || rawT.isEmpty()) {
                    throw bindingInvalid("types 元素必须是非空 JSON 对象");
                }
                CatalogEntry.FinalizedEntry finEntry;
                try {
                    String jsonText = CanonicalJsonPrinter.printJsonNode(rawT);
                    FinalizedEntryReader.FinalizedEntrySpec spec = FinalizedEntryReader.readEntry(jsonText, false);
                    FinalizedEntryReader.validateStorageConstraints(spec.entry().definition());
                    finEntry = spec.entry();
                } catch (ModelFormatException | IllegalArgumentException ex) {
                    throw new EvalException(EvalErrorCode.EVAL_BINDING_INVALID, ex.getMessage(), ex);
                }

                String verKey = finEntry.fullName() + "@" + finEntry.version();
                if (finalizedStrMap.containsKey(verKey) || builtinAllNames.contains(finEntry.fullName())) {
                    throw bindingInvalid("types 中重复或与内置类型冲突的条目: " + verKey);
                }

                CompositeTypeDef def = finEntry.definition();
                Set<String> seenMemberIds = new HashSet<>();
                for (ParamDef p : def.params()) {
                    if (!seenMemberIds.add(p.identifier().value())) {
                        throw bindingInvalid("参数标识符重复: " + p.identifier().value());
                    }
                }
                for (FieldDef f : def.fields()) {
                    if (!seenMemberIds.add(f.identifier().value())) {
                        throw bindingInvalid("字段与参数标识符冲突 (S20): " + f.identifier().value());
                    }
                }

                catalog.addFinalized(finEntry);
                finalizedStrMap.put(verKey, finEntry);
                parsedEntries.add(finEntry);
            }

            Set<String> finKeys = finalizedStrMap.keySet();
            for (CatalogEntry.FinalizedEntry finEntry : parsedEntries) {
                CompositeTypeDef def = finEntry.definition();
                checkFinalizedEntryRefs(def, finKeys);
                List<FieldDef> fields = def.fields();
                for (int idx = 0; idx < fields.size(); idx++) {
                    FieldDef f = fields.get(idx);
                    if (f.refTarget() != null) {
                        if (!StaticChecker.isFinalizedRefFieldValid(def, f, catalog)) {
                            throw bindingInvalid("types 条目引用字段违反 S9 或元素类型不可解析: "
                                    + finEntry.fullName() + "@" + finEntry.version() + "#" + f.identifier().value());
                        }
                    } else if (f.type() instanceof DynamicFieldTypeRef dynRef) {
                        StaticChecker.DynamicSourceKind srcKind = StaticChecker.resolveFinalizedDynamicSourceKind(
                                def,
                                finEntry.version(),
                                idx,
                                dynRef.path(),
                                catalog
                        );
                        if (srcKind != StaticChecker.DynamicSourceKind.VALUE_DEF
                                && srcKind != StaticChecker.DynamicSourceKind.COMPOSITE_DEF) {
                            throw bindingInvalid("types 条目动态类型字段违反 S16: "
                                    + finEntry.fullName() + "@" + finEntry.version() + "#" + f.identifier().value());
                        }
                    }
                }
            }
        }

        private void checkFinalizedEntryRefs(CompositeTypeDef def, Set<String> finKeys) {
            Set<String> allParamIds = new HashSet<>(def.params().size());
            for (ParamDef p : def.params()) {
                allParamIds.add(p.identifier().value());
            }
            Set<String> allFieldIds = new HashSet<>(def.fields().size());
            for (FieldDef f : def.fields()) {
                allFieldIds.add(f.identifier().value());
            }

            for (ParamDef p : def.params()) {
                checkTypeRefResolvable(p.type(), finKeys);
            }
            for (FieldDef f : def.fields()) {
                if (f.refTarget() != null) {
                    RefTarget rt = f.refTarget();
                    if (rt.param()) {
                        if (!allParamIds.contains(rt.identifier().value())) {
                            throw bindingInvalid("ref_target 引用的参数不存在: " + rt.format());
                        }
                    } else if (!allFieldIds.contains(rt.identifier().value())) {
                        throw bindingInvalid("ref_target 引用的字段不存在: " + rt.format());
                    }
                } else {
                    checkTypeRefResolvable(f.type(), finKeys);
                }

                for (ArgumentDef arg : f.arguments()) {
                    checkArgValueTypeLiterals(arg.value(), finKeys);
                }
                for (CheckDef fc : f.fieldChecks()) {
                    if (fc.form() == CheckForm.EXPRESSION) {
                        checkExprTypeLiterals(fc.content(), finKeys);
                    }
                }
            }
            for (CheckDef tc : def.typeChecks()) {
                if (tc.form() == CheckForm.EXPRESSION) {
                    checkExprTypeLiterals(tc.content(), finKeys);
                }
            }
        }

        private void checkTypeRefResolvable(TypeRef ref, Set<String> finKeys) {
            switch (ref) {
                case DynamicFieldTypeRef ignored -> {
                }
                case BuiltinTypeRef b -> {
                    if (!builtinAllNames.contains(b.name())) {
                        throw bindingInvalid("未知的内置类型: " + b.name());
                    }
                }
                case StaticTypeRef s -> {
                    if (s.version() == null || !finKeys.contains(s.format())) {
                        throw bindingInvalid("types 条目引用了未带版本或未提供的静态类型: " + s.format());
                    }
                }
            }
        }

        private void checkArgValueTypeLiterals(String rawArgValue, Set<String> finKeys) {
            ValueNode node;
            try {
                node = ValueParser.parseArgValue(rawArgValue);
            } catch (SyntaxException ex) {
                return;
            }
            if (node instanceof ValueNode.TypeValue tv) {
                checkTypeRefResolvable(tv.type(), finKeys);
            }
        }

        private void checkExprTypeLiterals(String rawExpr, Set<String> finKeys) {
            ExprNode ast;
            try {
                ast = ExpressionParser.parse(rawExpr);
            } catch (SyntaxException ex) {
                return;
            }
            walkExprTypeLiterals(ast, finKeys);
        }

        private void walkExprTypeLiterals(ExprNode node, Set<String> finKeys) {
            switch (node) {
                case ExprNode.OrExpr orExpr -> {
                    for (ExprNode sub : orExpr.operands()) {
                        walkExprTypeLiterals(sub, finKeys);
                    }
                }
                case ExprNode.AndExpr andExpr -> {
                    for (ExprNode sub : andExpr.operands()) {
                        walkExprTypeLiterals(sub, finKeys);
                    }
                }
                case ExprNode.NotExpr notExpr -> walkExprTypeLiterals(notExpr.operand(), finKeys);
                case ExprNode.GroupExpr groupExpr -> walkExprTypeLiterals(groupExpr.inner(), finKeys);
                case ExprNode.EmptyCondition ignored -> {
                }
                case ExprNode.BinaryCondition bin -> {
                    if (bin.left() instanceof ValueNode.TypeValue tv) {
                        checkTypeRefResolvable(tv.type(), finKeys);
                    }
                    if (bin.right() instanceof ValueNode.TypeValue tv) {
                        checkTypeRefResolvable(tv.type(), finKeys);
                    }
                }
            }
        }

        // ---------- 第 2b 步：(2) dynamic_types 与 bindings 联合校验 ----------

        private void loadDynamicTypesAndBindings(JsonNode dynamicTypesNode, JsonNode bindingsNode) {
            if (bindingsNode != null) {
                for (Map.Entry<String, JsonNode> entry : bindingsNode.properties()) {
                    String bk = entry.getKey();
                    if (bk.startsWith("$")) {
                        if (!LexChars.isIdentifier(bk.substring(1))) {
                            throw bindingInvalid("非法的参数绑定键: " + bk);
                        }
                    } else if (!LexChars.isIdentifier(bk)) {
                        throw bindingInvalid("非法的字段绑定键: " + bk);
                    }
                }
            }

            Set<String> knownDynNames = new LinkedHashSet<>();
            if (dynamicTypesNode != null) {
                for (Map.Entry<String, JsonNode> entry : dynamicTypesNode.properties()) {
                    String dk = entry.getKey();
                    if (!isValidDynTypeIdentity(dk)) {
                        throw bindingInvalid("非法的 dynamic_types 键: " + dk);
                    }
                    knownDynNames.add(dk);
                }
            }
            if (bindingsNode != null) {
                for (Map.Entry<String, JsonNode> entry : bindingsNode.properties()) {
                    prescanDefinedTypesInBinding(entry.getValue(), knownDynNames);
                }
            }

            if (dynamicTypesNode != null) {
                for (Map.Entry<String, JsonNode> entry : dynamicTypesNode.properties()) {
                    String dk = entry.getKey();
                    JsonNode specNode = entry.getValue();
                    checkDictHygiene(specNode, Set.of("options"));
                    String kind = optionalText(specNode, "kind");
                    if ("value_type".equals(kind)) {
                        checkObjectKeys(
                                specNode,
                                Set.of("kind", "base", "options", "options_ordered", "min_value", "max_value"),
                                Set.of("kind", "base", "options", "options_ordered")
                        );
                        String base = requireText(specNode, "base");
                        JsonNode optsNode = specNode.get("options");
                        if (optsNode == null || !optsNode.isArray()) {
                            throw bindingInvalid("value_type.options 必须是数组");
                        }
                        List<String> options = new ArrayList<>(optsNode.size());
                        for (JsonNode optElem : optsNode) {
                            if (optElem == null || !optElem.isTextual()) {
                                throw bindingInvalid("value_type.options 元素必须是字符串");
                            }
                            options.add(optElem.textValue());
                        }
                        JsonNode ooNode = specNode.get("options_ordered");
                        if (ooNode == null || !ooNode.isBoolean()) {
                            throw bindingInvalid("value_type.options_ordered 必须是布尔值");
                        }
                        String minVal = specNode.has("min_value") ? requireText(specNode, "min_value") : null;
                        String maxVal = specNode.has("max_value") ? requireText(specNode, "max_value") : null;
                        DynamicTypeSpec.ValueTypeSpec vSpec = validateVtdInvariants(
                                base,
                                options,
                                ooNode.booleanValue(),
                                minVal,
                                maxVal
                        );
                        registerOrVerifyDynSpec(dk, vSpec);
                    } else if ("composite_type".equals(kind)) {
                        checkObjectKeys(specNode, Set.of("kind", "fields"), Set.of("kind", "fields"));
                        DynamicTypeSpec.CompositeTypeSpec cSpec =
                                parseDynCompositeFieldsSpecFromJson(specNode.get("fields"), knownDynNames);
                        registerOrVerifyDynSpec(dk, cSpec);
                    } else {
                        throw bindingInvalid("未知的 dynamic_types kind: " + kind);
                    }
                }
            }

            if (bindingsNode != null) {
                for (Map.Entry<String, JsonNode> entry : bindingsNode.properties()) {
                    extractAllDefSpecsFromBinding(entry.getValue(), knownDynNames);
                }

                for (Map.Entry<String, JsonNode> entry : bindingsNode.properties()) {
                    String bk = entry.getKey();
                    JsonNode bv = entry.getValue();
                    boolean isSelfItem = (selfField != null && selfField.equals(bk));
                    if (isSelfItem) {
                        checkDictHygiene(bv, Set.of("items"));
                        if (bv.has("items") || "ref_list".equals(optionalText(bv, "kind"))) {
                            throw bindingInvalid("self_field 顶层绑定不能是列表");
                        }
                        JsonNode optNode = bv.get("optional");
                        if ((optNode != null && optNode.isBoolean() && optNode.booleanValue()) || bv.has("empty")) {
                            throw bindingInvalid("self_field 顶层绑定不能为可选或为空");
                        }
                    }
                    ParsedBinding parsed = parseBindingNode(
                            bv,
                            knownDynNames,
                            BindingContext.TOP,
                            null,
                            null,
                            null,
                            bk,
                            false,
                            false
                    );
                    TopStaticDesc sDesc = parsed.staticDesc();
                    if (isSelfItem) {
                        sDesc = new TopStaticDesc(sDesc.elemDesc(), false, false);
                    }
                    topStaticDescs.put(bk, sDesc);
                    topRuntimeVals.put(bk, parsed.runtimeValue());
                }
            }
        }

        private void prescanDefinedTypesInBinding(JsonNode node, Set<String> collectedNames) {
            checkDictHygiene(node, Set.of("items"));
            String ty = optionalText(node, "type");
            if (StaticChecker.isDefinitionType(ty) && node.has("fields")) {
                String dt = optionalText(node, "defined_type");
                if (!isValidDynTypeIdentity(dt)) {
                    throw bindingInvalid("定义字段绑定的 defined_type 不合法: " + dt);
                }
                collectedNames.add(dt);
            }
            if (node.has("fields")) {
                JsonNode fdict = node.get("fields");
                if (fdict == null || !fdict.isObject() || fdict.isEmpty()) {
                    throw bindingInvalid("绑定的 fields 必须是非空对象");
                }
                for (Map.Entry<String, JsonNode> sub : fdict.properties()) {
                    prescanDefinedTypesInBinding(sub.getValue(), collectedNames);
                }
            }
            if (node.has("items")) {
                JsonNode items = node.get("items");
                if (items == null || !items.isArray()) {
                    throw bindingInvalid("绑定的 items 必须是数组");
                }
                for (JsonNode it : items) {
                    prescanDefinedTypesInBinding(it, collectedNames);
                }
            }
            if (node.has("target")) {
                prescanDefinedTypesInBinding(node.get("target"), collectedNames);
            }
        }

        private void extractAllDefSpecsFromBinding(JsonNode node, Set<String> knownDynNames) {
            if (node == null || !node.isObject()) {
                return;
            }
            if (node.has("fields") && node.get("fields").isObject()) {
                for (Map.Entry<String, JsonNode> sub : node.get("fields").properties()) {
                    extractAllDefSpecsFromBinding(sub.getValue(), knownDynNames);
                }
            }
            if (node.has("items") && node.get("items").isArray()) {
                for (JsonNode it : node.get("items")) {
                    extractAllDefSpecsFromBinding(it, knownDynNames);
                }
            }
            if (node.has("target") && node.get("target").isObject()) {
                extractAllDefSpecsFromBinding(node.get("target"), knownDynNames);
            }
            String ty = optionalText(node, "type");
            if (StaticChecker.isDefinitionType(ty) && node.has("fields")) {
                buildAndRegisterDefBindingSpec(node, ty, knownDynNames);
            }
        }

        private void buildAndRegisterDefBindingSpec(JsonNode node, String defTy, Set<String> knownDynNames) {
            String dtName = optionalText(node, "defined_type");
            if (!isValidDynTypeIdentity(dtName)) {
                throw bindingInvalid("定义字段 defined_type 不合法: " + dtName);
            }
            JsonNode fdict = node.get("fields");
            CompositeTypeDef builtinEntry = builtinComposites.get(defTy);
            Set<String> expectedFkeys = new HashSet<>();
            for (FieldDef f : builtinEntry.fields()) {
                expectedFkeys.add(f.identifier().value());
            }
            if (fdict == null || !fdict.isObject() || !jsonObjectKeys(fdict).equals(expectedFkeys)) {
                throw bindingInvalid("定义字段 fields 键集合与内置定义类型不匹配: " + defTy);
            }

            if ("def/core/value_type_def".equals(defTy)) {
                JsonNode baseNode = fdict.get("base");
                if (baseNode == null || !baseNode.isObject()
                        || !"def/core/type_ref".equals(optionalText(baseNode, "type"))
                        || !baseNode.has("value")
                        || baseNode.has("empty")
                        || baseNode.has("optional")) {
                    throw bindingInvalid("value_type_def.base 绑定不合法");
                }
                String baseVal = requireText(baseNode, "value");
                if (!StaticChecker.isBuiltinValueType(baseVal)) {
                    throw bindingInvalid("value_type_def.base 必须是 6 种内置值类型之一: " + baseVal);
                }

                JsonNode ooNode = fdict.get("options_ordered");
                String ooVal = (ooNode != null && ooNode.isObject()) ? optionalText(ooNode, "value") : null;
                if (ooNode == null || !ooNode.isObject()
                        || !"def/core/boolean".equals(optionalText(ooNode, "type"))
                        || (!"是".equals(ooVal) && !"否".equals(ooVal))
                        || ooNode.has("empty")
                        || ooNode.has("optional")) {
                    throw bindingInvalid("value_type_def.options_ordered 绑定不合法");
                }
                boolean ooBool = "是".equals(ooVal);

                JsonNode optsNode = fdict.get("options");
                String optsTy = (optsNode != null && optsNode.isObject()) ? optionalText(optsNode, "type") : null;
                if (optsNode == null || !optsNode.isObject()
                        || (!baseVal.equals(optsTy) && !"{base}".equals(optsTy))
                        || !optsNode.has("items") || !optsNode.get("items").isArray()
                        || optsNode.has("optional")
                        || optsNode.has("empty")) {
                    throw bindingInvalid("value_type_def.options 绑定不合法");
                }
                List<String> optVals = new ArrayList<>(optsNode.get("items").size());
                for (JsonNode oIt : optsNode.get("items")) {
                    String itTy = (oIt != null && oIt.isObject()) ? optionalText(oIt, "type") : null;
                    if (oIt == null || !oIt.isObject()
                            || (!baseVal.equals(itTy) && !"{base}".equals(itTy))
                            || !oIt.has("value")
                            || oIt.has("empty")
                            || oIt.has("optional")) {
                        throw bindingInvalid("value_type_def.options 元素绑定不合法");
                    }
                    optVals.add(requireText(oIt, "value"));
                }

                String minV = extractOptBound(fdict.get("min_value"), baseVal);
                String maxV = extractOptBound(fdict.get("max_value"), baseVal);
                DynamicTypeSpec.ValueTypeSpec spec = validateVtdInvariants(baseVal, optVals, ooBool, minV, maxV);
                registerOrVerifyDynSpec(dtName, spec);
            } else {
                JsonNode flistNode = fdict.get("fields");
                if (flistNode == null || !flistNode.isObject()
                        || !"def/core/field".equals(optionalText(flistNode, "type"))
                        || !flistNode.has("items") || !flistNode.get("items").isArray()
                        || flistNode.get("items").isEmpty()) {
                    throw bindingInvalid("composite_type_def.fields 绑定不合法");
                }
                List<RawDynFieldInput> extractedFields = new ArrayList<>(flistNode.get("items").size());
                for (JsonNode fItem : flistNode.get("items")) {
                    if (fItem == null || !fItem.isObject()
                            || !"def/core/field".equals(optionalText(fItem, "type"))) {
                        throw bindingInvalid("composite_type_def.fields 元素必须是 def/core/field");
                    }
                    JsonNode ff = fItem.get("fields");
                    if (ff == null || !ff.isObject()) {
                        throw bindingInvalid("def/core/field 缺少 fields 对象");
                    }
                    JsonNode idN = ff.get("identifier");
                    JsonNode qN = ff.get("quantity");
                    JsonNode tyN = ff.get("type");
                    JsonNode rtN = ff.get("ref_target");
                    if (idN == null || !idN.isObject() || !idN.has("value")
                            || qN == null || !qN.isObject() || !qN.has("value")
                            || tyN == null || !tyN.isObject()
                            || rtN == null || !rtN.isObject()) {
                        throw bindingInvalid("def/core/field 关键子字段缺失");
                    }
                    boolean tyHas = tyN.has("value") && !tyN.has("empty");
                    boolean rtHas = rtN.has("value") && !rtN.has("empty");
                    if (tyHas == rtHas) {
                        throw bindingInvalid("def/core/field 的 type 与 ref_target 必须恰好一个有值");
                    }
                    String fid = requireText(idN, "value");
                    String fq = requireText(qN, "value");
                    String fty = tyHas ? requireText(tyN, "value") : null;
                    String frt = rtHas ? requireText(rtN, "value") : null;
                    extractedFields.add(new RawDynFieldInput(fid, fq, fty, frt));
                }
                DynamicTypeSpec.CompositeTypeSpec cSpec = parseDynCompositeFieldsSpec(extractedFields, knownDynNames);
                registerOrVerifyDynSpec(dtName, cSpec);
            }
        }

        private static String extractOptBound(JsonNode bnode, String baseVal) {
            if (bnode == null || !bnode.isObject() || bnode.has("optional")) {
                throw bindingInvalid("value_type_def 上下界节点结构不合法");
            }
            String ty = optionalText(bnode, "type");
            if (!baseVal.equals(ty) && !"{base}".equals(ty)) {
                throw bindingInvalid("value_type_def 上下界节点 type 不匹配 base");
            }
            if (bnode.has("empty")) {
                if (!isTrueBoolean(bnode.get("empty")) || bnode.has("value")) {
                    throw bindingInvalid("value_type_def 空上下界节点不合法");
                }
                return null;
            }
            if (!bnode.has("value")) {
                throw bindingInvalid("value_type_def 非空上下界节点缺少 value");
            }
            return requireText(bnode, "value");
        }

        private DynamicTypeSpec.ValueTypeSpec validateVtdInvariants(
                String base,
                List<String> options,
                boolean optionsOrdered,
                String minVal,
                String maxVal
        ) {
            if (!StaticChecker.isBuiltinValueType(base)) {
                throw bindingInvalid("value_type 的 base 必须是 6 种内置值类型之一: " + base);
            }
            for (String opt : options) {
                if (!isValidValueLiteral(base, opt, false)) {
                    throw bindingInvalid("value_type.options 元素不合 base 字面量规范: " + opt);
                }
            }
            if (minVal != null && !isValidValueLiteral(base, minVal, false)) {
                throw bindingInvalid("value_type.min_value 不合 base 字面量规范: " + minVal);
            }
            if (maxVal != null && !isValidValueLiteral(base, maxVal, false)) {
                throw bindingInvalid("value_type.max_value 不合 base 字面量规范: " + maxVal);
            }

            // 1. bounds_need_ordered_base
            if ((minVal != null || maxVal != null) && !StaticChecker.isOrderedBuiltinValueType(base)) {
                throw bindingInvalid("无序基础类型不能设置 min_value / max_value: " + base);
            }
            // 2. ordered_base_keeps_order
            if (StaticChecker.isOrderedBuiltinValueType(base) && optionsOrdered) {
                throw bindingInvalid("有序基础类型的 options_ordered 必须为 false: " + base);
            }
            // 3. {options_ordered} 等于 否 或 {options} 不为空（且元素互不重复）
            if (optionsOrdered && (options.isEmpty() || new HashSet<>(options).size() != options.size())) {
                throw bindingInvalid("options_ordered 为 true 时 options 必须非空且无重复项");
            }
            // 4. {min_value} 为空 或 {max_value} 为空 或 {min_value} 不高于 {max_value}（必须严格为“成立”）
            if (minVal != null && maxVal != null) {
                EvalResult cmp = compareOrderValues(SyntaxSymbols.BinaryOp.LTE, base, minVal, maxVal, null);
                if (cmp != EvalResult.TRUE) {
                    throw bindingInvalid("value_type 的 min_value 不高于 max_value 必须成立，实际为: " + cmp.label());
                }
            }
            return new DynamicTypeSpec.ValueTypeSpec(base, options, optionsOrdered, minVal, maxVal);
        }

        private DynamicTypeSpec.CompositeTypeSpec parseDynCompositeFieldsSpecFromJson(
                JsonNode rawFieldsNode,
                Set<String> knownDynNames
        ) {
            if (rawFieldsNode == null || !rawFieldsNode.isArray() || rawFieldsNode.isEmpty()) {
                throw bindingInvalid("composite_type.fields 必须是非空数组");
            }
            List<RawDynFieldInput> rawInputs = new ArrayList<>(rawFieldsNode.size());
            for (JsonNode rf : rawFieldsNode) {
                checkDictHygiene(rf, Set.of());
                checkObjectKeys(
                        rf,
                        Set.of("identifier", "quantity", "type", "ref_target"),
                        Set.of("identifier", "quantity")
                );
                if (rf.has("type") == rf.has("ref_target")) {
                    throw bindingInvalid("动态复合字段的 type 与 ref_target 必须二选一");
                }
                String fid = requireText(rf, "identifier");
                String fq = requireText(rf, "quantity");
                String fty = rf.has("type") ? requireText(rf, "type") : null;
                String frt = rf.has("ref_target") ? requireText(rf, "ref_target") : null;
                rawInputs.add(new RawDynFieldInput(fid, fq, fty, frt));
            }
            return parseDynCompositeFieldsSpec(rawInputs, knownDynNames);
        }

        private DynamicTypeSpec.CompositeTypeSpec parseDynCompositeFieldsSpec(
                List<RawDynFieldInput> rawFields,
                Set<String> knownDynNames
        ) {
            if (rawFields.isEmpty()) {
                throw bindingInvalid("composite_type.fields 不能为空");
            }
            Set<String> seenFids = new HashSet<>();
            List<DynamicTypeSpec.DynamicFieldSpec> outFields = new ArrayList<>(rawFields.size());
            Map<String, String> defFidsSoFar = new LinkedHashMap<>();

            for (RawDynFieldInput rf : rawFields) {
                String fid = rf.identifier();
                if (!LexChars.isIdentifier(fid) || !seenFids.add(fid)) {
                    throw bindingInvalid("动态复合字段标识符非法或重复: " + fid);
                }
                Quantity fq = Quantity.fromLabel(rf.quantity())
                        .orElseThrow(() -> bindingInvalid("动态复合字段数量不合法: " + rf.quantity()));

                if (rf.type() != null) {
                    String ft = rf.type();
                    if (StaticChecker.isDefinitionType(ft)) {
                        if (fq != Quantity.REQUIRED) {
                            throw bindingInvalid("动态复合类型中的定义字段必须为必填 (S19): " + fid);
                        }
                        defFidsSoFar.put(fid, ft);
                    } else if ("def/core/type_ref".equals(ft) || StaticChecker.isComponentBuiltinType(ft)) {
                        throw bindingInvalid("动态复合类型字段禁止使用内置部件或 type_ref 类型 (S19): " + ft);
                    } else if (ft.startsWith("{")) {
                        TypeRef tr;
                        try {
                            tr = TypeRef.parse(ft);
                        } catch (LexException ex) {
                            throw new EvalException(EvalErrorCode.EVAL_BINDING_INVALID, ex.getMessage(), ex);
                        }
                        if (!(tr instanceof DynamicFieldTypeRef dynRef)) {
                            throw bindingInvalid("非法的动态类型字段写法: " + ft);
                        }
                        if (dynRef.path().size() == 1 && !defFidsSoFar.containsKey(dynRef.path().get(0))) {
                            throw bindingInvalid("单段动态类型字段必须指向前序定义字段: " + ft);
                        }
                    } else if (!isKnownTypeForEval(ft, knownDynNames)) {
                        throw bindingInvalid("动态复合字段引用了未知类型: " + ft);
                    }
                    outFields.add(new DynamicTypeSpec.DynamicFieldSpec(fid, fq, ft, null));
                } else {
                    RefTarget rt;
                    try {
                        rt = RefTarget.parse(rf.refTarget());
                    } catch (LexException ex) {
                        throw new EvalException(EvalErrorCode.EVAL_BINDING_INVALID, ex.getMessage(), ex);
                    }
                    if (!rt.param()) {
                        DynamicTypeSpec.DynamicFieldSpec prev = null;
                        for (DynamicTypeSpec.DynamicFieldSpec existing : outFields) {
                            if (existing.identifier().equals(rt.identifier().value())) {
                                prev = existing;
                                break;
                            }
                        }
                        if (prev == null || prev.quantity() != Quantity.LIST) {
                            throw bindingInvalid("动态复合引用字段必须指向前序列表字段: " + rt.format());
                        }
                    }
                    outFields.add(new DynamicTypeSpec.DynamicFieldSpec(fid, fq, null, rt));
                }
            }
            return new DynamicTypeSpec.CompositeTypeSpec(outFields);
        }

        private void registerOrVerifyDynSpec(String dynName, DynamicTypeSpec spec) {
            DynamicTypeSpec existing = dynTypes.get(dynName);
            if (existing != null) {
                if (!existing.equals(spec)) {
                    throw bindingInvalid("同名动态类型在多处声明的规格不一致: " + dynName);
                }
            } else {
                dynTypes.put(dynName, spec);
            }
        }

        private boolean isKnownTypeForEval(String typeStr, Set<String> knownDynNames) {
            return typeStr != null
                    && (builtinAllNames.contains(typeStr)
                        || finalizedStrMap.containsKey(typeStr)
                        || knownDynNames.contains(typeStr));
        }

        // ---------- 第 2b 步：(3) 递归校验并构造单节点 ----------

        private ParsedBinding parseBindingNode(
                JsonNode node,
                Set<String> knownDynNames,
                BindingContext context,
                String expectedType,
                Quantity expectedQuantity,
                String ownerTypeName,
                String fieldIdent,
                boolean forcePending,
                boolean expectRef
        ) {
            boolean isTop = (context == BindingContext.TOP);
            boolean allowItemId = (context == BindingContext.LIST_ITEM || context == BindingContext.REF_TARGET);
            checkDictHygiene(node, Set.of("items"));

            if (!isTop && node.has("optional")) {
                throw bindingInvalid("仅顶层单值绑定允许携带 optional");
            }

            String kind = optionalText(node, "kind");
            if (node.has("kind") && kind == null) {
                throw bindingInvalid("绑定节点 kind 必须是字符串");
            }

            // 1. 引用列表绑定（kind == "ref_list"）
            if ("ref_list".equals(kind)) {
                if (context != BindingContext.TOP && context != BindingContext.SUBFIELD) {
                    throw bindingInvalid("ref_list 仅允许出现在顶层或复合子字段");
                }
                if (expectedQuantity != null && expectedQuantity != Quantity.LIST) {
                    throw bindingInvalid("ref_list 不能绑定到非列表字段");
                }
                if (context == BindingContext.SUBFIELD && !expectRef) {
                    throw bindingInvalid("非引用子字段不能绑定 ref_list");
                }
                if (node.has("optional") || node.has("empty")) {
                    throw bindingInvalid("ref_list 禁止携带 optional 或 empty");
                }
                checkObjectKeys(
                        node,
                        Set.of("kind", "target_type", "pending", "items"),
                        Set.of("kind", "target_type", "items")
                );
                boolean pendingFlag = parseOptionalPendingTrue(node);
                String tgtTy = requireText(node, "target_type");
                if (expectedType != null && !tgtTy.equals(expectedType)) {
                    throw bindingInvalid("ref_list.target_type 与字段声明不匹配: " + tgtTy);
                }
                StaticElemDesc baseElem = staticElemDescOfType(
                        tgtTy,
                        pendingFlag || forcePending,
                        builtinAllNames,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
                RuntimeValue.RuntimeTypeInfo elemRinfo = runtimeTypeInfoOf(
                        tgtTy,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
                JsonNode itemsRaw = node.get("items");
                if (itemsRaw == null || !itemsRaw.isArray()) {
                    throw bindingInvalid("ref_list.items 必须是数组");
                }
                List<RuntimeValue> rItems = new ArrayList<>(itemsRaw.size());
                for (JsonNode it : itemsRaw) {
                    if (it == null || !it.isObject()
                            || !"ref".equals(optionalText(it, "kind"))
                            || it.has("empty")) {
                        throw bindingInvalid("ref_list.items 元素必须是非空 ref 对象");
                    }
                    ParsedBinding parsedIt = parseBindingNode(
                            it,
                            knownDynNames,
                            BindingContext.LIST_ITEM,
                            tgtTy,
                            Quantity.REQUIRED,
                            null,
                            null,
                            false,
                            true
                    );
                    rItems.add(parsedIt.runtimeValue());
                }
                return new ParsedBinding(
                        new TopStaticDesc(baseElem, true, true),
                        new RuntimeValue.ListValue(elemRinfo, tgtTy, rItems)
                );
            }

            // 2. 引用单值绑定（kind == "ref"）
            if ("ref".equals(kind)) {
                if (expectedQuantity == Quantity.LIST) {
                    throw bindingInvalid("单值 ref 不能绑定到列表字段");
                }
                if ((context == BindingContext.SUBFIELD || context == BindingContext.LIST_ITEM) && !expectRef) {
                    throw bindingInvalid("非引用位置不能绑定 ref");
                }

                if (node.has("empty")) {
                    if (context != BindingContext.TOP && context != BindingContext.SUBFIELD) {
                        throw bindingInvalid("空可选 ref 仅允许出现在顶层或可选子字段");
                    }
                    if (expectedQuantity == Quantity.REQUIRED) {
                        throw bindingInvalid("必填引用子字段不能为空");
                    }
                    if (!isTrueBoolean(node.get("empty"))) {
                        throw bindingInvalid("empty 若出现只能为布尔 true");
                    }
                    if (isTop && node.has("optional") && !isTrueBoolean(node.get("optional"))) {
                        throw bindingInvalid("empty:true 同时写 optional 时只能为 true");
                    }
                    Set<String> allowed = isTop
                            ? Set.of("kind", "target_type", "empty", "pending", "optional")
                            : Set.of("kind", "target_type", "empty", "pending");
                    checkObjectKeys(node, allowed, Set.of("kind", "target_type", "empty"));
                    boolean pendingFlag = parseOptionalPendingTrue(node);
                    String tgtTy = requireText(node, "target_type");
                    if (expectedType != null && !tgtTy.equals(expectedType)) {
                        throw bindingInvalid("空可选 ref.target_type 与期望类型不符: " + tgtTy);
                    }
                    StaticElemDesc baseElem = staticElemDescOfType(
                            tgtTy,
                            pendingFlag || forcePending,
                            builtinAllNames,
                            builtinComposites,
                            finalizedStrMap,
                            dynTypes
                    );
                    return new ParsedBinding(
                            new TopStaticDesc(baseElem, false, true),
                            RuntimeValue.EmptySingle.INSTANCE
                    );
                }

                // 有值引用单值
                Set<String> allowed = new HashSet<>(Set.of("kind", "target_id", "target"));
                if (isTop) {
                    allowed.add("optional");
                }
                if (allowItemId) {
                    allowed.add("item_id");
                }
                checkObjectKeys(node, allowed, Set.of("kind", "target_id", "target"));
                boolean optFlag = parseTopOptionalFlag(node, isTop);
                String tid = requireInstanceId(node, "target_id");
                String iid = null;
                if (node.has("item_id")) {
                    iid = requireInstanceId(node, "item_id");
                    if (iid.equals(tid)) {
                        throw bindingInvalid("引用节点 item_id 不能等于自身 target_id: " + iid);
                    }
                }
                JsonNode tgtNode = node.get("target");
                if (tgtNode == null || !tgtNode.isObject()
                        || tgtNode.has("items")
                        || "ref_list".equals(optionalText(tgtNode, "kind"))
                        || tgtNode.has("empty")) {
                    throw bindingInvalid("ref.target 必须是非列表非空的单值对象");
                }
                if (tgtNode.has("item_id")) {
                    String tgtItemId = requireInstanceId(tgtNode, "item_id");
                    if (!tgtItemId.equals(tid)) {
                        throw bindingInvalid("ref.target.item_id 必须等于外层 target_id");
                    }
                }
                boolean tgtIsRef = "ref".equals(optionalText(tgtNode, "kind"));
                ParsedBinding parsedTarget = parseBindingNode(
                        tgtNode,
                        knownDynNames,
                        BindingContext.REF_TARGET,
                        expectedType,
                        Quantity.REQUIRED,
                        null,
                        null,
                        forcePending,
                        tgtIsRef
                );

                // 沿引用链完整核对无环（将起始可选 item_id 与链上每一跳 target_id 记入访问集）
                Set<String> seenChainIds = new HashSet<>();
                if (iid != null) {
                    seenChainIds.add(iid);
                }
                if (!seenChainIds.add(tid)) {
                    throw bindingInvalid("引用链存在自环: " + tid);
                }
                RuntimeValue walk = parsedTarget.runtimeValue();
                while (walk instanceof RuntimeValue.RefValue nextRef) {
                    if (!seenChainIds.add(nextRef.targetId())) {
                        throw bindingInvalid("链式引用存在环: " + nextRef.targetId());
                    }
                    walk = nextRef.target();
                }

                boolean canEmp = isTop ? optFlag : (expectedQuantity == Quantity.OPTIONAL);
                return new ParsedBinding(
                        new TopStaticDesc(parsedTarget.staticDesc().elemDesc(), false, canEmp),
                        new RuntimeValue.RefValue(tid, parsedTarget.runtimeValue())
                );
            }

            if (expectRef) {
                throw bindingInvalid("声明为引用的位置必须绑定 ref 或 ref_list");
            }

            // 3. 普通列表绑定（含 "items"）
            if (node.has("items")) {
                if (context != BindingContext.TOP && context != BindingContext.SUBFIELD) {
                    throw bindingInvalid("列表绑定仅允许出现在顶层或复合子字段");
                }
                if (expectedQuantity != null && expectedQuantity != Quantity.LIST) {
                    throw bindingInvalid("列表绑定不能赋给非列表字段");
                }
                if (node.has("optional") || node.has("empty")) {
                    throw bindingInvalid("列表绑定禁止携带 optional 或 empty");
                }
                checkObjectKeys(node, Set.of("type", "pending", "items"), Set.of("type", "items"));
                boolean pendingFlag = parseOptionalPendingTrue(node);
                String elemTy = requireText(node, "type");
                if (forcePending && "{base}".equals(elemTy) && expectedType != null) {
                    elemTy = expectedType;
                }
                if (expectedType != null && !elemTy.equals(expectedType)) {
                    throw bindingInvalid("列表绑定元素类型与期望类型不符: " + elemTy);
                }
                StaticElemDesc baseElem = staticElemDescOfType(
                        elemTy,
                        pendingFlag || forcePending,
                        builtinAllNames,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
                RuntimeValue.RuntimeTypeInfo elemRinfo = runtimeTypeInfoOf(
                        elemTy,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
                JsonNode itemsRaw = node.get("items");
                if (itemsRaw == null || !itemsRaw.isArray()) {
                    throw bindingInvalid("列表绑定 items 必须是数组");
                }
                List<RuntimeValue> rItems = new ArrayList<>(itemsRaw.size());
                for (JsonNode it : itemsRaw) {
                    String itKind = (it != null && it.isObject()) ? optionalText(it, "kind") : null;
                    if (it == null || !it.isObject()
                            || "ref".equals(itKind) || "ref_list".equals(itKind)
                            || it.has("items") || it.has("empty")) {
                        throw bindingInvalid("普通列表元素必须是非引用非列表非空单值对象");
                    }
                    ParsedBinding parsedIt = parseBindingNode(
                            it,
                            knownDynNames,
                            BindingContext.LIST_ITEM,
                            elemTy,
                            Quantity.REQUIRED,
                            null,
                            null,
                            pendingFlag || forcePending,
                            false
                    );
                    rItems.add(parsedIt.runtimeValue());
                }
                return new ParsedBinding(
                        new TopStaticDesc(baseElem, true, true),
                        new RuntimeValue.ListValue(elemRinfo, elemTy, rItems)
                );
            }

            if (expectedQuantity == Quantity.LIST) {
                throw bindingInvalid("列表字段必须提供列表绑定");
            }

            String tyStr = requireText(node, "type");
            if (forcePending && "{base}".equals(tyStr) && expectedType != null) {
                tyStr = expectedType;
            }
            if (expectedType != null && !tyStr.equals(expectedType)) {
                throw bindingInvalid("绑定节点 type 与期望类型不符: " + tyStr + " != " + expectedType);
            }

            ClassifiedType classified = classifyTypeName(tyStr, builtinComposites, finalizedStrMap, dynTypes);

            // 4. 定义字段绑定（def/core/value_type_def 或 def/core/composite_type_def，恒为必填）
            if (classified.category() == TypeCategory.DEF_TYPE) {
                if (node.has("optional") || node.has("empty") || node.has("pending")) {
                    throw bindingInvalid("定义字段绑定禁止携带 optional、empty 或 pending");
                }
                if (expectedQuantity == Quantity.OPTIONAL) {
                    throw bindingInvalid("定义字段不能为可选");
                }
                Set<String> allowed = allowItemId
                        ? Set.of("type", "defined_type", "fields", "item_id")
                        : Set.of("type", "defined_type", "fields");
                checkObjectKeys(node, allowed, Set.of("type", "defined_type", "fields"));
                if (node.has("item_id")) {
                    requireInstanceId(node, "item_id");
                }
                String dtName = requireText(node, "defined_type");
                if (!isValidDynTypeIdentity(dtName) || !dynTypes.containsKey(dtName)) {
                    throw bindingInvalid("定义字段 defined_type 未注册或不合法: " + dtName);
                }
                Map<String, RuntimeValue> subRfields = parseCompositeSubfields(
                        tyStr,
                        toDeclaredFields(classified.compositeDef().fields()),
                        node.get("fields"),
                        knownDynNames
                );
                StaticElemDesc elemDesc = new StaticElemDesc(ElemCategory.TYPE_META, null, null, tyStr);
                return new ParsedBinding(
                        new TopStaticDesc(elemDesc, false, false),
                        new RuntimeValue.TypeValue(dtName, true, tyStr, subRfields)
                );
            }

            // 5. 复合类型单值绑定（静态复合、内置定义部件复合、动态复合）
            if (classified.category() == TypeCategory.STATIC_COMP
                    || classified.category() == TypeCategory.BUILTIN_COMP
                    || classified.category() == TypeCategory.DYN_COMP) {
                if (node.has("pending") || node.has("value")) {
                    throw bindingInvalid("复合类型绑定禁止携带 pending 或 value");
                }
                if (node.has("empty")) {
                    if ((context != BindingContext.TOP && context != BindingContext.SUBFIELD)
                            || expectedQuantity == Quantity.REQUIRED) {
                        throw bindingInvalid("必填或列表项复合绑定不能为空");
                    }
                    if (!isTrueBoolean(node.get("empty")) || node.has("fields")) {
                        throw bindingInvalid("空复合绑定 empty 必须为 true 且不能含 fields");
                    }
                    if (isTop && node.has("optional") && !isTrueBoolean(node.get("optional"))) {
                        throw bindingInvalid("空复合绑定同时写 optional 时只能为 true");
                    }
                    Set<String> allowed = isTop
                            ? Set.of("type", "empty", "optional")
                            : Set.of("type", "empty");
                    checkObjectKeys(node, allowed, Set.of("type", "empty"));
                    StaticElemDesc baseElem = staticElemDescOfType(
                            tyStr,
                            false,
                            builtinAllNames,
                            builtinComposites,
                            finalizedStrMap,
                            dynTypes
                    );
                    return new ParsedBinding(
                            new TopStaticDesc(baseElem, false, true),
                            RuntimeValue.EmptySingle.INSTANCE
                    );
                }

                Set<String> allowed = new HashSet<>(Set.of("type", "fields"));
                if (isTop) {
                    allowed.add("optional");
                }
                if (allowItemId) {
                    allowed.add("item_id");
                }
                checkObjectKeys(node, allowed, Set.of("type", "fields"));
                boolean optFlag = parseTopOptionalFlag(node, isTop);
                if (node.has("item_id")) {
                    requireInstanceId(node, "item_id");
                }
                List<DeclaredField> declaredFields = (classified.category() == TypeCategory.DYN_COMP)
                        ? toDeclaredFieldsFromDyn(((DynamicTypeSpec.CompositeTypeSpec) classified.dynamicSpec()).fields())
                        : toDeclaredFields(classified.compositeDef().fields());
                Map<String, RuntimeValue> subRfields = parseCompositeSubfields(
                        tyStr,
                        declaredFields,
                        node.get("fields"),
                        knownDynNames
                );
                StaticElemDesc baseElem = staticElemDescOfType(
                        tyStr,
                        false,
                        builtinAllNames,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
                boolean canEmp = isTop ? optFlag : (expectedQuantity == Quantity.OPTIONAL);
                return new ParsedBinding(
                        new TopStaticDesc(baseElem, false, canEmp),
                        new RuntimeValue.CompositeValue(
                                new RuntimeValue.RuntimeTypeInfo.CompositeInfo(tyStr),
                                subRfields
                        )
                );
            }

            // 6. 值类型与 type_ref 单值绑定（6 种内置值类型、动态值类型 dyn/…、def/core/type_ref）
            boolean pendingFlag = false;
            if (node.has("pending")) {
                if (!isTrueBoolean(node.get("pending")) || classified.category() == TypeCategory.TYPE_REF) {
                    throw bindingInvalid("pending 只能为布尔 true 且不能用于 def/core/type_ref");
                }
                pendingFlag = true;
            }

            if (node.has("empty")) {
                if ((context != BindingContext.TOP && context != BindingContext.SUBFIELD)
                        || expectedQuantity == Quantity.REQUIRED) {
                    throw bindingInvalid("必填或列表项值绑定不能为空");
                }
                if (!isTrueBoolean(node.get("empty")) || node.has("value")) {
                    throw bindingInvalid("空值绑定 empty 必须为 true 且不能含 value");
                }
                if (isTop && node.has("optional") && !isTrueBoolean(node.get("optional"))) {
                    throw bindingInvalid("空值绑定同时写 optional 时只能为 true");
                }
                Set<String> allowed = isTop
                        ? Set.of("type", "empty", "pending", "optional")
                        : Set.of("type", "empty", "pending");
                checkObjectKeys(node, allowed, Set.of("type", "empty"));
                StaticElemDesc baseElem = staticElemDescOfType(
                        tyStr,
                        pendingFlag || forcePending,
                        builtinAllNames,
                        builtinComposites,
                        finalizedStrMap,
                        dynTypes
                );
                return new ParsedBinding(
                        new TopStaticDesc(baseElem, false, true),
                        RuntimeValue.EmptySingle.INSTANCE
                );
            }

            Set<String> allowed = new HashSet<>(Set.of("type", "value", "pending"));
            if (isTop) {
                allowed.add("optional");
            }
            if (allowItemId) {
                allowed.add("item_id");
            }
            checkObjectKeys(node, allowed, Set.of("type", "value"));
            boolean optFlag = parseTopOptionalFlag(node, isTop);
            if (node.has("item_id")) {
                requireInstanceId(node, "item_id");
            }
            String valStr = requireText(node, "value");

            RuntimeValue rVal;
            switch (classified.category()) {
                case BUILTIN_VAL -> {
                    boolean allowQuotes = isLanguageRawTextField(ownerTypeName, fieldIdent);
                    if (!isValidValueLiteral(tyStr, valStr, allowQuotes)) {
                        throw bindingInvalid("内置值类型字面量不合法 (" + tyStr + "): " + valStr);
                    }
                    RuntimeValue.RuntimeTypeInfo.ValueInfo vInfo =
                            (RuntimeValue.RuntimeTypeInfo.ValueInfo) runtimeTypeInfoOf(
                                    tyStr,
                                    builtinComposites,
                                    finalizedStrMap,
                                    dynTypes
                            );
                    rVal = new RuntimeValue.ScalarValue(vInfo, valStr);
                }
                case DYN_VAL -> {
                    validateValueMeetsDynVtd(tyStr, (DynamicTypeSpec.ValueTypeSpec) classified.dynamicSpec(), valStr);
                    RuntimeValue.RuntimeTypeInfo.ValueInfo vInfo =
                            (RuntimeValue.RuntimeTypeInfo.ValueInfo) runtimeTypeInfoOf(
                                    tyStr,
                                    builtinComposites,
                                    finalizedStrMap,
                                    dynTypes
                            );
                    rVal = new RuntimeValue.ScalarValue(vInfo, valStr);
                }
                case TYPE_REF -> {
                    if (!isKnownTypeForEval(valStr, dynTypes.keySet())) {
                        throw bindingInvalid("type_ref 值指向未知类型: " + valStr);
                    }
                    rVal = new RuntimeValue.TypeValue(valStr, false, null, Map.of());
                }
                default -> throw bindingInvalid("意外的单值类型分类: " + classified.category());
            }

            StaticElemDesc baseElem = staticElemDescOfType(
                    tyStr,
                    pendingFlag || forcePending,
                    builtinAllNames,
                    builtinComposites,
                    finalizedStrMap,
                    dynTypes
            );
            boolean canEmp = isTop ? optFlag : (expectedQuantity == Quantity.OPTIONAL);
            return new ParsedBinding(new TopStaticDesc(baseElem, false, canEmp), rVal);
        }

        private void validateValueMeetsDynVtd(
                String dynName,
                DynamicTypeSpec.ValueTypeSpec spec,
                String valStr
        ) {
            String base = spec.base();
            if (!isValidValueLiteral(base, valStr, false)) {
                throw bindingInvalid("动态值类型实例值不合基础类型字面量规范 (" + dynName + "): " + valStr);
            }
            if (!spec.options().isEmpty() && !spec.options().contains(valStr)) {
                throw bindingInvalid("动态值类型实例值不在可选值列表中 (" + dynName + "): " + valStr);
            }
            if (spec.minValue() != null) {
                EvalResult cmp = compareOrderValues(SyntaxSymbols.BinaryOp.GTE, base, valStr, spec.minValue(), null);
                if (cmp != EvalResult.TRUE) {
                    throw bindingInvalid("动态值类型实例值违反 min_value (" + dynName + "): " + valStr);
                }
            }
            if (spec.maxValue() != null) {
                EvalResult cmp = compareOrderValues(SyntaxSymbols.BinaryOp.LTE, base, valStr, spec.maxValue(), null);
                if (cmp != EvalResult.TRUE) {
                    throw bindingInvalid("动态值类型实例值违反 max_value (" + dynName + "): " + valStr);
                }
            }
        }

        private Map<String, RuntimeValue> parseCompositeSubfields(
                String compTypeName,
                List<DeclaredField> declaredFields,
                JsonNode rawFieldsNode,
                Set<String> knownDynNames
        ) {
            if (rawFieldsNode == null || !rawFieldsNode.isObject()) {
                throw bindingInvalid("复合类型 fields 必须是 JSON 对象");
            }
            Set<String> expectedKeys = new HashSet<>(declaredFields.size());
            for (DeclaredField f : declaredFields) {
                expectedKeys.add(f.identifier());
            }
            if (!jsonObjectKeys(rawFieldsNode).equals(expectedKeys)) {
                throw bindingInvalid("复合类型 fields 键集合与类型定义不一致: " + compTypeName);
            }

            String vtdBaseVal = null;
            if ("def/core/value_type_def".equals(compTypeName)) {
                JsonNode baseB = rawFieldsNode.get("base");
                if (baseB == null || !baseB.isObject() || !baseB.has("value")) {
                    throw bindingInvalid("value_type_def.base 缺少 value");
                }
                vtdBaseVal = requireText(baseB, "value");
            }

            Map<String, RuntimeValue> parsed = new LinkedHashMap<>(declaredFields.size());
            for (int fIdx = 0; fIdx < declaredFields.size(); fIdx++) {
                DeclaredField fDef = declaredFields.get(fIdx);
                String fid = fDef.identifier();
                JsonNode subRaw = rawFieldsNode.get(fid);
                Quantity fq = fDef.quantity();
                if (fDef.refTarget() != null) {
                    String expRefTy = resolveDeclaredRefElemTypeInComp(
                            declaredFields,
                            fIdx,
                            fDef.refTarget(),
                            parsed
                    );
                    ParsedBinding subParsed = parseBindingNode(
                            subRaw,
                            knownDynNames,
                            BindingContext.SUBFIELD,
                            expRefTy,
                            fq,
                            compTypeName,
                            fid,
                            false,
                            true
                    );
                    parsed.put(fid, subParsed.runtimeValue());
                } else {
                    String ft = fDef.type();
                    boolean forceP = false;
                    String expTy;
                    if ("def/core/value_type_def".equals(compTypeName) && "{base}".equals(ft)) {
                        expTy = vtdBaseVal;
                        forceP = true;
                    } else if (ft.startsWith("{")) {
                        List<String> segs = parseDynamicPathSegments(ft);
                        expTy = resolveDynamicSlotTypeInCompFields(segs, parsed);
                    } else {
                        expTy = ft;
                    }
                    ParsedBinding subParsed = parseBindingNode(
                            subRaw,
                            knownDynNames,
                            BindingContext.SUBFIELD,
                            expTy,
                            fq,
                            compTypeName,
                            fid,
                            forceP,
                            false
                    );
                    parsed.put(fid, subParsed.runtimeValue());
                }
            }
            return parsed;
        }

        private static String resolveDeclaredRefElemTypeInComp(
                List<DeclaredField> ownerFields,
                int fieldIdx,
                RefTarget refTarget,
                Map<String, RuntimeValue> parsedSubfields
        ) {
            if (refTarget.param()) {
                return null;
            }
            String targetIdent = refTarget.identifier().value();
            DeclaredField prevF = null;
            for (int i = 0; i < fieldIdx; i++) {
                if (ownerFields.get(i).identifier().equals(targetIdent)) {
                    prevF = ownerFields.get(i);
                    break;
                }
            }
            RuntimeValue prevR = parsedSubfields.get(targetIdent);
            if (prevF == null
                    || prevF.quantity() != Quantity.LIST
                    || !(prevR instanceof RuntimeValue.ListValue lv)) {
                throw bindingInvalid("复合实例内部 ref_target 未指向合法前序列表字段: " + refTarget.format());
            }
            return lv.declaredElementType();
        }

        private static List<String> parseDynamicPathSegments(String dynTypeText) {
            try {
                TypeRef tr = TypeRef.parse(dynTypeText);
                if (tr instanceof DynamicFieldTypeRef dynRef) {
                    return dynRef.path();
                }
            } catch (LexException ex) {
                throw new EvalException(EvalErrorCode.EVAL_BINDING_INVALID, ex.getMessage(), ex);
            }
            throw bindingInvalid("非法的动态字段路径类型: " + dynTypeText);
        }

        private static List<DeclaredField> toDeclaredFields(List<FieldDef> fields) {
            List<DeclaredField> out = new ArrayList<>(fields.size());
            for (FieldDef f : fields) {
                out.add(new DeclaredField(
                        f.identifier().value(),
                        f.quantity(),
                        f.type() != null ? f.type().format() : null,
                        f.refTarget()
                ));
            }
            return out;
        }

        private static List<DeclaredField> toDeclaredFieldsFromDyn(List<DynamicTypeSpec.DynamicFieldSpec> fields) {
            List<DeclaredField> out = new ArrayList<>(fields.size());
            for (DynamicTypeSpec.DynamicFieldSpec f : fields) {
                out.add(new DeclaredField(
                        f.identifier(),
                        f.quantity(),
                        f.type(),
                        f.refTarget()
                ));
            }
            return out;
        }

        private static void checkDictHygiene(JsonNode node, Set<String> allowedEmptyListKeys) {
            if (node == null || !node.isObject() || node.isEmpty()) {
                throw bindingInvalid("绑定或动态类型节点必须是非空 JSON 对象");
            }
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String k = entry.getKey();
                JsonNode v = entry.getValue();
                if (v == null || v.isNull() || (v.isObject() && v.isEmpty())) {
                    throw bindingInvalid("绑定或动态类型节点属性值不能为 null 或空对象: " + k);
                }
                if (v.isArray() && v.isEmpty() && !allowedEmptyListKeys.contains(k)) {
                    throw bindingInvalid("绑定或动态类型节点属性不允许为空数组: " + k);
                }
            }
        }

        private static void checkObjectKeys(JsonNode obj, Set<String> allowed, Set<String> required) {
            Set<String> keys = jsonObjectKeys(obj);
            if (!allowed.containsAll(keys) || !keys.containsAll(required)) {
                throw bindingInvalid("对象键集合不合法: " + keys);
            }
        }

        private static Set<String> jsonObjectKeys(JsonNode obj) {
            Set<String> keys = new HashSet<>();
            for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                keys.add(entry.getKey());
            }
            return keys;
        }

        private static String optionalText(JsonNode obj, String key) {
            JsonNode n = obj.get(key);
            return (n != null && n.isTextual()) ? n.textValue() : null;
        }

        private static String requireText(JsonNode obj, String key) {
            JsonNode n = obj.get(key);
            if (n == null || !n.isTextual()) {
                throw bindingInvalid("字段 " + key + " 必须是字符串");
            }
            return n.textValue();
        }

        private static String requireInstanceId(JsonNode obj, String key) {
            String val = requireText(obj, key);
            if (!LexChars.isInstanceId(val)) {
                throw bindingInvalid("字段 " + key + " 不是合法的实例标识: " + val);
            }
            return val;
        }

        private static boolean isTrueBoolean(JsonNode n) {
            return n != null && n.isBoolean() && n.booleanValue();
        }

        private static boolean parseOptionalPendingTrue(JsonNode obj) {
            if (!obj.has("pending")) {
                return false;
            }
            if (!isTrueBoolean(obj.get("pending"))) {
                throw bindingInvalid("pending 若出现只能为布尔 true");
            }
            return true;
        }

        private static boolean parseTopOptionalFlag(JsonNode obj, boolean isTop) {
            if (!isTop || !obj.has("optional")) {
                return false;
            }
            JsonNode opt = obj.get("optional");
            if (opt == null || !opt.isBoolean()) {
                throw bindingInvalid("optional 必须是布尔值");
            }
            return opt.booleanValue();
        }
    }
}
