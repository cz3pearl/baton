package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 问题判断来源类别枚举（规范五、11）。
 */
public enum ProblemJudgmentKind {
    SYSTEM_EXPR("SYSTEM_EXPR", "系统计算"),
    AI_OR_MECHANICAL("AI_OR_MECHANICAL", "判断");

    private final String code;
    private final String label;

    ProblemJudgmentKind(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ProblemJudgmentKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题判断来源码不能为空");
        }
        for (ProblemJudgmentKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题判断来源码: " + code);
    }

    public static Optional<ProblemJudgmentKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemJudgmentKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
