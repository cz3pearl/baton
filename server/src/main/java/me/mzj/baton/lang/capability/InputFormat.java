package me.mzj.baton.lang.capability;

/**
 * 验证台能力的输入格式。
 */
public enum InputFormat {
    TEXT("文本"),
    JSON("JSON");

    private final String label;

    InputFormat(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
