package me.mzj.baton.lang.lex;

/**
 * 标识符（规范一、1，能力 lex.identifier）。
 */
public record Identifier(String value) {

    public Identifier {
        if (!LexChars.isIdentifier(value)) {
            throw new LexException(LexErrorCode.IDENTIFIER_INVALID, "非法标识符");
        }
    }

    public static Identifier parse(String input) {
        return new Identifier(input);
    }

    public String format() {
        return value;
    }
}
