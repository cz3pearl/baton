package me.mzj.baton.lang.library;

/**
 * 新建设计后的返回：名称、说明（可空）、状态（进行中）。
 */
public record DesignView(String name, String description, String status) {

    public static final String STATUS_OPEN = "进行中";
    public static final String STATUS_FINALIZED = "已定稿";
    public static final String STATUS_ABANDONED = "已放弃";
}
