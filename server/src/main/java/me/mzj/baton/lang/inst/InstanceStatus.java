package me.mzj.baton.lang.inst;

import java.util.Optional;

/**
 * {@code run_instance.status} 实例处理状态枚举（规范五、2，G4）。
 */
public enum InstanceStatus {
    PROCESSING("PROCESSING", "处理中"),
    COMPLETED("COMPLETED", "已完成");

    private final String code;
    private final String label;

    InstanceStatus(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static InstanceStatus fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("实例状态码不能为空");
        }
        for (InstanceStatus item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的实例状态码: " + code);
    }

    public static Optional<InstanceStatus> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (InstanceStatus item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
