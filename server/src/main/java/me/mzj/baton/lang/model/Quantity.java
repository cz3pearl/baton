package me.mzj.baton.lang.model;

import java.util.Optional;

/**
 * 参数与字段的数量（必填 / 可选 / 列表）。
 */
public enum Quantity {
    REQUIRED("必填"),
    OPTIONAL("可选"),
    LIST("列表");

    private final String label;

    Quantity(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static Optional<Quantity> fromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (Quantity q : values()) {
            if (q.label.equals(label)) {
                return Optional.of(q);
            }
        }
        return Optional.empty();
    }
}
