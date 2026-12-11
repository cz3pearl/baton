package me.mzj.baton.lang.model;

/**
 * 类型目录中类型的状态。
 */
public enum TypeStatus {
    BUILTIN("内置"),
    DRAFT("草稿"),
    FINALIZED("已定稿");

    private final String label;

    TypeStatus(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
