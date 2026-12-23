package me.mzj.baton.lang.prob;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.ProbCapabilities;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.state.ProbStateExpectation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 4.4 完整验证：
 * <ul>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-PROB} 全部 123 条用例（含全部 6 个 {@code prob.*} 能力、
 *       {@code R3}/{@code R7}/{@code G4} 语义、输出固定键序逐字节核对与 {@link ProbStateExpectation} 后状态核对）；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link RunProblemConstraintVerification#verifyAll(DataSource, String)} 验证
 *       {@code V11} 三表与两条受阻外键全部 21 条命名约束与 17 列非主键非空物理约束；</li>
 *   <li>在真实 MySQL InnoDB 上执行场景 A、B、C 三场景行锁并发写与 {@code G4} 串行等价验证。</li>
 * </ul>
 */
@Tag("mysql")
class MySqlProbExecutionTest {

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlProbExecutionTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @Test
    void tcProbAll123CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        ProbCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlProbExecutionTest.class.getResourceAsStream("/lang/TC-PROB.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(123);

        CaseRunner runner = new CaseRunner(registry);
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            if (ProbCapabilities.TABLE_CONFIG.equals(item.capability())) {
                assertThat(ProbStateExpectation.verifyTableConfigResponse(item.input(), result.actualResponse()))
                        .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " prob.table_config 响应结构与固定键序核对失败")
                        .isEmpty();
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
        System.out.printf("[MySqlProbExecutionTest] TC-PROB 在 MySQL (%s) 上运行完成：123 个通过，0 个失败%n", targetDbName);
    }

    @Test
    void runProblemConstraintsPassOnRealMySql() throws Exception {
        String summary = RunProblemConstraintVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL V11 问题记录三表与受阻外键物理约束反向核对全部通过");
        System.out.println("[MySqlProbExecutionTest] " + summary);
    }

    @Test
    void concurrentThreeScenariosMaintainRowLockIsolationAndG4SerializabilityOnRealMySql() throws Exception {
        String summary = ProbRuntimeTest.verifyThreeConcurrentScenarios(
                mysqlDataSource,
                "MySQL(" + targetDbName + ")"
        );
        assertThat(summary).contains("三场景问题记录与字段联动行锁并发核对全部通过");
        System.out.println("[MySqlProbExecutionTest] " + summary);
    }
}
