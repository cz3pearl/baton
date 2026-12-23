package me.mzj.baton.lang.eval;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 求值期不可变运行时值与运行时类型信息代数结构（计划 4.3）。
 */
public sealed interface RuntimeValue
        permits RuntimeValue.EmptySingle,
                RuntimeValue.ScalarValue,
                RuntimeValue.TypeValue,
                RuntimeValue.CompositeValue,
                RuntimeValue.ListValue,
                RuntimeValue.RefValue,
                RuntimeValue.SetValue {

    /**
     * 单个值或列表元素的运行时类型描述（供第 3.2 步运行时“取值待定”相容性与 {@code 属于 {类型}} 判定）。
     */
    sealed interface RuntimeTypeInfo
            permits RuntimeTypeInfo.ValueInfo,
                    RuntimeTypeInfo.TypeMetaInfo,
                    RuntimeTypeInfo.CompositeInfo,
                    RuntimeTypeInfo.UninstantiatedPendingInfo {

        record ValueInfo(String base, String dynId, List<String> orderedOptions) implements RuntimeTypeInfo {
            public ValueInfo {
                Objects.requireNonNull(base, "base");
                orderedOptions = orderedOptions == null ? null : List.copyOf(orderedOptions);
            }
        }

        enum TypeMetaInfo implements RuntimeTypeInfo {
            INSTANCE
        }

        record CompositeInfo(String compositeTypeIdentity) implements RuntimeTypeInfo {
            public CompositeInfo {
                Objects.requireNonNull(compositeTypeIdentity, "compositeTypeIdentity");
            }
        }

        /**
         * 路径途中经过空可选复合实例或空可选引用、且终点字段声明为动态值类型列表 {@code {path}} 时的未实例化元素类型。
         */
        enum UninstantiatedPendingInfo implements RuntimeTypeInfo {
            INSTANCE
        }
    }

    /**
     * 没有值的单个值（没有值的可选字段、可选参数，或经过空可选复合实例且终点不是列表的路径）。
     */
    enum EmptySingle implements RuntimeValue {
        INSTANCE
    }

    /**
     * 6 种内置值类型或动态值类型的单值（{@code value} 为统一表示法字符串，普通文本不含外层表达式英文双引号）。
     */
    record ScalarValue(RuntimeTypeInfo.ValueInfo typeInfo, String value) implements RuntimeValue {
        public ScalarValue {
            Objects.requireNonNull(typeInfo, "typeInfo");
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * 类型本身的值（来自表达式类型字面量、{@code def/core/type_ref} 字段或定义字段）。
     */
    record TypeValue(
            String typeIdentity,
            boolean definitionField,
            String definitionTypeName,
            Map<String, RuntimeValue> fields
    ) implements RuntimeValue {
        public TypeValue {
            Objects.requireNonNull(typeIdentity, "typeIdentity");
            fields = fields == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
    }

    /**
     * 静态复合类型、内置定义部件复合类型或动态复合类型的实例值。
     */
    record CompositeValue(
            RuntimeTypeInfo.CompositeInfo typeInfo,
            Map<String, RuntimeValue> fields
    ) implements RuntimeValue {
        public CompositeValue {
            Objects.requireNonNull(typeInfo, "typeInfo");
            Objects.requireNonNull(fields, "fields");
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
    }

    /**
     * 列表值（0 项空列表 {@code items.isEmpty()} 不是 {@link EmptySingle}，按空列表正常计算）。
     */
    record ListValue(
            RuntimeTypeInfo elementTypeInfo,
            String declaredElementType,
            List<RuntimeValue> items
    ) implements RuntimeValue {
        public ListValue {
            Objects.requireNonNull(elementTypeInfo, "elementTypeInfo");
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * 引用单值（可嵌套形成链式引用，{@code targetId} 为直接指向的目标项标识）。
     */
    record RefValue(String targetId, RuntimeValue target) implements RuntimeValue {
        public RefValue {
            Objects.requireNonNull(targetId, "targetId");
            Objects.requireNonNull(target, "target");
        }
    }

    /**
     * 表达式中的集合字面量运行时值。
     */
    record SetValue(String base, List<String> elements) implements RuntimeValue {
        public SetValue {
            Objects.requireNonNull(base, "base");
            elements = elements == null ? List.of() : List.copyOf(elements);
        }
    }
}
