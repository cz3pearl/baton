package me.mzj.baton.lang.db;

import java.util.Objects;

/**
 * 存储层业务异常（携带 {@link DbStorageErrorCode}）。
 */
public final class DbStorageException extends RuntimeException {

    private final DbStorageErrorCode code;

    public DbStorageException(DbStorageErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public DbStorageException(DbStorageErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public DbStorageErrorCode code() {
        return code;
    }
}
