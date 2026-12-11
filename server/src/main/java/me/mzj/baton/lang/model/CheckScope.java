package me.mzj.baton.lang.model;

import java.util.Optional;

/**
 * 校验的作用对象（本身 / 每项 / 整体）。
 */
public enum CheckScope {
    SELF("本身"),
    EACH("每项"),
    WHOLE("整体");

    private final String label;

    CheckScope(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static Optional<CheckScope> fromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (CheckScope scope : values()) {
            if (scope.label.equals(label)) {
                return Optional.of(scope);
            }
        }
        return Optional.empty();
    }
}
