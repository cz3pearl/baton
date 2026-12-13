package me.mzj.baton.lang.library;

/**
 * 设计与草稿操作的“设计与草稿状态”类错误码（docs/tests/README.md 第三节第 6 小节；
 * 格式类 FORMAT_*、TYPE_INVALID、TYPE_BUILTIN 在读入输入时报，引用与约束类由存储层报）。
 */
public enum LibraryErrorCode {
    DESIGN_NAME_RESERVED,
    DESIGN_NAME_EXISTS,
    DESIGN_NOT_FOUND,
    DESIGN_NOT_OPEN,
    DRAFT_ALREADY_EXISTS,
    DRAFT_NOT_FOUND,
    TYPE_NOT_FOUND,
    TYPE_ALREADY_EXISTS
}
