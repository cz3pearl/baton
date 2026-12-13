package me.mzj.baton.lang.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;

/**
 * {@link DraftTableOps} 与 {@link VersionTableOps} 共用的包内 JDBC 辅助方法。
 */
final class TableSqlSupport {

    private TableSqlSupport() {
    }

    static Timestamp nowTimestamp() {
        return Timestamp.from(Instant.now());
    }

    static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    static void executeById(Connection conn, String sql, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    @FunctionalInterface
    interface SqlAction<T> {
        T run() throws SQLException;
    }

    @FunctionalInterface
    interface SqlVoidAction {
        void run() throws SQLException;
    }

    static <T> T translateStorageConflict(SqlAction<T> action) throws SQLException {
        try {
            return action.run();
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isStorageConflict(ex)) {
                throw new DbStorageException(
                        DbStorageErrorCode.STORAGE_CONFLICT,
                        "违反类型库内容约束或文字列宽上限: " + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        }
    }

    static void translateStorageConflictVoid(SqlVoidAction action) throws SQLException {
        translateStorageConflict(() -> {
            action.run();
            return null;
        });
    }
}
