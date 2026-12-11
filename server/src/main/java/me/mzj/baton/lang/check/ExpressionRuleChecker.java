package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CheckScope;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.SyntaxSymbols;
import me.mzj.baton.lang.syntax.ValueNode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * 表达式与可见性规则检查器（计划 1.7）：
 * 负责动态类型来源（S16）、校验中名字可见性与花括号配对（S11）、表达式句法与运算类型相容（S12），
 * 以及校验表达式句法树中每处类型字面量的解析检查（V3）。
 */
final class ExpressionRuleChecker {

    private record CheckEvalContext(
            Set<String> visibleFieldIds,
            String selfFieldId,
            boolean perItemScope,
            DefTargetType targetType,
            DefMember member,
            String checkPath
    ) {
    }

    private ExpressionRuleChecker() {
    }

    /**
     * 检查存活动态类型字段的来源路径（S16）。
     * 来源路径经过类型无法确定的成员时（{@link PathTypeResolver.DynamicSourceOutcome#INDETERMINATE}）不报 S16。
     */
    static void checkDynamicSources(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            if (f.type() instanceof DynamicFieldTypeRef dynRef) {
                PathTypeResolver.DynamicSourceOutcome outcome =
                        PathTypeResolver.resolveDynamicSource(ctx, owner, ifld.rawIndex(), dynRef.path());
                if (outcome == PathTypeResolver.DynamicSourceOutcome.INVALID) {
                    ctx.report(
                            "S16",
                            targetType,
                            new DefMember.Field(f.identifier().value()),
                            CheckContext.joinPath(typePathPrefix, "fields." + ifld.rawIndex())
                    );
                }
            }
        }
    }

    /**
     * 检查全部类型校验及存活字段的字段校验（S11、S12、类型字面量 V3）。
     */
    static void checkAllChecks(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        Set<String> allFieldIds = new HashSet<>();
        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            allFieldIds.add(ifld.field().identifier().value());
        }

        List<CheckDef> typeChecks = owner.typeChecks();
        for (int ci = 0; ci < typeChecks.size(); ci++) {
            CheckEvalContext evalCtx = new CheckEvalContext(
                    allFieldIds,
                    null,
                    false,
                    targetType,
                    new DefMember.TypeCheck(ci + 1),
                    CheckContext.joinPath(typePathPrefix, "type_checks." + ci)
            );
            checkSingleCheck(ctx, owner, index, typeChecks.get(ci), evalCtx);
        }

        List<FieldDef> rawFields = owner.fields();
        for (MemberIndex.IndexedField ifld : index.firstFields()) {
            FieldDef f = ifld.field();
            int fi = ifld.rawIndex();
            String fid = f.identifier().value();

            Set<String> visibleIds = new HashSet<>();
            for (int k = 0; k <= fi; k++) {
                visibleIds.add(rawFields.get(k).identifier().value());
            }

            List<CheckDef> fieldChecks = f.fieldChecks();
            for (int ci = 0; ci < fieldChecks.size(); ci++) {
                CheckDef chk = fieldChecks.get(ci);
                CheckEvalContext evalCtx = new CheckEvalContext(
                        visibleIds,
                        fid,
                        chk.scope() == CheckScope.EACH,
                        targetType,
                        new DefMember.FieldCheck(fid, ci + 1),
                        CheckContext.joinPath(typePathPrefix, "fields." + fi + ".field_checks." + ci)
                );
                checkSingleCheck(ctx, owner, index, chk, evalCtx);
            }
        }
    }

    private static void checkSingleCheck(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            CheckDef chk,
            CheckEvalContext evalCtx
    ) {
        if (chk.form() == CheckForm.EXPRESSION) {
            ExprNode ast;
            try {
                ast = ExpressionParser.parse(chk.content());
            } catch (SyntaxException ex) {
                ctx.report("S12", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                return;
            }
            walkExpression(ctx, owner, index, ast, evalCtx);
        } else if (chk.form() == CheckForm.NATURAL) {
            Matcher matcher = StructureRuleChecker.BRACED_NAME_IN_TEXT.matcher(chk.content());
            while (matcher.find()) {
                String inner = matcher.group(1);
                if (!StructureRuleChecker.VALID_NAME_PATH.matcher(inner).matches()) {
                    ctx.report("S11", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                    continue;
                }
                List<String> segs = Arrays.asList(inner.split("\\."));
                Optional<OperandType> resolved = PathTypeResolver.resolveExprName(
                        ctx,
                        owner,
                        index,
                        segs,
                        evalCtx.visibleFieldIds(),
                        evalCtx.selfFieldId(),
                        evalCtx.perItemScope()
                );
                if (resolved.isEmpty()) {
                    ctx.report("S11", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                }
            }
            String rest = StructureRuleChecker.BRACED_NAME_IN_TEXT.matcher(chk.content()).replaceAll("");
            if (rest.indexOf('{') >= 0 || rest.indexOf('}') >= 0) {
                ctx.report("S11", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
            }
        }
    }

    private static void walkExpression(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            ExprNode node,
            CheckEvalContext evalCtx
    ) {
        switch (node) {
            case ExprNode.OrExpr orExpr -> {
                for (ExprNode sub : orExpr.operands()) {
                    walkExpression(ctx, owner, index, sub, evalCtx);
                }
            }
            case ExprNode.AndExpr andExpr -> {
                for (ExprNode sub : andExpr.operands()) {
                    walkExpression(ctx, owner, index, sub, evalCtx);
                }
            }
            case ExprNode.NotExpr notExpr -> walkExpression(ctx, owner, index, notExpr.operand(), evalCtx);
            case ExprNode.GroupExpr groupExpr -> walkExpression(ctx, owner, index, groupExpr.inner(), evalCtx);
            case ExprNode.EmptyCondition emptyCond -> {
                Optional<OperandType> opOpt = evalValueOperand(ctx, owner, index, emptyCond.operand(), evalCtx);
                if (opOpt.isPresent()) {
                    OperandType op = opOpt.get();
                    if (op != OperandType.IndeterminateOperand.INSTANCE && !op.canBeEmpty()) {
                        ctx.report("S12", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                    }
                }
            }
            case ExprNode.BinaryCondition bin -> {
                Optional<OperandType> leftOpt = evalValueOperand(ctx, owner, index, bin.left(), evalCtx);
                Optional<OperandType> rightOpt = evalValueOperand(ctx, owner, index, bin.right(), evalCtx);
                if (leftOpt.isPresent() && rightOpt.isPresent()) {
                    if (!isBinaryConditionCompatible(bin.op(), leftOpt.get(), rightOpt.get())) {
                        ctx.report("S12", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                    }
                }
            }
        }
    }

    private static Optional<OperandType> evalValueOperand(
            CheckContext ctx,
            CompositeTypeDef owner,
            MemberIndex index,
            ValueNode val,
            CheckEvalContext evalCtx
    ) {
        return switch (val) {
            case ValueNode.NameValue nv -> {
                Optional<OperandType> resolved = PathTypeResolver.resolveExprName(
                        ctx,
                        owner,
                        index,
                        nv.segments(),
                        evalCtx.visibleFieldIds(),
                        evalCtx.selfFieldId(),
                        evalCtx.perItemScope()
                );
                if (resolved.isEmpty()) {
                    ctx.report("S11", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                }
                yield resolved;
            }
            case ValueNode.TypeValue tv -> {
                if (ctx.resolveTypeRef(tv.type(), true) == ResolvedType.Indeterminate.INSTANCE) {
                    ctx.report("V3", evalCtx.targetType(), evalCtx.member(), evalCtx.checkPath());
                }
                yield Optional.of(new OperandType.TypeMetaOperand(false, false));
            }
            case ValueNode.LiteralNode lit -> {
                if (lit.kind() == LiteralKind.SET) {
                    LiteralValue.SetLiteral setLit = (LiteralValue.SetLiteral) lit.value();
                    ResolvedType.BuiltinValue elemBv =
                            PathTypeResolver.literalKindToResolvedType(setLit.elementKind());
                    yield Optional.of(new OperandType.SetLiteralOperand(elemBv.ref().name()));
                }
                ResolvedType.BuiltinValue bv = PathTypeResolver.literalKindToResolvedType(lit.kind());
                yield Optional.of(new OperandType.BuiltinValueOperand(bv.ref().name(), false, false));
            }
        };
    }

    private static boolean isBinaryConditionCompatible(
            SyntaxSymbols.BinaryOp op,
            OperandType left,
            OperandType right
    ) {
        if (left == OperandType.IndeterminateOperand.INSTANCE
                || right == OperandType.IndeterminateOperand.INSTANCE) {
            return true;
        }

        return switch (op) {
            case IN, NOT_IN -> {
                if (!isSingleValueOrComposite(left)) {
                    yield false;
                }
                if (right instanceof OperandType.SetLiteralOperand setOp) {
                    yield left instanceof OperandType.PendingValueOperand
                            || (left instanceof OperandType.BuiltinValueOperand bv
                                && bv.builtinName().equals(setOp.elementBuiltinName()));
                }
                if (right instanceof OperandType.TypeMetaOperand tm) {
                    yield !tm.isList();
                }
                if (right.isList()) {
                    yield isSameValueOrCompositeKind(left, right);
                }
                // 右侧为单个值：只能是时间段或单个取值待定的值（此时它只可能是时间段，v9.11 S12），左侧为时点或取值待定
                boolean rightCanBeTimeSpan = right instanceof OperandType.PendingValueOperand
                        || (right instanceof OperandType.BuiltinValueOperand rb
                            && "def/core/time_span".equals(rb.builtinName()));
                boolean leftCanBeTimePoint = left instanceof OperandType.PendingValueOperand
                        || (left instanceof OperandType.BuiltinValueOperand lb
                            && "def/core/time_point".equals(lb.builtinName()));
                yield rightCanBeTimeSpan && leftCanBeTimePoint;
            }
            case EQ, NE -> {
                if (left instanceof OperandType.TypeMetaOperand tl
                        && right instanceof OperandType.TypeMetaOperand tr) {
                    yield !tl.isList() && !tr.isList();
                }
                if (left instanceof OperandType.TypeMetaOperand
                        || right instanceof OperandType.TypeMetaOperand
                        || left instanceof OperandType.SetLiteralOperand
                        || right instanceof OperandType.SetLiteralOperand) {
                    yield false;
                }
                if (left.isList() != right.isList()) {
                    yield false;
                }
                yield isSameValueOrCompositeKind(left, right);
            }
            case GTE, LTE -> {
                if (!isSingleValueOrComposite(left) || !isSingleValueOrComposite(right)) {
                    yield false;
                }
                if (left instanceof OperandType.PendingValueOperand
                        || right instanceof OperandType.PendingValueOperand) {
                    yield isOrderedOrPending(left) && isOrderedOrPending(right);
                }
                yield left instanceof OperandType.BuiltinValueOperand lb
                        && right instanceof OperandType.BuiltinValueOperand rb
                        && lb.builtinName().equals(rb.builtinName())
                        && CheckContext.ORDERED_VALUE_TYPES.contains(lb.builtinName());
            }
        };
    }

    private static boolean isSingleValueOrComposite(OperandType op) {
        if (op.isList()) {
            return false;
        }
        return op instanceof OperandType.BuiltinValueOperand
                || op instanceof OperandType.PendingValueOperand
                || op instanceof OperandType.StaticCompositeOperand
                || op instanceof OperandType.DynamicCompositeOperand;
    }

    private static boolean isBuiltinValueOrPending(OperandType op) {
        return op instanceof OperandType.BuiltinValueOperand
                || op instanceof OperandType.PendingValueOperand;
    }

    private static boolean isOrderedOrPending(OperandType op) {
        if (op instanceof OperandType.PendingValueOperand) {
            return true;
        }
        return op instanceof OperandType.BuiltinValueOperand bv
                && CheckContext.ORDERED_VALUE_TYPES.contains(bv.builtinName());
    }

    private static boolean isSameValueOrCompositeKind(OperandType a, OperandType b) {
        if (a instanceof OperandType.PendingValueOperand || b instanceof OperandType.PendingValueOperand) {
            return isBuiltinValueOrPending(a) && isBuiltinValueOrPending(b);
        }
        if (a instanceof OperandType.BuiltinValueOperand ba && b instanceof OperandType.BuiltinValueOperand bb) {
            return ba.builtinName().equals(bb.builtinName());
        }
        if (a instanceof OperandType.StaticCompositeOperand sa && b instanceof OperandType.StaticCompositeOperand sb) {
            return sa.typeKey().equals(sb.typeKey());
        }
        if (a instanceof OperandType.DynamicCompositeOperand da
                && b instanceof OperandType.DynamicCompositeOperand db) {
            return da.canonicalKey().equals(db.canonicalKey());
        }
        return false;
    }
}
