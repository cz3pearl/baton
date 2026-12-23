package me.mzj.baton.lang.inst;

/**
 * {@code run_instance.node_kind} 节点类别枚举（原则 R1）。
 */
public enum InstanceNodeKind {
    COMPOSITE("COMPOSITE"),
    LIST_ITEM_LEAF("LIST_ITEM_LEAF");

    private final String code;

    InstanceNodeKind(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static InstanceNodeKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("实例节点类别码不能为空");
        }
        for (InstanceNodeKind item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        throw new IllegalArgumentException("未知的实例节点类别码: " + code);
    }
}
