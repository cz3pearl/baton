package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 问题位置类别枚举（规范一、3，五、11）。
 */
public enum ProblemPositionKind {
    INSTANCE("INSTANCE", "实例位置"),
    DEF("DEF", "定义位置");

    private final String code;
    private final String label;

    ProblemPositionKind(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ProblemPositionKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题位置类别码不能为空");
        }
        for (ProblemPositionKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题位置类别码: " + code);
    }

    public static Optional<ProblemPositionKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemPositionKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
