package me.mzj.baton.lang.inst;

import java.util.Optional;

/**
 * {@code run_field_value.source_kind} 提取结果出处种类枚举（规范五、2）。
 */
public enum ValueSourceKind {
    ORIGINAL("ORIGINAL", "原文"),
    LOOKBACK("LOOKBACK", "原文（回查）"),
    INFERENCE("INFERENCE", "推断"),
    DEFINITION("DEFINITION", "定义"),
    USER_SUPPLEMENT("USER_SUPPLEMENT", "用户补充");

    private final String code;
    private final String label;

    ValueSourceKind(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static ValueSourceKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("提取结果出处种类码不能为空");
        }
        for (ValueSourceKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的提取结果出处种类码: " + code);
    }

    public static Optional<ValueSourceKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (ValueSourceKind item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
