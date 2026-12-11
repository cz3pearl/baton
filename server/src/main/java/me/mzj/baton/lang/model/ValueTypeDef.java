package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.TypeRef;

import java.util.List;
import java.util.Objects;

/**
 * 值类型定义的内存模型（对应规范附录 A def/core/value_type_def，各候选值与上下界先存原文字符串）。
 */
public record ValueTypeDef(
        String readableName,
        String description,
        TypeRef base,
        List<String> options,
        boolean optionsOrdered,
        String minValue,
        String maxValue
) {

    public ValueTypeDef {
        Objects.requireNonNull(base, "base");
        options = options == null ? List.of() : List.copyOf(options);
    }
}
