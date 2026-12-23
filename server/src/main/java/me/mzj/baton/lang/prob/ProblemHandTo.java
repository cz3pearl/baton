package me.mzj.baton.lang.prob;

import java.util.Optional;

/**
 * 问题交出去向枚举（规范五、11，{@code docs/tests/README.md} 三、8）。
 */
public enum ProblemHandTo {
    USER("USER", "用户"),
    DESIGN("DESIGN", "设计"),
    UPSTREAM("UPSTREAM", "前一环节");

    private final String code;
    private final String label;

    ProblemHandTo(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ProblemHandTo fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("问题交出去向码不能为空");
        }
        for (ProblemHandTo item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的问题交出去向码: " + code);
    }

    public static Optional<ProblemHandTo> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ProblemHandTo item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
