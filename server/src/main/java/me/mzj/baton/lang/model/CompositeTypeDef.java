package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicIdentityTypeRef;

import java.util.List;
import java.util.Objects;

/**
 * 复合类型定义（交换格式第四节与规范附录 A def/core/composite_type_def）。
 * <ul>
 *   <li>静态/内置交换格式条目中 {@code identifier} 必填（内置包为 {@code BuiltinTypeRef}，设计包为无版本 {@code StaticTypeRef}）；</li>
 *   <li>动态复合类型定义数据没有全名标识符和版本，{@code identifier} 允许为 {@code null}，供静态检查器直接检查定义数据。</li>
 * </ul>
 */
public record CompositeTypeDef(
        DefTargetType identifier,
        String name,
        String description,
        List<ParamDef> params,
        String sentence,
        List<FieldDef> fields,
        List<CheckDef> typeChecks
) {

    public CompositeTypeDef {
        if (identifier instanceof DynamicIdentityTypeRef) {
            throw new IllegalArgumentException("复合类型定义条目的 identifier 不能为 dyn/ 动态身份: " + identifier.format());
        }
        Objects.requireNonNull(name, "name");
        params = params == null ? List.of() : List.copyOf(params);
        Objects.requireNonNull(sentence, "sentence");
        if (fields == null || fields.isEmpty()) {
            throw new IllegalArgumentException("复合类型至少包含一个字段");
        }
        fields = List.copyOf(fields);
        typeChecks = typeChecks == null ? List.of() : List.copyOf(typeChecks);
    }
}
