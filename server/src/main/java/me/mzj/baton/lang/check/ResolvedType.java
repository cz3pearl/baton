package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;

import java.util.List;
import java.util.Objects;

/**
 * 检查器内统一的类型解析与“类型无法确定”代数表示（对应 docs/tests/README.md 第三节第 4 小节“类型无法确定”）。
 */
sealed interface ResolvedType
        permits ResolvedType.BuiltinValue,
                ResolvedType.TypeMeta,
                ResolvedType.DefDataComposite,
                ResolvedType.StaticComposite,
                ResolvedType.DynamicComposite,
                ResolvedType.PendingDynamicValue,
                ResolvedType.UnresolvedDynamic,
                ResolvedType.Indeterminate {

    /**
     * 静态复合类型的身份键（区分内置复合、草稿、特定版本的已定稿类型）。
     */
    record TypeKey(String kind, String fullName, Integer version) {
        public TypeKey {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(fullName, "fullName");
        }
    }

    /**
     * 六种内置基础值类型（text、number、time_point、time_span、relative_time、boolean）。
     */
    record BuiltinValue(BuiltinTypeRef ref) implements ResolvedType {
        public BuiltinValue {
            Objects.requireNonNull(ref, "ref");
        }
    }

    /**
     * 值本身是“类型”（def/core/type_ref，或路径终点直接指向定义字段）。
     */
    enum TypeMeta implements ResolvedType {
        INSTANCE
    }

    /**
     * 定义类型（def/core/value_type_def 或 def/core/composite_type_def）：
     * 作为路径终点时指它定义的类型；沿路径继续取子字段时按内置复合定义解析下层字段。
     */
    record DefDataComposite(BuiltinTypeRef ref, CompositeTypeDef builtinDef) implements ResolvedType {
        public DefDataComposite {
            Objects.requireNonNull(ref, "ref");
            Objects.requireNonNull(builtinDef, "builtinDef");
        }
    }

    /**
     * 已解析的静态或内置复合类型（草稿、已定稿版本、内置定义部件复合类型）。
     */
    record StaticComposite(TypeKey key, CompositeTypeDef definition, boolean isDraft) implements ResolvedType {
        public StaticComposite {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(definition, "definition");
        }
    }

    /**
     * 来源合法且指向 def/core/composite_type_def 的动态复合类型。
     */
    record DynamicComposite(List<String> canonicalKey) implements ResolvedType {
        public DynamicComposite {
            canonicalKey = List.copyOf(canonicalKey);
        }
    }

    /**
     * 来源合法且指向 def/core/value_type_def 的动态值类型（取值待定），或内置定义结构中的动态子字段。
     */
    record PendingDynamicValue(List<String> canonicalKey) implements ResolvedType {
        public PendingDynamicValue {
            canonicalKey = canonicalKey == null ? List.of() : List.copyOf(canonicalKey);
        }
    }

    /**
     * 本身明确是动态类型（或合乎 S9 地引用动态类型列表），但来源路径经过了 {@link Indeterminate} 成员或违反了 S16，
     * 因而无法区分是动态值类型还是动态复合类型：
     * 作为终点时抑制 S12 与该字段自身的 S7；作为传入值或继续取子字段时仍按动态类型照报 S8、S11、S16。
     */
    enum UnresolvedDynamic implements ResolvedType {
        INSTANCE
    }

    /**
     * 严格统一的“类型无法确定”概念：
     * 类型违反 V3 或 S19（type_ref / 组件类型）的字段与参数、引用目标违反 S9 的引用字段、
     * 引用链追到底的基础列表违反 V3 / S19 的引用字段，以及合法向下步进穿过这些成员后的路径结果。
     */
    enum Indeterminate implements ResolvedType {
        INSTANCE
    }
}
