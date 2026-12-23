package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * {@code prob.resolve} 的 6 种流转动作枚举（规范五、11，五、16，{@code docs/tests/README.md} 三、8）。
 */
public enum ProblemResolveAction {
    HAND_TO_USER("交给用户"),
    HAND_TO_DESIGN("交给设计"),
    RESOLVE_AUTO("自动解决"),
    RESOLVE_USER("用户补充解决"),
    MARK_MISSING_TEMP("记为暂缺"),
    CONVERT_TO_OTHER("转为其他问题");

    private final String label;

    ProblemResolveAction(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static Optional<ProblemResolveAction> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemResolveAction item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
