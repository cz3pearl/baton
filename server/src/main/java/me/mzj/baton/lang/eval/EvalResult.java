package me.mzj.baton.lang.eval;

import java.util.List;
import java.util.Objects;

/**
 * 表达式四值求值结果及“非 / 且 / 或”组合表（规范五、6，DEC-20261220-01 第 2 条）。
 */
public enum EvalResult {
    TRUE("成立", true, 0, 3),
    UNCLEAR("不清楚", false, 1, 2),
    FALSE_DUE_TO_EMPTY("因空不成立", false, 2, 1),
    FALSE("不成立", false, 3, 0);

    private final String label;
    private final boolean passed;
    private final int andRank;
    private final int orRank;

    EvalResult(String label, boolean passed, int andRank, int orRank) {
        this.label = label;
        this.passed = passed;
        this.andRank = andRank;
        this.orRank = orRank;
    }

    public String label() {
        return label;
    }

    public boolean passed() {
        return passed;
    }

    /**
     * 四值逻辑“非”：成立与不成立互换；不清楚、因空不成立保持不变。
     */
    public EvalResult negate() {
        return switch (this) {
            case TRUE -> FALSE;
            case FALSE -> TRUE;
            case UNCLEAR, FALSE_DUE_TO_EMPTY -> this;
        };
    }

    /**
     * 四值逻辑“且”：优先级 不成立 &gt; 因空不成立 &gt; 不清楚 &gt; 成立。
     */
    public static EvalResult combineAnd(List<EvalResult> operands) {
        Objects.requireNonNull(operands, "operands");
        EvalResult best = TRUE;
        for (EvalResult op : operands) {
            Objects.requireNonNull(op, "operand");
            if (op.andRank > best.andRank) {
                best = op;
            }
        }
        return best;
    }

    /**
     * 四值逻辑“或”：优先级 成立 &gt; 不清楚 &gt; 因空不成立 &gt; 不成立。
     */
    public static EvalResult combineOr(List<EvalResult> operands) {
        Objects.requireNonNull(operands, "operands");
        EvalResult best = FALSE;
        for (EvalResult op : operands) {
            Objects.requireNonNull(op, "operand");
            if (op.orRank > best.orRank) {
                best = op;
            }
        }
        return best;
    }
}
