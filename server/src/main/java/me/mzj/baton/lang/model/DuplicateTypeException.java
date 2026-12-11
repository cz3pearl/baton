package me.mzj.baton.lang.model;

/**
 * 向内存类型目录重复装入已存在的同名类型时抛出的异常。
 */
public final class DuplicateTypeException extends IllegalArgumentException {

    public DuplicateTypeException(String message) {
        super(message);
    }
}
