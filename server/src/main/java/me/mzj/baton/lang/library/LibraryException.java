package me.mzj.baton.lang.library;

import java.util.Objects;

/**
 * 设计与草稿操作被状态规则拒绝（对应 {@link LibraryErrorCode}）。是运行时异常：事务内抛出即整体回滚。
 */
public final class LibraryException extends RuntimeException {

    private final LibraryErrorCode code;

    public LibraryException(LibraryErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public LibraryErrorCode code() {
        return code;
    }
}
