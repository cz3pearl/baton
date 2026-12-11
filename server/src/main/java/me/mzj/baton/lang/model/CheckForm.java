package me.mzj.baton.lang.model;

import java.util.Optional;

/**
 * 校验的写法（自然语言 / 表达式 / 内置）。
 */
public enum CheckForm {
    NATURAL("自然语言"),
    EXPRESSION("表达式"),
    BUILTIN("内置");

    private final String label;

    CheckForm(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static Optional<CheckForm> fromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (CheckForm form : values()) {
            if (form.label.equals(label)) {
                return Optional.of(form);
            }
        }
        return Optional.empty();
    }
}
