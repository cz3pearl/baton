package me.mzj.baton.lang.ai;

import me.mzj.baton.lang.ai.state.AiStateExpectation;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 4.5 完整验证：
 * <ol>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-AI.json} 全量 80 条用例（含 {@code ai.validate_script}、
 *       {@code ai.call}、{@code ai.call_sequence}，全部 11 条 {@code ok} 正例规范 JSON 键序逐字节核对与
 *       {@link AiStateExpectation} 后状态核对）；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link AiCallFrameworkConstraintVerification#verifyAll(DataSource)} 验证
 *       {@code V12} 新增 {@code ai_cache} 表与 {@code ai_call_log} 扩展列全部物理唯一键、外键、检查约束与非空约束；</li>
 *   <li>在真实 MySQL InnoDB 默认 {@code REPEATABLE READ} 隔离级别下执行 8 线程同指纹并发缓存竞争与 12 线程混合留痕测试。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlAiExecutionTest {

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlAiExecutionTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @AfterAll
    static void cleanUpAiTables() throws SQLException {
        if (mysqlDataSource != null) {
            try (Connection conn = mysqlDataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
        }
    }

    public static DbCapabilities.SandboxSession openCleanMySqlAiSession(boolean seedBuiltins) throws SQLException {
        return openCleanMySqlAiSession(mysqlDataSource, seedBuiltins);
    }

    public static DbCapabilities.SandboxSession openCleanMySqlAiSession(DataSource ds, boolean seedBuiltins)
            throws SQLException {
        try (Connection conn = ds.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        if (seedBuiltins) {
            new JdbcTypeCatalog(ds).storeBuiltinPackage(BuiltinTypes.packageDef());
        }
        return new DbCapabilities.SandboxSession() {
            @Override
            public DataSource dataSource() {
                return ds;
            }

            @Override
            public void close() {
                // 表在下一次 openCleanMySqlAiSession 或 @AfterAll 时清理
            }
        };
    }

    @Test
    void tcAiAll80CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        AiCapabilities.registerAll(builder, MySqlAiExecutionTest::openCleanMySqlAiSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlAiExecutionTest.class.getResourceAsStream("/lang/TC-AI.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(80);

        CaseRunner runner = new CaseRunner(registry);
        int okCount = 0;
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            if (AiCapabilities.VALIDATE_SCRIPT.equals(item.capability())) {
                assertThat(AiStateExpectation.verifyValidateScriptResponse(result.actualResponse()))
                        .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " ai.validate_script 固定键序核对失败")
                        .isEmpty();
            }
            if (item.expect().has("ok")) {
                okCount++;
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
        assertThat(okCount).isEqualTo(11);
        System.out.printf("[MySqlAiExecutionTest] TC-AI 在 MySQL (%s) 上运行完成：80 个通过，0 个失败%n", targetDbName);
    }

    @Test
    void aiCallFrameworkConstraintsPassOnRealMySql() throws Exception {
        String summary = AiCallFrameworkConstraintVerification.verifyAll(mysqlDataSource);
        assertThat(summary).contains("V12 ai_cache 与 ai_call_log 物理约束反向核对全部通过");
        System.out.println("[MySqlAiExecutionTest] " + summary);
    }

    @Test
    void concurrentEightThreadsSameFingerprintAndMixedCallsPassUnderMySqlRepeatableRead() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(conn.getTransactionIsolation())
                    .as("MySQL InnoDB 默认隔离级别须为 REPEATABLE_READ")
                    .isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
        }
        String summary = AiRuntimeTest.verifyConcurrentAiCacheAndLogs(
                mysqlDataSource,
                "MySQL(" + targetDbName + ")"
        );
        assertThat(summary).contains("并发缓存竞争与混合成功失败留痕核对全部通过");
        System.out.println("[MySqlAiExecutionTest] " + summary);
    }

    @Test
    void singleConnectionCallDualPathQuoteLocationSavepointAndRollbackPassOnRealMySqlInnoDb() throws Exception {
        String summary = AiRuntimeTest.verifySingleConnectionCallAndQuoteLocation(
                mysqlDataSource,
                "MySQL(" + targetDbName + ")"
        );
        assertThat(summary).contains("单连接 AI 调用、双路径引文定位、Savepoint 并发保护与回滚核对全部通过");
        System.out.println("[MySqlAiExecutionTest] " + summary);
    }
}
