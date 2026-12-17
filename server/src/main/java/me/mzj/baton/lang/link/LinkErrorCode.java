package me.mzj.baton.lang.link;

/**
 * 链接与单环节执行记录层错误码（计划 3.1，对应 {@code docs/tests/README.md} 第三节第 7 小节）。
 */
public enum LinkErrorCode {
    FORMAT_STRUCTURE_INVALID,
    FORMAT_KEY_UNKNOWN,
    FORMAT_KEY_MISSING,
    FORMAT_VALUE_INVALID,
    IDENTIFIER_INVALID,
    TYPE_INVALID,
    TYPE_BUILTIN,
    NOT_FINALIZED,
    VERSION_NOT_FOUND,
    STORAGE_CONFLICT,
    EXECUTION_ID_INVALID,
    EXECUTION_NOT_FOUND,
    EXECUTION_ALREADY_ENDED
}
