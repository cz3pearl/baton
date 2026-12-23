package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 问题发现于类别枚举（规范五、11）。
 */
public enum ProblemFoundAtKind {
    CHECK("CHECK", "校验"),
    VERIFICATION("VERIFICATION", "核验");

    private final String code;
    private final String label;

    ProblemFoundAtKind(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ProblemFoundAtKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题发现于类别码不能为空");
        }
        for (ProblemFoundAtKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题发现于类别码: " + code);
    }

    public static Optional<ProblemFoundAtKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemFoundAtKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
