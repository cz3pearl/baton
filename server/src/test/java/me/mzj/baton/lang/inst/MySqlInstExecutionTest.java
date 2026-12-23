package me.mzj.baton.lang.inst;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.InstCapabilities;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 4.2 完整验证：
 * <ul>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-INST} 全部 164 条用例（含全部 7 个 {@code inst.*} 能力、
 *       {@code R1}–{@code R3}/{@code R6}/{@code G2}–{@code G4} 语义、输出固定键序逐字节核对与 {@code InstStateExpectation} 后状态核对）；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link RunInstanceConstraintVerification#verifyAll(DataSource, String)} 验证五表 39 条命名约束与 25 列非空物理约束；</li>
 *   <li>在真实 MySQL InnoDB 上执行场景 A、B、C 三场景行锁并发写与标识列宽回滚验证。</li>
 * </ul>
 */
@Tag("mysql")
class MySqlInstExecutionTest {

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlInstExecutionTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @Test
    void tcInstAll164CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        InstCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlInstExecutionTest.class.getResourceAsStream("/lang/TC-INST.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(164);

        CaseRunner runner = new CaseRunner(registry);
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
        System.out.printf("[MySqlInstExecutionTest] TC-INST 在 MySQL (%s) 上运行完成：164 个通过，0 个失败%n", targetDbName);
    }

    @Test
    void runInstanceConstraintsPassOnRealMySql() throws Exception {
        String summary = RunInstanceConstraintVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL V10 五张运行表物理约束反向核对全部通过");
        System.out.println("[MySqlInstExecutionTest] " + summary);
    }

    @Test
    void concurrentThreeScenariosMaintainRowLockIsolationZeroExtraIdentAndZeroStaleTearingOnRealMySql()
            throws Exception {
        String summary = InstRuntimeTest.verifyThreeConcurrentScenarios(
                mysqlDataSource,
                "MySQL(" + targetDbName + ")"
        );
        assertThat(summary).contains("三场景并发写与标识列宽回滚核对全部通过");
        System.out.println("[MySqlInstExecutionTest] " + summary);
    }
}
