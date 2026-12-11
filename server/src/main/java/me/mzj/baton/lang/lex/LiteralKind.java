package me.mzj.baton.lang.lex;

/**
 * 七类字面量种类及其协议名、错误码映射（规范一、5，README 三、1）。
 */
public enum LiteralKind {
    TIME_POINT("time_point", LexErrorCode.TIME_POINT_INVALID),
    TIME_SPAN("time_span", LexErrorCode.TIME_SPAN_INVALID),
    RELATIVE_TIME("relative_time", LexErrorCode.RELATIVE_TIME_INVALID),
    NUMBER("number", LexErrorCode.NUMBER_INVALID),
    BOOLEAN("boolean", LexErrorCode.BOOLEAN_INVALID),
    TEXT("text", LexErrorCode.TEXT_INVALID),
    SET("set", LexErrorCode.SET_INVALID);

    private final String wireName;
    private final LexErrorCode errorCode;

    LiteralKind(String wireName, LexErrorCode errorCode) {
        this.wireName = wireName;
        this.errorCode = errorCode;
    }

    public String wireName() {
        return wireName;
    }

    public LexErrorCode errorCode() {
        return errorCode;
    }

    public static LiteralKind fromWireName(String wireName) {
        if (wireName == null) {
            throw new IllegalArgumentException("字面量种类不能为 null");
        }
        for (LiteralKind kind : values()) {
            if (kind.wireName.equals(wireName)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("未知的字面量种类: " + wireName);
    }
}
