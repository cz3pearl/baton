package me.mzj.baton.lang.library;

/**
 * 类型库操作（设计、草稿、定稿、不再推荐、删除版本）的业务状态类错误码（docs/tests/README.md 第三节第 6 小节；
 * 格式类 FORMAT_*、TYPE_INVALID、TYPE_BUILTIN 在读入输入时报，引用与约束类由存储层报）。
 */
public enum LibraryErrorCode {
    DESIGN_NAME_RESERVED,
    DESIGN_NAME_EXISTS,
    DESIGN_NOT_FOUND,
    DESIGN_NOT_OPEN,
    DESIGN_EMPTY,
    DRAFT_ALREADY_EXISTS,
    DRAFT_NOT_FOUND,
    TYPE_NOT_FOUND,
    TYPE_ALREADY_EXISTS,
    NOT_FINALIZED,
    VERSION_NOT_FOUND,
    VERSION_CANNOT_DELETE,
    IMPORT_PREVIEW_STALE
}
