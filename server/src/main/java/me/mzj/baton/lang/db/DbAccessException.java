package me.mzj.baton.lang.db;

import java.sql.SQLException;
import java.util.Objects;

/**
 * 非预期的底层 JDBC 访问异常包装（用于未声明受检 {@link SQLException} 的目录接口方法，不归入业务错误码）。
 */
public final class DbAccessException extends RuntimeException {

    private final SQLException sqlException;

    public DbAccessException(String message, SQLException cause) {
        super(message, Objects.requireNonNull(cause, "cause"));
        this.sqlException = cause;
    }

    public SQLException sqlException() {
        return sqlException;
    }
}
