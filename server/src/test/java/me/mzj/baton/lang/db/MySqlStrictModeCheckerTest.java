package me.mzj.baton.lang.db;

import me.mzj.baton.db.MySqlStrictModeStartupConfiguration;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link MySqlStrictModeChecker} 与 {@link MySqlStrictModeStartupConfiguration} 单元测试：
 * H2 跳过检查；MySQL 要求 {@code @@SESSION.sql_mode} 含 {@code STRICT_TRANS_TABLES} 或 {@code STRICT_ALL_TABLES}，
 * 否则在 Flyway 初始化前拒绝启动。
 */
class MySqlStrictModeCheckerTest {

    @Test
    void h2EvenInMysqlCompatibilityModeIsSkipped() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            MySqlStrictModeChecker.verifyIfMySql(sandbox.dataSource());
        }
    }

    @Test
    void mysqlSessionWithStrictTransOrStrictAllTablesPasses() {
        for (String mode : List.of(
                "STRICT_TRANS_TABLES",
                "STRICT_ALL_TABLES",
                "ONLY_FULL_GROUP_BY,STRICT_TRANS_TABLES,NO_ZERO_IN_DATE,NO_ENGINE_SUBSTITUTION",
                "only_full_group_by, strict_all_tables"
        )) {
            MySqlStrictModeChecker.verifyIfMySql(fakeDataSource("MySQL", mode));
        }
    }

    @Test
    void mysqlSessionWithoutStrictModeIsRejected() {
        for (String badMode : List.of(
                "",
                "   ",
                "NO_ENGINE_SUBSTITUTION",
                "ONLY_FULL_GROUP_BY,ERROR_FOR_DIVISION_BY_ZERO,NO_ENGINE_SUBSTITUTION",
                "NOT_STRICT_TRANS_TABLES"
        )) {
            assertThatThrownBy(() -> MySqlStrictModeChecker.verifyIfMySql(fakeDataSource("MySQL", badMode)))
                    .as("sql_mode=" + badMode)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("STRICT_TRANS_TABLES")
                    .hasMessageContaining("STRICT_ALL_TABLES");
        }
        assertThatThrownBy(() -> MySqlStrictModeChecker.verifyIfMySql(fakeDataSource("MySQL", null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void springStartupRefusesToStartBeforeFlywayWhenPrimaryDataSourceIsNonStrictMySql() {
        AtomicBoolean flywayInitialized = new AtomicBoolean(false);
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(MySqlStrictModeStartupConfiguration.class)
                .withBean(DataSource.class, () -> fakeDataSource("MySQL", "NO_ENGINE_SUBSTITUTION"))
                .withBean("flyway", Object.class, () -> {
                    flywayInitialized.set(true);
                    return new Object();
                });

        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .rootCause()
                    .hasMessageContaining("MySQL 会话未开启严格模式");
            assertThat(flywayInitialized.get())
                    .as("严格模式核对失败应在 Flyway Bean 初始化之前中止启动")
                    .isFalse();
        });
    }

    private static DataSource fakeDataSource(String productName, String sessionSqlMode) {
        DatabaseMetaData meta = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[]{DatabaseMetaData.class},
                (p, m, args) -> "getDatabaseProductName".equals(m.getName()) ? productName : null
        );
        AtomicBoolean rowRead = new AtomicBoolean(false);
        ResultSet rs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (p, m, args) -> switch (m.getName()) {
                    case "next" -> rowRead.compareAndSet(false, true);
                    case "getString" -> sessionSqlMode;
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(m.getName());
                }
        );
        Statement stmt = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (p, m, args) -> switch (m.getName()) {
                    case "executeQuery" -> {
                        assertThat((String) args[0]).isEqualTo("SELECT @@SESSION.sql_mode");
                        rowRead.set(false);
                        yield rs;
                    }
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(m.getName());
                }
        );
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getMetaData" -> meta;
                    case "createStatement" -> stmt;
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(m.getName());
                }
        );
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (p, m, args) -> "getConnection".equals(m.getName()) ? conn : null
        );
    }
}
