package me.mzj.baton.lang.syntax;

import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

/**
 * 句法层唯一规范写法文本生成器（与解析器共用 {@link SyntaxSymbols}，叶结点复用 1.1 的 {@code format()}）。
 */
public final class SyntaxFormatter {

    private SyntaxFormatter() {
    }

    public static String formatValue(ValueNode node) {
        Objects.requireNonNull(node, "node");
        return switch (node) {
            case ValueNode.NameValue nv -> SyntaxSymbols.LBRACE
                    + String.join(SyntaxSymbols.DOT_STR, nv.segments())
                    + SyntaxSymbols.RBRACE;
            case ValueNode.TypeValue tv -> tv.type().format();
            case ValueNode.LiteralNode ln -> ln.value().format();
        };
    }

    public static String formatExpression(ExprNode expr) {
        Objects.requireNonNull(expr, "expr");
        return switch (expr) {
            case ExprNode.BinaryCondition bc -> formatValue(bc.left())
                    + SyntaxSymbols.SPACE_STR + bc.op().symbol()
                    + SyntaxSymbols.SPACE_STR + formatValue(bc.right());
            case ExprNode.EmptyCondition ec -> formatValue(ec.operand())
                    + SyntaxSymbols.SPACE_STR + ec.op().symbol();
            case ExprNode.NotExpr ne -> SyntaxSymbols.NOT_PREFIX + formatExpression(ne.operand());
            case ExprNode.AndExpr ae -> joinExpressions(ae.operands(), SyntaxSymbols.AND_SEP);
            case ExprNode.OrExpr oe -> joinExpressions(oe.operands(), SyntaxSymbols.OR_SEP);
            case ExprNode.GroupExpr ge -> SyntaxSymbols.LPAREN + formatExpression(ge.inner()) + SyntaxSymbols.RPAREN;
        };
    }

    public static String formatTemplate(Template template) {
        Objects.requireNonNull(template, "template");
        return formatTemplateParts(template.parts());
    }

    private static String joinExpressions(List<ExprNode> operands, String sep) {
        StringJoiner joiner = new StringJoiner(sep);
        for (ExprNode item : operands) {
            joiner.add(formatExpression(item));
        }
        return joiner.toString();
    }

    private static String formatTemplateParts(List<TemplatePart> parts) {
        StringBuilder sb = new StringBuilder();
        for (TemplatePart part : parts) {
            switch (part) {
                case TemplatePart.TextPart tp -> sb.append(tp.text());
                case TemplatePart.SlotPart sp -> sb.append(SyntaxSymbols.LBRACE)
                        .append(sp.field())
                        .append(SyntaxSymbols.RBRACE);
                case TemplatePart.FragmentPart fp -> sb.append(SyntaxSymbols.LBRACKET)
                        .append(formatTemplateParts(fp.fragment()))
                        .append(SyntaxSymbols.TEMPLATE_FRAGMENT_SEP)
                        .append(fp.empty())
                        .append(SyntaxSymbols.RBRACKET);
            }
        }
        return sb.toString();
    }
}
