package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 问题终局结局枚举（规范五、11，{@code docs/tests/README.md} 三、8）。
 */
public enum ProblemOutcome {
    RESOLVED_AUTO("RESOLVED_AUTO", "已解决（自动）"),
    RESOLVED_USER("RESOLVED_USER", "已解决（用户补充）"),
    MISSING_TEMP("MISSING_TEMP", "暂缺"),
    CONVERTED("CONVERTED", "已转为其他问题"),
    HANDED_TO_DESIGN("HANDED_TO_DESIGN", "已交给设计"),
    EXECUTION_NOT_STARTED("EXECUTION_NOT_STARTED", "执行未开始");

    private final String code;
    private final String label;

    ProblemOutcome(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ProblemOutcome fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题结局码不能为空");
        }
        for (ProblemOutcome item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题结局码: " + code);
    }

    public static Optional<ProblemOutcome> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemOutcome item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
