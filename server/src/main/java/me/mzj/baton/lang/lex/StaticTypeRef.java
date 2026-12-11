package me.mzj.baton.lang.lex;

/**
 * 静态类型名：def/命名空间/.../类型名，可选附带正整数版本号（无版本表示同一设计内的草稿）。
 */
public record StaticTypeRef(String name, Integer version) implements TypeRef, DefTargetType {

    public StaticTypeRef {
        if (name == null || !name.startsWith("def/") || name.startsWith("def/core/")) {
            throw new IllegalArgumentException("非法的静态类型名: " + name);
        }
        String[] segs = name.substring(4).split("/", -1);
        if (segs.length < 2) {
            throw new IllegalArgumentException("静态类型名至少有一级命名空间: " + name);
        }
        for (String seg : segs) {
            if (!LexChars.isIdentifier(seg)) {
                throw new IllegalArgumentException("静态类型名含非法段: " + name);
            }
        }
        if (version != null && version < 1) {
            throw new IllegalArgumentException("静态类型版本号必须 >= 1: " + version);
        }
    }

    @Override
    public String format() {
        return version == null ? name : name + "@" + version;
    }
}
