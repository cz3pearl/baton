package me.mzj.baton.lang.link;

/**
 * 全局标识分配账本 {@code run_ident.allocated_for} 用途枚举。
 */
public enum IdentUsage {
    EXECUTION("EXECUTION"),
    INSTANCE("INSTANCE"),
    GENERAL("GENERAL");

    private final String code;

    IdentUsage(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static IdentUsage fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("标识分配用途码不能为空");
        }
        for (IdentUsage item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的标识分配用途码: " + code);
    }
}
