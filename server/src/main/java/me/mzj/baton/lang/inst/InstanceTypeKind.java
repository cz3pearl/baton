package me.mzj.baton.lang.inst;

/**
 * {@code run_instance.type_kind} 复合实例类型来源枚举（原则 R6）。
 */
public enum InstanceTypeKind {
    STATIC_OR_BUILTIN("STATIC_OR_BUILTIN"),
    DYNAMIC("DYNAMIC");

    private final String code;

    InstanceTypeKind(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static InstanceTypeKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("实例类型来源码不能为空");
        }
        for (InstanceTypeKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的实例类型来源码: " + code);
    }
}
