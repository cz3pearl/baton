package me.mzj.baton.lang.model;

/**
 * 定义模型、交换格式读写与类型目录查找的错误码（README 第三节第 3 小节）。
 */
public enum ModelErrorCode {
    FORMAT_UNSUPPORTED,
    FORMAT_KEY_MISSING,
    FORMAT_KEY_UNKNOWN,
    FORMAT_STRUCTURE_INVALID,
    FORMAT_VALUE_INVALID,
    TYPE_INVALID,
    TYPE_NOT_FOUND,
    TYPE_BUILTIN
}
