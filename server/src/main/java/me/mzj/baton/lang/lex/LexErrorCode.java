package me.mzj.baton.lang.lex;

/**
 * 词法能力（计划 1.1）的错误码，对应 docs/tests/README.md 第三节第 1 小节。
 */
public enum LexErrorCode {
    IDENTIFIER_INVALID,
    TYPE_INVALID,
    DEF_POSITION_INVALID,
    INSTANCE_POSITION_INVALID,
    MATERIAL_POSITION_INVALID,

    TIME_POINT_INVALID,
    TIME_SPAN_INVALID,
    RELATIVE_TIME_INVALID,
    NUMBER_INVALID,
    BOOLEAN_INVALID,
    TEXT_INVALID,
    SET_INVALID
}
