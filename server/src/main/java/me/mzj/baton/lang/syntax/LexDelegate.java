package me.mzj.baton.lang.syntax;

import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.lex.TypeRef;

/**
 * 句法解析对下层词法（及子句法能力）的调用委托接口。
 * <ul>
 *   <li>{@link #DIRECT} 直接调用 {@code me.mzj.baton.lang.lex}，不经过 JSON，供纯 Java 代码直接调用；</li>
 *   <li>适配层可传入包装 {@code CallContext} 的实现，使同一份句法解析代码在验证台中记录真实的下层调用链。</li>
 * </ul>
 */
public interface LexDelegate {

    Identifier parseIdentifier(String text);

    TypeRef parseTypeRef(String text);

    LiteralValue parseLiteral(LiteralKind kind, String text);

    default ValueNode parseArgValue(String text) {
        return ValueParser.parseArgValue(text, this);
    }

    default Template parseTemplate(String sentence) {
        return TemplateParser.parse(sentence, this);
    }

    LexDelegate DIRECT = new LexDelegate() {
        @Override
        public Identifier parseIdentifier(String text) {
            return Identifier.parse(text);
        }

        @Override
        public TypeRef parseTypeRef(String text) {
            return TypeRef.parse(text);
        }

        @Override
        public LiteralValue parseLiteral(LiteralKind kind, String text) {
            return Literals.parse(kind, text);
        }
    };
}
