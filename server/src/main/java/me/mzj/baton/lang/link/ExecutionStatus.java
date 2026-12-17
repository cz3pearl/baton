package me.mzj.baton.lang.link;

/**
 * 单环节执行运行状态（{@code run_execution.status} 与 JSON 中文写法双向映射）。
 */
public enum ExecutionStatus {
    CREATED("CREATED", "已创建"),
    PLANNED("PLANNED", "已就绪"),
    RUNNING("RUNNING", "执行中"),
    ENDED("ENDED", "已结束");

    private final String code;
    private final String label;

    ExecutionStatus(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ExecutionStatus fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("执行状态码不能为空");
        }
        for (ExecutionStatus status : values()) {
            if (status.code.equals(code)) {
                return status;
            }
        }
        throw new IllegalArgumentException("未知的执行状态码: " + code);
    }

    public static ExecutionStatus fromLabel(String label) {
        if (label == null) {
            throw new IllegalArgumentException("执行状态名称不能为空");
        }
        for (ExecutionStatus status : values()) {
            if (status.label.equals(label)) {
                return status;
            }
        }
        throw new IllegalArgumentException("未知的执行状态名称: " + label);
    }
}
