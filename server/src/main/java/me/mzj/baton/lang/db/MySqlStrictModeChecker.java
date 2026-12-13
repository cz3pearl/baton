package me.mzj.baton.lang.db;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Objects;

/**
 * MySQL 严格模式核对器（零 Spring 依赖，供服务启动与 {@code @Tag("mysql")} 测试共用）：
 * <ul>
 *   <li>若连接产品名为 {@code MySQL}，查询 {@code SELECT @@SESSION.sql_mode}，要求必须包含独立项
 *       {@code STRICT_TRANS_TABLES} 或 {@code STRICT_ALL_TABLES}，否则抛 {@link IllegalStateException}
 *       （防止非严格模式下超长文字被静默截断）；</li>
 *   <li>H2（即使开启 {@code MODE=MySQL}，产品名仍为 {@code H2}）及其他非 MySQL 数据源跳过本项检查。</li>
 * </ul>
 */
public final class MySqlStrictModeChecker {

    private MySqlStrictModeChecker() {
    }

    public static void verifyIfMySql(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection conn = dataSource.getConnection()) {
            verifyIfMySql(conn);
        } catch (SQLException ex) {
            throw new DbAccessException("检查数据库严格模式失败: " + ex.getMessage(), ex);
        }
    }

    public static void verifyIfMySql(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        DatabaseMetaData metaData = conn.getMetaData();
        String productName = metaData == null ? null : metaData.getDatabaseProductName();
        if (productName == null || !"mysql".equalsIgnoreCase(productName.trim())) {
            return;
        }
        String sqlMode = querySessionSqlMode(conn);
        if (!containsStrictMode(sqlMode)) {
            throw new IllegalStateException(
                    "MySQL 会话未开启严格模式（@@SESSION.sql_mode="
                            + (sqlMode == null ? "<null>" : "'" + sqlMode + "'")
                            + "），必须包含 STRICT_TRANS_TABLES 或 STRICT_ALL_TABLES"
            );
        }
    }

    static boolean containsStrictMode(String sqlMode) {
        if (sqlMode == null || sqlMode.isBlank()) {
            return false;
        }
        for (String token : sqlMode.split(",")) {
            String item = token.trim().toUpperCase(Locale.ROOT);
            if ("STRICT_TRANS_TABLES".equals(item) || "STRICT_ALL_TABLES".equals(item)) {
                return true;
            }
        }
        return false;
    }

    private static String querySessionSqlMode(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT @@SESSION.sql_mode")) {
            if (!rs.next()) {
                return null;
            }
            return rs.getString(1);
        }
    }
}
