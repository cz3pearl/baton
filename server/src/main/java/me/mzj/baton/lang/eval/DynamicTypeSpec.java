package me.mzj.baton.lang.eval;

import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;

import java.util.List;
import java.util.Objects;

/**
 * 求值环境中运行时动态类型（{@code dyn/…}）的规格描述（区分动态值类型与动态复合类型）。
 */
public sealed interface DynamicTypeSpec
        permits DynamicTypeSpec.ValueTypeSpec, DynamicTypeSpec.CompositeTypeSpec {

    record ValueTypeSpec(
            String base,
            List<String> options,
            boolean optionsOrdered,
            String minValue,
            String maxValue
    ) implements DynamicTypeSpec {
        public ValueTypeSpec {
            Objects.requireNonNull(base, "base");
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    record DynamicFieldSpec(
            String identifier,
            Quantity quantity,
            String type,
            RefTarget refTarget
    ) {
        public DynamicFieldSpec {
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(quantity, "quantity");
            if ((type != null) == (refTarget != null)) {
                throw new IllegalArgumentException(
                        "动态复合字段必须且只能指定 type 或 refTarget 之一: " + identifier
                );
            }
        }
    }

    record CompositeTypeSpec(List<DynamicFieldSpec> fields) implements DynamicTypeSpec {
        public CompositeTypeSpec {
            Objects.requireNonNull(fields, "fields");
            if (fields.isEmpty()) {
                throw new IllegalArgumentException("动态复合类型至少包含一个字段");
            }
            fields = List.copyOf(fields);
        }
    }
}
