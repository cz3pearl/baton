package me.mzj.baton.lang.model;

/**
 * 列表字段的项数规格（交换格式第四节 list_spec）。
 */
public record ListSpec(int minItems, Integer maxItems) {

    public ListSpec {
        if (minItems < 0) {
            throw new IllegalArgumentException("minItems 必须是非负整数: " + minItems);
        }
        if (maxItems != null && maxItems < 0) {
            throw new IllegalArgumentException("maxItems 必须是非负整数: " + maxItems);
        }
    }
}
