package me.mzj.baton.lang.link;

/**
 * 单环节执行结局（规范五、16，{@code run_execution.outcome} 与 JSON 中文写法双向映射）。
 */
public enum ExecutionOutcome {
    COMPLETED("COMPLETED", "完成"),
    INCOMPLETE("INCOMPLETE", "未完成"),
    VOIDED("VOIDED", "已作废");

    private final String code;
    private final String label;

    ExecutionOutcome(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ExecutionOutcome fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("执行结局码不能为空");
        }
        for (ExecutionOutcome outcome : values()) {
            if (outcome.code.equals(code)) {
                return outcome;
            }
        }
        throw new IllegalArgumentException("未知的执行结局码: " + code);
    }

    public static ExecutionOutcome fromLabel(String label) {
        if (label == null) {
            throw new IllegalArgumentException("执行结局名称不能为空");
        }
        for (ExecutionOutcome outcome : values()) {
            if (outcome.label.equals(label)) {
                return outcome;
            }
        }
        throw new IllegalArgumentException("未知的执行结局名称: " + label);
    }
}
