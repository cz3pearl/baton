package me.mzj.baton.lang.db;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.CaseRunner.CaseRunResult;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import me.mzj.baton.lang.cases.TypeLibrarySchemaRunner;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.typelibrary.ConcurrentDraftReadVerifier;
import me.mzj.baton.typelibrary.ConcurrentFinalizeCascadeVerifier;
import me.mzj.baton.typelibrary.TypeLibraryService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 真实临时 MySQL 库上的存储与约束核对测试（{@code @Tag("mysql")}，默认在 {@code mvn test} 中排除）：
 * <ul>
 *   <li>数据源通过 {@code -Dbaton.mysql.test.url} 或 {@code BATON_MYSQL_TEST_URL} 指定；</li>
 *   <li>白名单护栏：目标库名必须以 {@code baton_check_} 开头，防止误连或清空正式库；</li>
 *   <li>与 H2 共用同一条 {@link CaseRunner} 路径跑全量 {@code TC-DB}、{@code TC-V-DRAFT}、{@code TC-V-FINAL}、{@code TC-V-CASCADE}（含类型库后状态核对，每个用例前清空 {@code type_*} 表并按预置规则重建）；</li>
 *   <li>在真实 MySQL 上执行与 H2 完全相同的 {@link ConstraintReverseVerification} 反向约束与抗冲突值注入核对。</li>
 * </ul>
 */
@Tag("mysql")
public class MySqlTypeCatalogTest {

    private static final Pattern MYSQL_DB_NAME_PATTERN = Pattern.compile(
            "^jdbc:mysql://[^/]+/([^?;#/]+)(?:[?;#].*)?$"
    );

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlTemporarySchema() throws SQLException {
        String url = resolveConfig("baton.mysql.test.url", "BATON_MYSQL_TEST_URL", null);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                    "运行 @Tag(\"mysql\") 测试必须通过 -Dbaton.mysql.test.url 或 BATON_MYSQL_TEST_URL 指定临时库 URL"
            );
        }
        targetDbName = extractAndValidateCheckDbName(url);
        String username = resolveConfig("baton.mysql.test.username", "BATON_MYSQL_TEST_USERNAME", "root");
        String password = resolveConfig("baton.mysql.test.password", "BATON_MYSQL_TEST_PASSWORD", "");

        mysqlDataSource = new SimpleMySqlDataSource(url, username, password);
        MySqlStrictModeChecker.verifyIfMySql(mysqlDataSource);
        try (Connection conn = mysqlDataSource.getConnection()) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT VERSION()")) {
                if (rs.next()) {
                    System.out.printf("[MySqlTypeCatalogTest] 已连接临时库 %s (MySQL %s)%n",
                            targetDbName, rs.getString(1));
                }
            }
            dropExistingTypeTablesIfPresent(conn);
            TypeLibrarySchemaRunner.executeV5Schema(conn);
        }
    }

    public static String extractAndValidateCheckDbName(String jdbcUrl) {
        if (jdbcUrl == null) {
            throw new IllegalArgumentException("MySQL 测试 JDBC URL 不能为空");
        }
        Matcher m = MYSQL_DB_NAME_PATTERN.matcher(jdbcUrl.trim());
        if (!m.matches()) {
            throw new IllegalArgumentException("无法从 JDBC URL 解析 MySQL 库名: " + jdbcUrl);
        }
        String dbName = m.group(1);
        if (!dbName.startsWith("baton_check_") || dbName.length() <= "baton_check_".length()) {
            throw new IllegalArgumentException(
                    "安全护栏拦截：MySQL 测试库名必须以 baton_check_ 开头且带后缀，实际为: " + dbName
            );
        }
        return dbName;
    }

    @Test
    void tcDbAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        DbCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-DB");
    }

    /**
     * 设计与草稿五种操作（计划 2.3）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVDraftAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-DRAFT");
    }

    /**
     * 定稿、标为不再推荐与删除版本（计划 2.4）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVFinalAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-FINAL");
    }

    /**
     * 级联升级与预演（计划 2.5）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVCascadeAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-CASCADE");
    }

    /**
     * 导入与导出（计划 2.7）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVIoAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-IO");
    }

    private static void runGroupOnMySql(CapabilityRegistry.Builder builder, String group) throws Exception {
        CaseRunner runner = new CaseRunner(builder.build());

        CaseGroupFile cases;
        try (InputStream in = MySqlTypeCatalogTest.class.getResourceAsStream("/lang/" + group + ".json")) {
            assertThat(in).isNotNull();
            cases = CaseFileReader.read(in);
        }

        Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
        for (CaseGroupFile.CaseItem item : cases.cases()) {
            byId.put(item.id(), item);
        }

        List<CaseRunResult> failures = new ArrayList<>();
        int passed = 0;
        for (CaseGroupFile.CaseItem item : cases.cases()) {
            CaseRunResult result = runner.runCase(item, byId);
            if (result.passed()) {
                passed++;
            } else {
                failures.add(result);
            }
        }

        if (!failures.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("MySQL (").append(targetDbName).append(") 上 ").append(group).append(" 共有 ")
                    .append(failures.size()).append('/').append(cases.cases().size())
                    .append(" 个用例未通过:\n");
            for (CaseRunResult f : failures) {
                sb.append("  - [").append(f.caseId()).append("] ").append(f.title())
                        .append(" => ").append(f.failureReason()).append('\n');
            }
            fail(sb.toString());
        }

        assertThat(passed).isEqualTo(cases.cases().size());
        System.out.printf("[MySqlTypeCatalogTest] %s 在 MySQL (%s) 上运行完成：%d 个通过，0 个失败%n",
                group, targetDbName, passed);
    }

    @Test
    void reverseConstraintTestsRejectNonWhitelistedConstraintsAndResistValueCollisionOnRealMySql() throws Exception {
        String summary = ConstraintReverseVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL 反向约束核对全部通过");
        System.out.println("[MySqlTypeCatalogTest] " + summary);
    }

    @Test
    void strictModeCheckerAcceptsStrictMySqlAndRejectsNonStrictSessionOnRealMySql() throws Exception {
        MySqlStrictModeChecker.verifyIfMySql(mysqlDataSource);
        try (Connection conn = mysqlDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("SET SESSION sql_mode = 'NO_ENGINE_SUBSTITUTION'");
            assertThatThrownBy(() -> MySqlStrictModeChecker.verifyIfMySql(conn))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("STRICT_TRANS_TABLES")
                    .hasMessageContaining("STRICT_ALL_TABLES");
        }
    }

    @Test
    void concurrentFinalizeCascadingSameExternalTypeMatchesSequentialOnRealMySql() throws Exception {
        TypeLibraryService service = new TypeLibraryService(mysqlDataSource);
        String summary = ConcurrentFinalizeCascadeVerifier.verifyRounds(
                mysqlDataSource,
                designName -> service.finalizeDesign(("{\"design\":\"" + designName + "\"}")
                        .getBytes(StandardCharsets.UTF_8)),
                10,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlTypeCatalogTest] " + summary);
        assertThat(summary).contains("零约束冲突且与顺序执行结果完全一致");
    }

    @Test
    void concurrentSaveDraftAndGetDesignDetailNeverObservesTornDraftOnRealMySql() throws Exception {
        TypeLibraryService service = new TypeLibraryService(mysqlDataSource);
        ConcurrentDraftReadVerifier.ReadStats stats = ConcurrentDraftReadVerifier.verify(
                mysqlDataSource,
                bodyJson -> service.saveDraft(bodyJson.getBytes(StandardCharsets.UTF_8)),
                service::getDesignDetail,
                200,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlTypeCatalogTest] " + stats.summary("MySQL(" + targetDbName + ")", 200));
        assertThat(stats.failedReads()).isZero();
    }

    private static DbCapabilities.SandboxSession openCleanMySqlSession(boolean seedBuiltins) throws SQLException {
        try (Connection conn = mysqlDataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        if (seedBuiltins) {
            new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        }
        return new DbCapabilities.SandboxSession() {
            @Override
            public DataSource dataSource() {
                return mysqlDataSource;
            }

            @Override
            public void close() {
                // 表在下一次 open 或测试结束时清理
            }
        };
    }

    private static void dropExistingTypeTablesIfPresent(Connection conn) throws SQLException {
        List<String> dropOrder = List.of(
                "type_literal_ref",
                "type_field_arg",
                "type_field_check",
                "type_check",
                "type_version_cause",
                "type_field",
                "type_param",
                "type_version",
                "type_design",
                "type_def"
        );
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("SET FOREIGN_KEY_CHECKS = 0");
            try {
                for (String table : dropOrder) {
                    stmt.execute("DROP TABLE IF EXISTS " + table);
                }
            } finally {
                stmt.execute("SET FOREIGN_KEY_CHECKS = 1");
            }
        }
    }

    private static String resolveConfig(String sysProp, String envName, String defaultValue) {
        String v = System.getProperty(sysProp);
        if (v != null && !v.isEmpty()) {
            return v;
        }
        String env = System.getenv(envName);
        if (env != null && !env.isEmpty()) {
            return env;
        }
        return defaultValue;
    }

    private record SimpleMySqlDataSource(String url, String username, String password) implements DataSource {

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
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
