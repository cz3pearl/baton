package me.mzj.baton.lang.library;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.SyntaxFormatter;
import me.mzj.baton.lang.syntax.ValueNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * V2 版本锁定与替换纯函数（不连数据库，计划 2.4 定稿锁定与 2.5 级联替换共用）：
 * <ul>
 *   <li>替换范围：参数类型、字段类型、类型校验与字段校验表达式句法树中的类型字面量；</li>
 *   <li>不变范围：文本字面量引号内的文字、自然语言校验、内置校验代码名、字段传参原文；</li>
 *   <li>表达式句法树遍历对 {@link ExprNode}、{@link ValueNode}、{@link TypeRef} 均不写 {@code default} 分支，
 *       由编译器穷尽检查；改写后经唯一规范写法生成器 {@link SyntaxFormatter#formatExpression} 写出，其余字符逐字不变。</li>
 * </ul>
 */
public final class VersionLocker {

    private VersionLocker() {
    }

    /**
     * 按 {@code versionMap}（键为原类型引用规范写法，如 2.4 的 {@code "def/a/low"} 或 2.5 的 {@code "def/a/low@1"}；
     * 值为新版本号）替换条目中的静态类型引用，返回锁定后的新条目。
     */
    public static CompositeTypeDef lockVersions(CompositeTypeDef entry, Map<String, Integer> versionMap) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(versionMap, "versionMap");
        if (versionMap.isEmpty()) {
            return entry;
        }

        List<ParamDef> params = new ArrayList<>(entry.params().size());
        for (ParamDef p : entry.params()) {
            TypeRef lockedType = rewriteTypeRef(p.type(), versionMap);
            params.add(lockedType == p.type() ? p : new ParamDef(p.identifier(), p.name(), p.quantity(), lockedType));
        }

        List<FieldDef> fields = new ArrayList<>(entry.fields().size());
        for (FieldDef f : entry.fields()) {
            TypeRef lockedType = f.type() == null ? null : rewriteTypeRef(f.type(), versionMap);
            List<CheckDef> lockedFieldChecks = rewriteChecks(f.fieldChecks(), versionMap);
            if (lockedType == f.type() && lockedFieldChecks == f.fieldChecks()) {
                fields.add(f);
            } else {
                fields.add(new FieldDef(
                        f.identifier(),
                        f.name(),
                        f.quantity(),
                        f.listSpec(),
                        lockedType,
                        f.refTarget(),
                        f.arguments(),
                        f.description(),
                        lockedFieldChecks
                ));
            }
        }

        List<CheckDef> lockedTypeChecks = rewriteChecks(entry.typeChecks(), versionMap);
        return new CompositeTypeDef(
                entry.identifier(),
                entry.name(),
                entry.description(),
                params,
                entry.sentence(),
                fields,
                lockedTypeChecks
        );
    }

    /**
     * 按表达式句法树替换其中的静态类型字面量版本号；未命中或句法不合法时原样返回输入字符串。
     */
    public static String rewriteExpressionTypeLiterals(String exprText, Map<String, Integer> versionMap) {
        Objects.requireNonNull(exprText, "exprText");
        Objects.requireNonNull(versionMap, "versionMap");
        if (versionMap.isEmpty()) {
            return exprText;
        }
        ExprNode ast;
        try {
            ast = ExpressionParser.parse(exprText);
        } catch (SyntaxException ex) {
            return exprText;
        }
        boolean[] changed = {false};
        ExprNode rewritten = rewriteExprNode(ast, versionMap, changed);
        return changed[0] ? SyntaxFormatter.formatExpression(rewritten) : exprText;
    }

    private static List<CheckDef> rewriteChecks(List<CheckDef> checks, Map<String, Integer> versionMap) {
        if (checks.isEmpty()) {
            return checks;
        }
        boolean anyChanged = false;
        List<CheckDef> out = new ArrayList<>(checks.size());
        for (CheckDef chk : checks) {
            CheckDef rewritten = switch (chk.form()) {
                case NATURAL, BUILTIN -> chk;
                case EXPRESSION -> {
                    String locked = rewriteExpressionTypeLiterals(chk.content(), versionMap);
                    yield locked.equals(chk.content()) ? chk : new CheckDef(chk.scope(), chk.form(), locked);
                }
            };
            if (rewritten != chk) {
                anyChanged = true;
            }
            out.add(rewritten);
        }
        return anyChanged ? List.copyOf(out) : checks;
    }

    private static ExprNode rewriteExprNode(
            ExprNode node,
            Map<String, Integer> versionMap,
            boolean[] changed
    ) {
        return switch (node) {
            case ExprNode.BinaryCondition bc -> {
                ValueNode left = rewriteValueNode(bc.left(), versionMap, changed);
                ValueNode right = rewriteValueNode(bc.right(), versionMap, changed);
                yield (left == bc.left() && right == bc.right())
                        ? bc
                        : new ExprNode.BinaryCondition(bc.op(), left, right);
            }
            case ExprNode.EmptyCondition ec -> ec;
            case ExprNode.NotExpr ne -> {
                ExprNode operand = rewriteExprNode(ne.operand(), versionMap, changed);
                yield operand == ne.operand() ? ne : new ExprNode.NotExpr(operand);
            }
            case ExprNode.GroupExpr ge -> {
                ExprNode inner = rewriteExprNode(ge.inner(), versionMap, changed);
                yield inner == ge.inner() ? ge : new ExprNode.GroupExpr(inner);
            }
            case ExprNode.AndExpr ae -> {
                List<ExprNode> ops = rewriteExprList(ae.operands(), versionMap, changed);
                yield ops == null ? ae : new ExprNode.AndExpr(ops);
            }
            case ExprNode.OrExpr oe -> {
                List<ExprNode> ops = rewriteExprList(oe.operands(), versionMap, changed);
                yield ops == null ? oe : new ExprNode.OrExpr(ops);
            }
        };
    }

    private static List<ExprNode> rewriteExprList(
            List<ExprNode> operands,
            Map<String, Integer> versionMap,
            boolean[] changed
    ) {
        boolean listChanged = false;
        List<ExprNode> out = new ArrayList<>(operands.size());
        for (ExprNode item : operands) {
            ExprNode rewritten = rewriteExprNode(item, versionMap, changed);
            if (rewritten != item) {
                listChanged = true;
            }
            out.add(rewritten);
        }
        return listChanged ? out : null;
    }

    private static ValueNode rewriteValueNode(
            ValueNode value,
            Map<String, Integer> versionMap,
            boolean[] changed
    ) {
        return switch (value) {
            case ValueNode.NameValue nv -> nv;
            case ValueNode.LiteralNode ln -> ln;
            case ValueNode.TypeValue tv -> {
                TypeRef locked = rewriteTypeRef(tv.type(), versionMap);
                if (locked != tv.type()) {
                    changed[0] = true;
                    yield new ValueNode.TypeValue(locked);
                }
                yield tv;
            }
        };
    }

    private static TypeRef rewriteTypeRef(TypeRef ref, Map<String, Integer> versionMap) {
        return switch (ref) {
            case BuiltinTypeRef b -> b;
            case DynamicFieldTypeRef d -> d;
            case StaticTypeRef s -> {
                Integer ver = versionMap.get(s.format());
                if (ver == null || Objects.equals(s.version(), ver)) {
                    yield s;
                }
                yield new StaticTypeRef(s.name(), ver);
            }
        };
    }
}
