package me.mzj.baton.lang.model;

import java.util.Objects;

/**
 * 设计包外层 design 元信息（交换格式第三节）。
 */
public record DesignInfo(String name, String description) {

    public DesignInfo {
        Objects.requireNonNull(name, "name");
    }
}
