package me.mzj.baton.lang.model;

import java.util.Optional;

/**
 * 交换格式外层 package 的种类（交换格式第三节）。
 */
public enum PackageKind {
    DESIGN("设计"),
    BUILTIN("内置");

    private final String label;

    PackageKind(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static Optional<PackageKind> fromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (PackageKind kind : values()) {
            if (kind.label.equals(label)) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }
}
