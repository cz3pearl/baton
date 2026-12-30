package me.mzj.baton.lang.cases;

import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.model.BuiltinTypes;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 每次有状态能力运行独占的 H2 内存沙盒数据库（MySQL 兼容模式，不注册为 Spring Bean）：
 * <ul>
 *   <li>每次调用生成唯一 UUID 库名，打开控制连接并执行 {@code V1}、{@code V5}、{@code V7}–{@code V14} 建表（不含 {@code V2} 种子）；</li>
 *   <li>按需预置存入 {@code builtin.json}；</li>
 *   <li>退出 {@code try-with-resources} 时执行 {@code SHUTDOWN} 立即彻底销毁内存库。</li>
 * </ul>
 */
public final class H2SandboxDatabase implements DbCapabilities.SandboxSession {

    private final String jdbcUrl;
    private final Connection keepAliveConnection;
    private final DataSource dataSource;

    private H2SandboxDatabase(String jdbcUrl, Connection keepAliveConnection) {
        this.jdbcUrl = jdbcUrl;
        this.keepAliveConnection = keepAliveConnection;
        this.dataSource = new DriverManagerDataSource(jdbcUrl);
    }

    public static H2SandboxDatabase open(boolean seedBuiltins) throws SQLException {
        String dbName = "baton_sandbox_" + UUID.randomUUID().toString().replace("-", "");
        String url = "jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        Connection controlConn = DriverManager.getConnection(url, "sa", "");
        boolean ok = false;
        try {
            TypeLibrarySchemaRunner.executeV1V5V7V8V9V10V11V12V13AndV14Schema(controlConn);
            H2SandboxDatabase sandbox = new H2SandboxDatabase(url, controlConn);
            if (seedBuiltins) {
                new JdbcTypeCatalog(sandbox.dataSource()).storeBuiltinPackage(BuiltinTypes.packageDef());
            }
            ok = true;
            return sandbox;
        } finally {
            if (!ok) {
                shutdownAndClose(controlConn);
            }
        }
    }

    @Override
    public DataSource dataSource() {
        return dataSource;
    }

    @Override
    public void close() throws SQLException {
        shutdownAndClose(keepAliveConnection);
    }

    private static void shutdownAndClose(Connection conn) throws SQLException {
        try (conn) {
            if (!conn.isClosed()) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("SHUTDOWN");
                }
            }
        }
    }

    private record DriverManagerDataSource(String url) implements DataSource {

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            throw new SQLException("不支持 unwrap 到 " + iface.getName());
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return iface.isInstance(this);
        }
    }
}
