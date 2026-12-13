package me.mzj.baton.lang.db;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 纯 JDBC 的读连接、写事务与无条件回滚预演模板：写事务要么整体提交，要么整体回滚；
 * 预演事务不论成功、未通过或报错一律在末尾回滚；
 * 数据库异常统一包成 {@link DbAccessException}，运行时异常（含 {@link DbStorageException}）原样抛出并回滚。
 * <p>
 * 按 JDBC 规范，事务未完成时修改 {@code autoCommit} 会隐式提交当前事务；
 * 因此仅在 {@code commit()} 或 {@code rollback()} 成功返回之后才恢复原来的 {@code autoCommit}，
 * 回滚失败时绝不调用 {@code setAutoCommit}，直接关闭连接。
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
            boolean canRestoreAutoCommit = false;
            try {
                T result = action.apply(conn);
                conn.commit();
                canRestoreAutoCommit = true;
                return result;
            } catch (RuntimeException | Error ex) {
                canRestoreAutoCommit = rollbackAndSuppress(conn, ex);
                throw ex;
            } catch (SQLException sqlEx) {
                canRestoreAutoCommit = rollbackAndSuppress(conn, sqlEx);
                throw new DbAccessException("写入类型库失败: " + sqlEx.getMessage(), sqlEx);
            } finally {
                if (canRestoreAutoCommit) {
                    restoreAutoCommitQuietly(conn, origAutoCommit);
                }
            }
        } catch (SQLException ex) {
            throw new DbAccessException("管理类型库事务失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 预演专用事务模板（计划 2.5）：在同一数据库事务中运行操作，不论正常返回、抛业务异常还是运行时异常，
     * 结束时一律无条件回滚，绝不提交任何改动。回滚本身失败时不恢复 {@code autoCommit}，直接关闭连接并报错。
     */
    public static <T> T executeAndRollback(DataSource dataSource, SqlFunction<T> action) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection conn = dataSource.getConnection()) {
            boolean origAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            boolean canRestoreAutoCommit = false;
            T result;
            try {
                result = action.apply(conn);
            } catch (RuntimeException | Error ex) {
                canRestoreAutoCommit = rollbackAndSuppress(conn, ex);
                throw ex;
            } catch (SQLException sqlEx) {
                canRestoreAutoCommit = rollbackAndSuppress(conn, sqlEx);
                throw new DbAccessException("预演类型库操作失败: " + sqlEx.getMessage(), sqlEx);
            } finally {
                if (canRestoreAutoCommit) {
                    restoreAutoCommitQuietly(conn, origAutoCommit);
                }
            }
            try {
                conn.rollback();
            } catch (SQLException rollbackEx) {
                throw new DbAccessException("回滚预演事务失败: " + rollbackEx.getMessage(), rollbackEx);
            }
            restoreAutoCommitQuietly(conn, origAutoCommit);
            return result;
        } catch (SQLException ex) {
            throw new DbAccessException("管理类型库预演事务失败: " + ex.getMessage(), ex);
        }
    }

    private static boolean rollbackAndSuppress(Connection conn, Throwable primary) {
        try {
            conn.rollback();
            return true;
        } catch (Throwable rollbackEx) {
            primary.addSuppressed(rollbackEx);
            return false;
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean origAutoCommit) {
        try {
            conn.setAutoCommit(origAutoCommit);
        } catch (SQLException ignored) {
            // 事务已完成（提交或回滚成功），连接即将关闭归还
        }
    }
}
