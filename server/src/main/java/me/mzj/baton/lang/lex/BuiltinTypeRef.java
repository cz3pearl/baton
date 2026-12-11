package me.mzj.baton.lang.lex;

/**
 * 内置类型名：def/core/ 加一段标识符，不带版本（规范一、2，二、2，七 V10）。
 */
public record BuiltinTypeRef(String name) implements TypeRef, DefTargetType {

    public BuiltinTypeRef {
        if (name == null || !name.startsWith("def/core/")) {
            throw new IllegalArgumentException("内置类型名须以 def/core/ 开头: " + name);
        }
        String tail = name.substring("def/core/".length());
        if (!LexChars.isIdentifier(tail)) {
            throw new IllegalArgumentException("非法的内置类型名: " + name);
        }
    }

    @Override
    public String format() {
        return name;
    }
}
