package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.BuiltinTypeRef;

import java.util.Objects;

/**
 * 内置包外层 value_types 中的基础值类型条目（交换格式第六节）。
 */
public record ValueTypeEntry(BuiltinTypeRef identifier, String name, String description) {

    public ValueTypeEntry {
        Objects.requireNonNull(identifier, "identifier");
        Objects.requireNonNull(name, "name");
    }
}
