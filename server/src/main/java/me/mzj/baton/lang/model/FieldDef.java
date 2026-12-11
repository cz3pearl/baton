package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.List;
import java.util.Objects;

/**
 * 字段定义（交换格式第四节）。
 */
public record FieldDef(
        Identifier identifier,
        String name,
        Quantity quantity,
        ListSpec listSpec,
        TypeRef type,
        RefTarget refTarget,
        List<ArgumentDef> arguments,
        String description,
        List<CheckDef> fieldChecks
) {

    public FieldDef {
        Objects.requireNonNull(identifier, "identifier");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(quantity, "quantity");
        if ((quantity == Quantity.LIST) != (listSpec != null)) {
            throw new IllegalArgumentException("仅列表字段可且必须携带 listSpec: " + identifier.format());
        }
        if ((type != null) == (refTarget != null)) {
            throw new IllegalArgumentException("字段必须且只能指定 type 或 refTarget 之一: " + identifier.format());
        }
        arguments = arguments == null ? List.of() : List.copyOf(arguments);
        fieldChecks = fieldChecks == null ? List.of() : List.copyOf(fieldChecks);
    }
}
