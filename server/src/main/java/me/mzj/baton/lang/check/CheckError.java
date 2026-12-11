package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefPosition;

import java.util.Objects;

/**
 * 单条静态检查报错：携带规则编号、定义位置，以及该违规成员在输入定义中的精确下标路径（供验证台树定位使用）。
 */
public record CheckError(
        String rule,
        DefPosition at,
        String sourcePath
) implements Comparable<CheckError> {

    public CheckError {
        if (rule == null || rule.isBlank()) {
            throw new IllegalArgumentException("规则编号不能为空");
        }
        Objects.requireNonNull(at, "at");
        sourcePath = sourcePath == null ? "" : sourcePath;
    }

    public CheckError(String rule, DefPosition at) {
        this(rule, at, "");
    }

    public String atText() {
        return at.format();
    }

    @Override
    public int compareTo(CheckError other) {
        int byRule = this.rule.compareTo(other.rule);
        if (byRule != 0) {
            return byRule;
        }
        return this.atText().compareTo(other.atText());
    }
}
