package me.mzj.baton.lang.inst;

import java.util.Optional;

/**
 * {@code run_field_value.value_kind} 提取结果值种类枚举（规范五、2，原则 R6）。
 */
public enum ValueKind {
    LITERAL("LITERAL", "字面量"),
    COMPOSITE("COMPOSITE", "下层实例"),
    REF("REF", "引用"),
    DEF_DATA("DEF_DATA", "定义数据");

    private final String code;
    private final String label;

    ValueKind(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ValueKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("提取结果值种类码不能为空");
        }
        for (ValueKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的提取结果值种类码: " + code);
    }

    public static Optional<ValueKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ValueKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
