package me.mzj.baton.lang.inst;

import java.util.Optional;

/**
 * {@code run_instance_material.source_kind} 实例关联素材并入来源枚举（规范五、2）。
 */
public enum InstanceMaterialSource {
    INHERITED("INHERITED", "上层传下"),
    LOOKBACK("LOOKBACK", "回查并入"),
    USER_SUPPLEMENT("USER_SUPPLEMENT", "用户补充");

    private final String code;
    private final String label;

    InstanceMaterialSource(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public boolean isAppendAllowed() {
        return this == LOOKBACK || this == USER_SUPPLEMENT;
    }

    public static InstanceMaterialSource fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("实例素材来源码不能为空");
        }
        for (InstanceMaterialSource item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的实例素材来源码: " + code);
    }

    public static Optional<InstanceMaterialSource> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (InstanceMaterialSource item : values()) {
            if (item.label.equals(label)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}
