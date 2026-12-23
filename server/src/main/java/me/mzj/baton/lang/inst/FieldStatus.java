package me.mzj.baton.lang.inst;

import java.util.Optional;

/**
 * 字段整体状态与单条提取结果状态枚举（规范五、2，五、16，{@code docs/tests/README.md} 三、8）。
 */
public enum FieldStatus {
    PENDING("PENDING", "待处理", 0),
    CONFIRMED("CONFIRMED", "已确认", 1),
    MISSING_TEMP("MISSING_TEMP", "暂缺", 2),
    AWAITING_GUIDE("AWAITING_GUIDE", "待引导", 3),
    BLOCKED("BLOCKED", "受阻", 4);

    private final String code;
    private final String label;
    private final int aggregationRank;

    FieldStatus(String code, String label, int aggregationRank) {
        this.code = code;
        this.label = label;
        this.aggregationRank = aggregationRank;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public int aggregationRank() {
        return aggregationRank;
    }

    public boolean isAllowedInStep42Field() {
        return this != BLOCKED;
    }

    public boolean isAllowedInStep42Item() {
        return this == CONFIRMED || this == AWAITING_GUIDE || this == MISSING_TEMP;
    }

    public static FieldStatus fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("字段状态码不能为空");
        }
        for (FieldStatus item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的字段状态码: " + code);
    }

    public static Optional<FieldStatus> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (FieldStatus item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
