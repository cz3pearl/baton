package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.Objects;

/**
 * 依据参数定义（交换格式第四、五节：参数类型只能是内置类型或静态类型，不能是动态类型）。
 */
public record ParamDef(
        Identifier identifier,
        String name,
        Quantity quantity,
        TypeRef type
) {

    public ParamDef {
        Objects.requireNonNull(identifier, "identifier");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(quantity, "quantity");
        Objects.requireNonNull(type, "type");
        if (type instanceof DynamicFieldTypeRef) {
            throw new IllegalArgumentException("参数的类型不能是动态类型: " + type.format());
        }
    }
}
