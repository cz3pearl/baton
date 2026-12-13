package me.mzj.baton.lang.db;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 纯 JDBC 的读连接与写事务模板：写事务要么整体提交，要么整体回滚；
 * 数据库异常统一包成 {@link DbAccessException}，运行时异常（含 {@link DbStorageException}）原样抛出并回滚。
 */
public final class JdbcTransactions {

    private JdbcTransactions() {
    }

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection conn) throws SQLException;
    }

    public static <T> T read(DataSource dataSource, SqlFunction<T> action) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection conn = dataSource.getConnection()) {
            return action.apply(conn);
        } catch (SQLException ex) {
            throw new DbAccessException("读取类型库失败: " + ex.getMessage(), ex);
        }
    }

    public static <T> T write(DataSource dataSource, SqlFunction<T> action) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection conn = dataSource.getConnection()) {
            boolean origAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                T result = action.apply(conn);
                conn.commit();
                return result;
            } catch (RuntimeException | Error ex) {
                rollbackAndSuppress(conn, ex);
                throw ex;
            } catch (SQLException sqlEx) {
                rollbackAndSuppress(conn, sqlEx);
                throw new DbAccessException("写入类型库失败: " + sqlEx.getMessage(), sqlEx);
            } finally {
                try {
                    conn.setAutoCommit(origAutoCommit);
                } catch (SQLException ignored) {
                    // 连接即将归还，恢复自动提交失败不影响已有结果
                }
            }
        } catch (SQLException ex) {
            throw new DbAccessException("管理类型库事务失败: " + ex.getMessage(), ex);
        }
    }

    private static void rollbackAndSuppress(Connection conn, Throwable primary) {
        try {
            conn.rollback();
        } catch (SQLException rollbackEx) {
            primary.addSuppressed(rollbackEx);
        }
    }
}
