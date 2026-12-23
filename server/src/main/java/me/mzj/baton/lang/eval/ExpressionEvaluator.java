package me.mzj.baton.lang.eval;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.SyntaxSymbols;
import me.mzj.baton.lang.syntax.ValueNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 无状态表达式四值求值器主入口（计划 4.3，规范一、5，二、2–4，三、1–2，四、1 S11/S12，五、6，附录 A，DEC-20261220-01）。
 */
public final class ExpressionEvaluator {

    private static final Set<String> ALLOWED_TOP_KEYS = Set.of(
            "expression",
            "types",
            "dynamic_types",
            "self_field",
            "bindings"
    );

    public record ValidatedRequest(
            String expressionText,
            String selfField,
            JsonNode typesNode,
            JsonNode dynamicTypesNode,
            JsonNode bindingsNode
    ) {
    }

    private ExpressionEvaluator() {
    }

    /**
     * 执行第 0 层（顶层非对象）、第 1 层（①→④ 固定顺序）及第 2 层顶层标量（{@code expression}、{@code self_field}）校验。
     * 供直接 Java API 与验证台 {@code EvalCapabilities} 共用。
     */
    public static ValidatedRequest validateTopLevelInput(JsonNode input) {
        // 第 0 层：顶层非对象
        if (input == null || !input.isObject()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "顶层输入必须是 JSON 对象");
        }

        // 第 1 层 ①：空对象或顶层直接属性值为 null / {} / []
        if (input.isEmpty()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "顶层输入不能为空对象");
        }
        for (Map.Entry<String, JsonNode> entry : input.properties()) {
            JsonNode v = entry.getValue();
            if (v == null || v.isNull()
                    || (v.isObject() && v.isEmpty())
                    || (v.isArray() && v.isEmpty())) {
                throw new EvalException(
                        EvalErrorCode.FORMAT_STRUCTURE_INVALID,
                        "顶层属性不能为 null、空对象或空数组: " + entry.getKey()
                );
            }
        }

        // 第 1 层 ②：未知顶层键（含无状态能力禁传的 state）
        for (Map.Entry<String, JsonNode> entry : input.properties()) {
            if (!ALLOWED_TOP_KEYS.contains(entry.getKey())) {
                throw new EvalException(EvalErrorCode.FORMAT_KEY_UNKNOWN, "未知的顶层键: " + entry.getKey());
            }
        }

        // 第 1 层 ③：必填顶层键 expression
        if (!input.has("expression")) {
            throw new EvalException(EvalErrorCode.FORMAT_KEY_MISSING, "缺少必填键 expression");
        }

        // 第 1 层 ④：可选顶层容器键类型（types -> dynamic_types -> bindings）
        JsonNode typesNode = input.get("types");
        if (typesNode != null && !typesNode.isArray()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "types 必须是 JSON 数组");
        }
        JsonNode dynamicTypesNode = input.get("dynamic_types");
        if (dynamicTypesNode != null && !dynamicTypesNode.isObject()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "dynamic_types 必须是 JSON 对象");
        }
        JsonNode bindingsNode = input.get("bindings");
        if (bindingsNode != null && !bindingsNode.isObject()) {
            throw new EvalException(EvalErrorCode.FORMAT_STRUCTURE_INVALID, "bindings 必须是 JSON 对象");
        }

        // 第 2 层顶层标量：① expression 须为字符串 -> ② self_field 须为合法标识符字符串
        JsonNode exprNode = input.get("expression");
        if (!exprNode.isTextual()) {
            throw new EvalException(EvalErrorCode.FORMAT_VALUE_INVALID, "expression 必须是字符串");
        }
        String selfField = null;
        JsonNode sfNode = input.get("self_field");
        if (sfNode != null) {
            if (!sfNode.isTextual() || !LexChars.isIdentifier(sfNode.textValue())) {
                throw new EvalException(EvalErrorCode.FORMAT_VALUE_INVALID, "self_field 必须是合法标识符");
            }
            selfField = sfNode.textValue();
        }

        return new ValidatedRequest(
                exprNode.textValue(),
                selfField,
                typesNode,
                dynamicTypesNode,
                bindingsNode
        );
    }

    /**
     * 直接 Java API 入口：对完整 {@code eval.expression} JSON 请求执行第 0–3 层全链路校验与求值。
     */
    public static EvalResult evaluateJsonInput(JsonNode input) {
        ValidatedRequest req = validateTopLevelInput(input);
        ExprNode ast = parseExpressionOrThrow(req.expressionText());
        EvalEnvironment env = EvalEnvironment.fromJson(
                req.typesNode(),
                req.dynamicTypesNode(),
                req.bindingsNode(),
                req.selfField()
        );
        return evaluate(ast, env);
    }

    /**
     * 直接 Java API 入口：解析表达式原文并在给定环境中求值。
     */
    public static EvalResult evaluate(String expressionText, EvalEnvironment env) {
        Objects.requireNonNull(env, "env");
        if (expressionText == null) {
            throw new EvalException(EvalErrorCode.FORMAT_VALUE_INVALID, "expression 不能为 null");
        }
        ExprNode ast = parseExpressionOrThrow(expressionText);
        return evaluate(ast, env);
    }

    /**
     * 已解析语法树求值入口（供阶段 5–7 执行器及验证台 {@code EvalCapabilities} 下层句法调用后复用）。
     */
    public static EvalResult evaluate(ExprNode ast, EvalEnvironment env) {
        Objects.requireNonNull(ast, "ast");
        Objects.requireNonNull(env, "env");

        // 第 2c 步：整棵句法树两遍静态检查（第一遍 S11 严格优先于第二遍静态 S12）
        Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache = checkAstS11AndS12(ast, env);

        // 第 3 步：四值逻辑求值与运行时取值待定类型相容性检查
        return evalAst(ast, env, pathCache);
    }

    private static ExprNode parseExpressionOrThrow(String expressionText) {
        try {
            return ExpressionParser.parse(expressionText);
        } catch (SyntaxException ex) {
            throw new EvalException(EvalErrorCode.EXPRESSION_INVALID, ex.getMessage(), ex);
        }
    }

    // =====================================================================
    // 第 2c 步：整棵句法树 S11（EVAL_NAME_UNRESOLVED）与静态 S12（EVAL_TYPE_INVALID）
    // =====================================================================

    private static Map<List<String>, EvalEnvironment.ResolvedPathS12> checkAstS11AndS12(
            ExprNode ast,
            EvalEnvironment env
    ) {
        Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache = new LinkedHashMap<>();
        walkS11(ast, env, pathCache);
        walkS12(ast, env, pathCache);
        return pathCache;
    }

    private static void walkS11(
            ExprNode node,
            EvalEnvironment env,
            Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache
    ) {
        switch (node) {
            case ExprNode.OrExpr orExpr -> {
                for (ExprNode child : orExpr.operands()) {
                    walkS11(child, env, pathCache);
                }
            }
            case ExprNode.AndExpr andExpr -> {
                for (ExprNode child : andExpr.operands()) {
                    walkS11(child, env, pathCache);
                }
            }
            case ExprNode.NotExpr notExpr -> walkS11(notExpr.operand(), env, pathCache);
            case ExprNode.GroupExpr groupExpr -> walkS11(groupExpr.inner(), env, pathCache);
            case ExprNode.EmptyCondition emptyCond -> {
                List<String> segs = emptyCond.operand().segments();
                pathCache.computeIfAbsent(segs, env::resolvePathS11);
            }
            case ExprNode.BinaryCondition bin -> {
                if (bin.left() instanceof ValueNode.NameValue lnv) {
                    pathCache.computeIfAbsent(lnv.segments(), env::resolvePathS11);
                }
                if (bin.right() instanceof ValueNode.NameValue rnv) {
                    pathCache.computeIfAbsent(rnv.segments(), env::resolvePathS11);
                }
            }
        }
    }

    private static void walkS12(
            ExprNode node,
            EvalEnvironment env,
            Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache
    ) {
        switch (node) {
            case ExprNode.OrExpr orExpr -> {
                for (ExprNode child : orExpr.operands()) {
                    walkS12(child, env, pathCache);
                }
            }
            case ExprNode.AndExpr andExpr -> {
                for (ExprNode child : andExpr.operands()) {
                    walkS12(child, env, pathCache);
                }
            }
            case ExprNode.NotExpr notExpr -> walkS12(notExpr.operand(), env, pathCache);
            case ExprNode.GroupExpr groupExpr -> walkS12(groupExpr.inner(), env, pathCache);
            case ExprNode.EmptyCondition emptyCond -> {
                StaticChecker.S12Operand op = toS12Operand(emptyCond.operand(), env, pathCache);
                if (!op.canBeEmpty()) {
                    throw new EvalException(
                            EvalErrorCode.EVAL_TYPE_INVALID,
                            "不可为空的操作数不能使用 为空/不为空 (S12)"
                    );
                }
            }
            case ExprNode.BinaryCondition bin -> {
                StaticChecker.S12Operand leftOp = toS12Operand(bin.left(), env, pathCache);
                StaticChecker.S12Operand rightOp = toS12Operand(bin.right(), env, pathCache);
                if (!StaticChecker.isBinaryConditionCompatible(bin.op(), leftOp, rightOp)) {
                    throw new EvalException(
                            EvalErrorCode.EVAL_TYPE_INVALID,
                            "二元条件类型不相容 (S12): " + bin.op().symbol()
                    );
                }
            }
        }
    }

    private static StaticChecker.S12Operand toS12Operand(
            ValueNode valNode,
            EvalEnvironment env,
            Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache
    ) {
        return switch (valNode) {
            case ValueNode.NameValue nv -> pathCache.get(nv.segments()).operand();
            case ValueNode.TypeValue tv -> {
                if (!env.isValidAstTypeLiteral(tv.type())) {
                    throw new EvalException(
                            EvalErrorCode.EVAL_TYPE_INVALID,
                            "表达式中的类型字面量无法解析: " + tv.type().format()
                    );
                }
                yield new StaticChecker.S12Operand.TypeMeta(false, false);
            }
            case ValueNode.LiteralNode lit -> {
                if (lit.kind() == LiteralKind.SET) {
                    LiteralValue.SetLiteral setLit = (LiteralValue.SetLiteral) lit.value();
                    String elemBuiltin = StaticChecker.literalKindToBuiltinName(setLit.elementKind());
                    yield new StaticChecker.S12Operand.SetLiteral(elemBuiltin);
                }
                String builtin = StaticChecker.literalKindToBuiltinName(lit.kind());
                yield new StaticChecker.S12Operand.BuiltinValue(builtin, false, false);
            }
        };
    }

    // =====================================================================
    // 第 3 步：运行时四值逻辑求值与“取值待定”相容性检查
    // =====================================================================

    private static EvalResult evalAst(
            ExprNode node,
            EvalEnvironment env,
            Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache
    ) {
        return switch (node) {
            case ExprNode.OrExpr orExpr -> {
                List<EvalResult> subVals = new ArrayList<>(orExpr.operands().size());
                for (ExprNode child : orExpr.operands()) {
                    subVals.add(evalAst(child, env, pathCache));
                }
                yield EvalResult.combineOr(subVals);
            }
            case ExprNode.AndExpr andExpr -> {
                List<EvalResult> subVals = new ArrayList<>(andExpr.operands().size());
                for (ExprNode child : andExpr.operands()) {
                    subVals.add(evalAst(child, env, pathCache));
                }
                yield EvalResult.combineAnd(subVals);
            }
            case ExprNode.NotExpr notExpr -> evalAst(notExpr.operand(), env, pathCache).negate();
            case ExprNode.GroupExpr groupExpr -> evalAst(groupExpr.inner(), env, pathCache);
            case ExprNode.EmptyCondition emptyCond -> {
                RuntimeValue rv = evalOperandRuntime(emptyCond.operand(), env, pathCache);
                boolean isEmpty = (rv == RuntimeValue.EmptySingle.INSTANCE)
                        || (rv instanceof RuntimeValue.ListValue lv && lv.items().isEmpty());
                if (emptyCond.op() == SyntaxSymbols.EmptyOp.IS_EMPTY) {
                    yield isEmpty ? EvalResult.TRUE : EvalResult.FALSE;
                }
                yield isEmpty ? EvalResult.FALSE : EvalResult.TRUE;
            }
            case ExprNode.BinaryCondition bin -> {
                RuntimeValue lv = evalOperandRuntime(bin.left(), env, pathCache);
                RuntimeValue rv = evalOperandRuntime(bin.right(), env, pathCache);
                yield evalBinaryCondition(bin.op(), lv, rv, env);
            }
        };
    }

    private static RuntimeValue evalOperandRuntime(
            ValueNode valNode,
            EvalEnvironment env,
            Map<List<String>, EvalEnvironment.ResolvedPathS12> pathCache
    ) {
        return switch (valNode) {
            case ValueNode.NameValue nv -> env.evalPathRuntime(nv.segments(), pathCache.get(nv.segments()));
            case ValueNode.TypeValue tv -> new RuntimeValue.TypeValue(tv.type().format(), false, null, Map.of());
            case ValueNode.LiteralNode lit -> {
                if (lit.kind() == LiteralKind.SET) {
                    LiteralValue.SetLiteral setLit = (LiteralValue.SetLiteral) lit.value();
                    String baseTy = StaticChecker.literalKindToBuiltinName(setLit.elementKind());
                    List<String> elemTexts = new ArrayList<>(setLit.elements().size());
                    for (LiteralValue elem : setLit.elements()) {
                        elemTexts.add(literalValueToUnifiedText(elem));
                    }
                    yield new RuntimeValue.SetValue(baseTy, elemTexts);
                }
                String baseTy = StaticChecker.literalKindToBuiltinName(lit.kind());
                String valText = literalValueToUnifiedText(lit.value());
                yield new RuntimeValue.ScalarValue(
                        new RuntimeValue.RuntimeTypeInfo.ValueInfo(baseTy, null, null),
                        valText
                );
            }
        };
    }

    private static String literalValueToUnifiedText(LiteralValue val) {
        if (val instanceof LiteralValue.TextLiteral tl) {
            return tl.value();
        }
        return val.format();
    }

    private static EvalResult evalBinaryCondition(
            SyntaxSymbols.BinaryOp op,
            RuntimeValue lv,
            RuntimeValue rv,
            EvalEnvironment env
    ) {
        // 3.1 空单个值优先得 "因空不成立"（0 项空列表 [] 不是空单个值）
        if (lv == RuntimeValue.EmptySingle.INSTANCE || rv == RuntimeValue.EmptySingle.INSTANCE) {
            return EvalResult.FALSE_DUE_TO_EMPTY;
        }

        // 3.2 运行时“取值待定”实际类型相容性核对与 3.3 具体值运算
        return switch (op) {
            case EQ, NE -> {
                if (lv instanceof RuntimeValue.ListValue ll) {
                    RuntimeValue.ListValue rl = (RuntimeValue.ListValue) rv;
                    RuntimeValue.RuntimeTypeInfo le = ll.elementTypeInfo();
                    RuntimeValue.RuntimeTypeInfo re = rl.elementTypeInfo();
                    if (le instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo
                            || re instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo) {
                        if (!(le instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo lvi)
                                || !(re instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo rvi)
                                || !lvi.base().equals(rvi.base())) {
                            throw pendingIncompatible("列表元素运行时实际值类型不一致");
                        }
                    }
                } else {
                    RuntimeValue.RuntimeTypeInfo lt = unwrappedTypeInfo(lv);
                    RuntimeValue.RuntimeTypeInfo rt = unwrappedTypeInfo(rv);
                    if (lt == RuntimeValue.RuntimeTypeInfo.TypeMetaInfo.INSTANCE
                            && rt == RuntimeValue.RuntimeTypeInfo.TypeMetaInfo.INSTANCE) {
                        // 类型比较放行
                    } else if (lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo
                            || rt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo) {
                        if (!(lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo lvi)
                                || !(rt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo rvi)
                                || !lvi.base().equals(rvi.base())) {
                            throw pendingIncompatible("等于/不等于 两边运行时实际值类型不一致");
                        }
                    }
                }
                boolean eq = valuesEqual(lv, rv);
                if (op == SyntaxSymbols.BinaryOp.EQ) {
                    yield eq ? EvalResult.TRUE : EvalResult.FALSE;
                }
                yield eq ? EvalResult.FALSE : EvalResult.TRUE;
            }
            case IN, NOT_IN -> {
                RuntimeValue.RuntimeTypeInfo lt = unwrappedTypeInfo(lv);
                EvalResult res;
                if (rv instanceof RuntimeValue.SetValue setVal) {
                    if (!(lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo lvi)
                            || !lvi.base().equals(setVal.base())) {
                        throw pendingIncompatible("属于/不属于 集合时左边运行时实际值类型与集合元素不一致");
                    }
                    RuntimeValue.ScalarValue lScalar = (RuntimeValue.ScalarValue) unwrapRef(lv);
                    res = setVal.elements().contains(lScalar.value()) ? EvalResult.TRUE : EvalResult.FALSE;
                } else if (rv instanceof RuntimeValue.ListValue listVal) {
                    RuntimeValue.RuntimeTypeInfo re = listVal.elementTypeInfo();
                    if (lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo
                            || re instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo) {
                        if (!(lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo lvi)
                                || !(re instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo rvi)
                                || !lvi.base().equals(rvi.base())) {
                            throw pendingIncompatible("属于/不属于 列表时运行时实际值类型不一致");
                        }
                    }
                    boolean hit = false;
                    for (RuntimeValue item : listVal.items()) {
                        if (valuesEqual(lv, item)) {
                            hit = true;
                            break;
                        }
                    }
                    res = hit ? EvalResult.TRUE : EvalResult.FALSE;
                } else {
                    RuntimeValue rUnwrapped = unwrapRef(rv);
                    if (rUnwrapped instanceof RuntimeValue.TypeValue typeVal) {
                        res = evalBelongsToType(lv, typeVal, env);
                    } else {
                        RuntimeValue.RuntimeTypeInfo rt = unwrappedTypeInfo(rUnwrapped);
                        if (!(rt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo rvi)
                                || !"def/core/time_span".equals(rvi.base())
                                || !(lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo lvi)
                                || !"def/core/time_point".equals(lvi.base())) {
                            throw pendingIncompatible("属于/不属于 单个非类型值时要求左为时点、右为时间段");
                        }
                        RuntimeValue.ScalarValue lScalar = (RuntimeValue.ScalarValue) unwrapRef(lv);
                        RuntimeValue.ScalarValue rScalar = (RuntimeValue.ScalarValue) rUnwrapped;
                        LiteralValue.TimePointLiteral tp = Literals.parseTimePoint(lScalar.value());
                        LiteralValue.TimeSpanLiteral span = Literals.parseTimeSpan(rScalar.value());
                        String tpTime = tp.time() != null ? tp.time() : "00:00";
                        String sTime = span.start().time() != null ? span.start().time() : "00:00";
                        String eTime = span.end().time() != null ? span.end().time() : "23:59";
                        boolean inSpan = EvalEnvironment.compareInstants(
                                span.start().date(), sTime, tp.date(), tpTime
                        ) <= 0 && EvalEnvironment.compareInstants(
                                tp.date(), tpTime, span.end().date(), eTime
                        ) <= 0;
                        res = inSpan ? EvalResult.TRUE : EvalResult.FALSE;
                    }
                }
                yield (op == SyntaxSymbols.BinaryOp.IN) ? res : res.negate();
            }
            case GTE, LTE -> {
                RuntimeValue.RuntimeTypeInfo lt = unwrappedTypeInfo(lv);
                RuntimeValue.RuntimeTypeInfo rt = unwrappedTypeInfo(rv);
                if (!(lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo lvi)
                        || !(rt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo rvi)) {
                    throw pendingIncompatible("不低于/不高于 仅支持值类型");
                }
                List<String> orderedOpts;
                if (lvi.orderedOptions() != null || rvi.orderedOptions() != null) {
                    if (lvi.dynId() == null || !lvi.dynId().equals(rvi.dynId())) {
                        throw pendingIncompatible("按可选值有序的动态值类型只能在同一个定义位置的值之间比较");
                    }
                    orderedOpts = lvi.orderedOptions();
                } else {
                    if (!lvi.base().equals(rvi.base()) || !StaticChecker.isOrderedBuiltinValueType(lvi.base())) {
                        throw pendingIncompatible("不低于/不高于 要求同一种有序内置值类型");
                    }
                    orderedOpts = null;
                }
                RuntimeValue.ScalarValue lScalar = (RuntimeValue.ScalarValue) unwrapRef(lv);
                RuntimeValue.ScalarValue rScalar = (RuntimeValue.ScalarValue) unwrapRef(rv);
                yield EvalEnvironment.compareOrderValues(
                        op,
                        lvi.base(),
                        lScalar.value(),
                        rScalar.value(),
                        orderedOpts
                );
            }
        };
    }

    private static EvalResult evalBelongsToType(
            RuntimeValue lv,
            RuntimeValue.TypeValue typeVal,
            EvalEnvironment env
    ) {
        RuntimeValue lUnwrapped = unwrapRef(lv);
        RuntimeValue.RuntimeTypeInfo lt = unwrappedTypeInfo(lUnwrapped);
        String targetId = typeVal.typeIdentity();

        if (StaticChecker.isBuiltinValueType(targetId)) {
            return (lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo vi && vi.base().equals(targetId))
                    ? EvalResult.TRUE
                    : EvalResult.FALSE;
        }
        if ("def/core/type_ref".equals(targetId)) {
            return EvalResult.FALSE;
        }
        if (env.isStaticOrBuiltinComposite(targetId)) {
            return (lt instanceof RuntimeValue.RuntimeTypeInfo.CompositeInfo ci
                    && ci.compositeTypeIdentity().equals(targetId))
                    ? EvalResult.TRUE
                    : EvalResult.FALSE;
        }

        DynamicTypeSpec dspec = env.getDynamicTypeSpec(targetId);
        if (dspec instanceof DynamicTypeSpec.CompositeTypeSpec) {
            return (lt instanceof RuntimeValue.RuntimeTypeInfo.CompositeInfo ci
                    && ci.compositeTypeIdentity().equals(targetId))
                    ? EvalResult.TRUE
                    : EvalResult.FALSE;
        }

        DynamicTypeSpec.ValueTypeSpec vspec = (DynamicTypeSpec.ValueTypeSpec) dspec;
        if (lt instanceof RuntimeValue.RuntimeTypeInfo.ValueInfo vi) {
            if (targetId.equals(vi.dynId())) {
                return EvalResult.TRUE;
            }
            if (!vspec.base().equals(vi.base())) {
                return EvalResult.FALSE;
            }
            String valStr = ((RuntimeValue.ScalarValue) lUnwrapped).value();
            List<EvalResult> parts = new ArrayList<>(3);
            if (!vspec.options().isEmpty()) {
                parts.add(vspec.options().contains(valStr) ? EvalResult.TRUE : EvalResult.FALSE);
            }
            if (vspec.minValue() != null) {
                parts.add(EvalEnvironment.compareOrderValues(
                        SyntaxSymbols.BinaryOp.GTE,
                        vspec.base(),
                        valStr,
                        vspec.minValue(),
                        null
                ));
            }
            if (vspec.maxValue() != null) {
                parts.add(EvalEnvironment.compareOrderValues(
                        SyntaxSymbols.BinaryOp.LTE,
                        vspec.base(),
                        valStr,
                        vspec.maxValue(),
                        null
                ));
            }
            return parts.isEmpty() ? EvalResult.TRUE : EvalResult.combineAnd(parts);
        }
        return EvalResult.FALSE;
    }

    private static boolean valuesEqual(RuntimeValue lv, RuntimeValue rv) {
        boolean lIsRef = (lv instanceof RuntimeValue.RefValue);
        boolean rIsRef = (rv instanceof RuntimeValue.RefValue);
        if (lIsRef && rIsRef) {
            String lId = EvalEnvironment.chaseRef((RuntimeValue.RefValue) lv).lastTargetId();
            String rId = EvalEnvironment.chaseRef((RuntimeValue.RefValue) rv).lastTargetId();
            return Objects.equals(lId, rId);
        }
        if (lIsRef) {
            RuntimeValue lUlt = EvalEnvironment.chaseRef((RuntimeValue.RefValue) lv).target();
            return valuesEqual(lUlt, rv);
        }
        if (rIsRef) {
            RuntimeValue rUlt = EvalEnvironment.chaseRef((RuntimeValue.RefValue) rv).target();
            return valuesEqual(lv, rUlt);
        }

        if (lv instanceof RuntimeValue.TypeValue ltv && rv instanceof RuntimeValue.TypeValue rtv) {
            return ltv.typeIdentity().equals(rtv.typeIdentity());
        }
        if (lv instanceof RuntimeValue.ScalarValue lsv && rv instanceof RuntimeValue.ScalarValue rsv) {
            return lsv.value().equals(rsv.value());
        }
        if (lv instanceof RuntimeValue.ListValue llv && rv instanceof RuntimeValue.ListValue rlv) {
            if (llv.items().size() != rlv.items().size()) {
                return false;
            }
            for (int i = 0; i < llv.items().size(); i++) {
                if (!valuesEqual(llv.items().get(i), rlv.items().get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (lv instanceof RuntimeValue.CompositeValue lcv && rv instanceof RuntimeValue.CompositeValue rcv) {
            if (!lcv.typeInfo().compositeTypeIdentity().equals(rcv.typeInfo().compositeTypeIdentity())) {
                return false;
            }
            for (Map.Entry<String, RuntimeValue> entry : lcv.fields().entrySet()) {
                RuntimeValue lf = entry.getValue();
                RuntimeValue rf = rcv.fields().get(entry.getKey());
                boolean lEmp = (lf == RuntimeValue.EmptySingle.INSTANCE);
                boolean rEmp = (rf == RuntimeValue.EmptySingle.INSTANCE);
                if (lEmp && rEmp) {
                    continue;
                }
                if (lEmp || rEmp) {
                    return false;
                }
                if (!valuesEqual(lf, rf)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static RuntimeValue unwrapRef(RuntimeValue val) {
        if (val instanceof RuntimeValue.RefValue refVal) {
            return EvalEnvironment.chaseRef(refVal).target();
        }
        return val;
    }

    private static RuntimeValue.RuntimeTypeInfo unwrappedTypeInfo(RuntimeValue val) {
        RuntimeValue unwrapped = unwrapRef(val);
        return switch (unwrapped) {
            case RuntimeValue.ScalarValue sv -> sv.typeInfo();
            case RuntimeValue.TypeValue ignored -> RuntimeValue.RuntimeTypeInfo.TypeMetaInfo.INSTANCE;
            case RuntimeValue.CompositeValue cv -> cv.typeInfo();
            default -> throw new IllegalStateException("意外的单个运行时值种类: " + unwrapped);
        };
    }

    private static EvalException pendingIncompatible(String message) {
        return new EvalException(EvalErrorCode.EVAL_PENDING_TYPE_INCOMPATIBLE, message);
    }
}
