package me.mzj.baton.lang.capability;

import java.util.Optional;

/**
 * 验证台能力层级（对应 docs/implementation-plan-v10.md 第六节第 1 小节）。
 */
public enum CapabilityLayer {
    LEX(1, "lex", "词法"),
    SYNTAX(2, "syntax", "句法"),
    MODEL_AND_CHECK(3, "model-check", "定义与检查"),
    TYPE_LIBRARY(4, "type-library", "类型库"),
    LINK(5, "link", "链接"),
    RUNTIME_ATOM(6, "runtime-atom", "运行原子"),
    RUNTIME_UNIT(7, "runtime-unit", "运行单元"),
    INSTANCE_AND_STAGE(8, "instance-stage", "实例与环节"),
    EXECUTION_CHAIN(9, "chain", "执行链");

    private final int number;
    private final String key;
    private final String title;

    CapabilityLayer(int number, String key, String title) {
        this.number = number;
        this.key = key;
        this.title = title;
    }

    public int number() {
        return number;
    }

    public String key() {
        return key;
    }

    public String title() {
        return title;
    }

    public String displayLabel() {
        return number + " " + title;
    }

    public static Optional<CapabilityLayer> fromKey(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        for (CapabilityLayer layer : values()) {
            if (layer.key.equals(key)) {
                return Optional.of(layer);
            }
        }
        return Optional.empty();
    }
}
