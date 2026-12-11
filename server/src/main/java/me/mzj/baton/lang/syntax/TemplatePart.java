package me.mzj.baton.lang.syntax;

import java.util.List;
import java.util.Objects;

/**
 * 定义句分段元素（对应 docs/tests/README.md 第三节第 2 小节 {@code syntax.template} 的三种元素）。
 */
public sealed interface TemplatePart
        permits TemplatePart.TextPart, TemplatePart.SlotPart, TemplatePart.FragmentPart {

    /**
     * 普通文字：{@code {"text": "..."}}。
     */
    record TextPart(String text) implements TemplatePart {
        public TextPart {
            Objects.requireNonNull(text, "text");
            if (text.isEmpty()) {
                throw new IllegalArgumentException("TextPart.text 不能为空");
            }
        }
    }

    /**
     * 字段槽位：{@code {"slot": "字段标识符"}}。
     */
    record SlotPart(String field) implements TemplatePart {
        public SlotPart {
            Objects.requireNonNull(field, "field");
            if (field.isEmpty()) {
                throw new IllegalArgumentException("SlotPart.field 不能为空");
            }
        }
    }

    /**
     * 可选片段：{@code {"fragment": [...], "empty": "为空时的写法"}}。
     */
    record FragmentPart(List<TemplatePart> fragment, String empty) implements TemplatePart {
        public FragmentPart {
            Objects.requireNonNull(fragment, "fragment");
            Objects.requireNonNull(empty, "empty");
            if (fragment.isEmpty()) {
                throw new IllegalArgumentException("FragmentPart.fragment 不能为空");
            }
            if (empty.isEmpty()) {
                throw new IllegalArgumentException("FragmentPart.empty 不能为空");
            }
            boolean hasSlot = false;
            for (TemplatePart p : fragment) {
                if (p instanceof FragmentPart) {
                    throw new IllegalArgumentException("FragmentPart 不能嵌套 FragmentPart");
                }
                if (p instanceof SlotPart) {
                    hasSlot = true;
                }
            }
            if (!hasSlot) {
                throw new IllegalArgumentException("FragmentPart.fragment 必须至少包含一个槽位");
            }
            fragment = List.copyOf(fragment);
        }
    }
}
