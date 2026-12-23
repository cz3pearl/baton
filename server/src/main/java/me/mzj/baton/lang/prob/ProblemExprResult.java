package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 系统计算判断下的 4 种表达式计算结果枚举（规范五、6，五、11）。
 */
public enum ProblemExprResult {
    FALSE("不成立"),
    UNCLEAR("不清楚"),
    FALSE_DUE_TO_EMPTY("因空不成立"),
    TYPE_INCOMPATIBLE("类型不相容");

    private final String label;

    ProblemExprResult(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static ProblemExprResult fromLabel(String label) {
        return tryFromLabel(label)
                .orElseThrow(() -> new IllegalArgumentException("未知的系统表达式计算结果: " + label));
    }

    public static Optional<ProblemExprResult> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemExprResult item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
