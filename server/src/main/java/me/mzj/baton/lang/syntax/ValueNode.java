package me.mzj.baton.lang.syntax;

import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.List;
import java.util.Objects;

/**
 * 值结点语法树（对应 docs/tests/README.md 第三节第 2 小节“值结点”）：
 * 名字（字段或 $参数 及路径）、类型字面量（静态或内置类型）、七类值字面量。
 */
public sealed interface ValueNode
        permits ValueNode.NameValue, ValueNode.TypeValue, ValueNode.LiteralNode {

    /**
     * 名字结点：{@code {"name": ["$project", "budget"]}}。
     */
    record NameValue(List<String> segments) implements ValueNode {
        public NameValue {
            Objects.requireNonNull(segments, "segments");
            if (segments.isEmpty()) {
                throw new IllegalArgumentException("NameValue.segments 不能为空");
            }
            segments = List.copyOf(segments);
        }
    }

    /**
     * 类型字面量结点：{@code {"type": <lex.type 的结果>}}（仅静态类型或内置类型）。
     */
    record TypeValue(TypeRef type) implements ValueNode {
        public TypeValue {
            Objects.requireNonNull(type, "type");
            if (type instanceof DynamicFieldTypeRef) {
                throw new IllegalArgumentException("类型字面量不能是动态类型路径: " + type.format());
            }
        }
    }

    /**
     * 字面量结点：{@code {"literal": "<种类>", "value": <lex.literal 的结果>}}。
     */
    record LiteralNode(LiteralKind kind, LiteralValue value) implements ValueNode {
        public LiteralNode {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(value, "value");
            if (value.kind() != kind) {
                throw new IllegalArgumentException("字面量种类不匹配: expected=" + kind + ", actual=" + value.kind());
            }
        }
    }
}
