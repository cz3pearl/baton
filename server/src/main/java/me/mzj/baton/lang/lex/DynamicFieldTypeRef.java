package me.mzj.baton.lang.lex;

import java.util.List;

/**
 * 类型位置上的动态类型引用：{字段路径}（规范二、3，三、1）。
 */
public record DynamicFieldTypeRef(List<String> path) implements TypeRef {

    public DynamicFieldTypeRef {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("动态类型字段路径不能为空");
        }
        for (String seg : path) {
            if (!LexChars.isIdentifier(seg)) {
                throw new IllegalArgumentException("动态类型字段路径段不合法: " + seg);
            }
        }
        path = List.copyOf(path);
    }

    @Override
    public String format() {
        return "{" + String.join(".", path) + "}";
    }
}
