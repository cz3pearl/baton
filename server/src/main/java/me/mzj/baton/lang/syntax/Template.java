package me.mzj.baton.lang.syntax;

import java.util.List;
import java.util.Objects;

/**
 * 解析后的定义句语法树（对应 {@code syntax.template} 的 {@code {"parts": [...]}}）。
 */
public record Template(List<TemplatePart> parts) {

    public Template {
        Objects.requireNonNull(parts, "parts");
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Template.parts 不能为空");
        }
        parts = List.copyOf(parts);
    }
}
