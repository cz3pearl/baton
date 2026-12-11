package me.mzj.baton.lang.syntax;

import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LexException;

import java.util.Objects;

/**
 * 字段校验简写展开（规范三、1，能力 {@code syntax.expand_shorthand}）：
 * 将字段标识符与 {@code "<二元运算> <值>"} 展开为 {@code "{<字段>} <二元运算> <值>"}。
 */
public final class ShorthandExpander {

    private ShorthandExpander() {
    }

    public static String expand(String field, String text) {
        return expand(field, text, LexDelegate.DIRECT);
    }

    public static String expand(String field, String text, LexDelegate lex) {
        Objects.requireNonNull(lex, "lex");
        if (field == null || text == null) {
            throw new SyntaxException(SyntaxErrorCode.SHORTHAND_INVALID, "简写输入不能为空");
        }
        Identifier fieldId;
        try {
            fieldId = lex.parseIdentifier(field);
        } catch (LexException ex) {
            throw new SyntaxException(SyntaxErrorCode.SHORTHAND_INVALID, "简写字段名不是合法标识符: " + field, ex);
        }

        for (SyntaxSymbols.BinaryOp op : SyntaxSymbols.BinaryOp.values()) {
            String prefix = op.symbol() + SyntaxSymbols.SPACE_STR;
            if (text.startsWith(prefix)) {
                String rhs = text.substring(prefix.length());
                ValueNode value;
                try {
                    value = lex.parseArgValue(rhs);
                } catch (SyntaxException ex) {
                    throw new SyntaxException(SyntaxErrorCode.SHORTHAND_INVALID, "简写中的值不合法: " + rhs, ex);
                }
                return SyntaxSymbols.LBRACE + fieldId.value() + SyntaxSymbols.RBRACE
                        + SyntaxSymbols.SPACE_STR + op.symbol()
                        + SyntaxSymbols.SPACE_STR + SyntaxFormatter.formatValue(value);
            }
        }
        throw new SyntaxException(SyntaxErrorCode.SHORTHAND_INVALID, "简写必须以六种二元运算加单个空格开头: " + text);
    }
}
