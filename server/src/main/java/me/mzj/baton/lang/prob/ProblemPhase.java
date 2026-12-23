package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 问题所属阶段枚举（规范五、11）。
 */
public enum ProblemPhase {
    FILLING("FILLING", "填写"),
    LINK("LINK", "链接");

    private final String code;
    private final String label;

    ProblemPhase(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ProblemPhase fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题阶段码不能为空");
        }
        for (ProblemPhase item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题阶段码: " + code);
    }

    public static Optional<ProblemPhase> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemPhase item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
