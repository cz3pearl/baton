package me.mzj.baton.lang.src;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.SrcCapabilities;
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
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 4.1 完整验证：
 * <ul>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-SRC} 全部 82 条用例（含四字节增补平面 {@code utf8mb4} 存取、
 *       1-based Unicode 码点闭区间切片、输出固定键序逐字节核对与 {@code SrcStateExpectation} 后状态核对）；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link RunMaterialDocConstraintVerification} 全部 8 项物理约束反向验证；</li>
 *   <li>在真实 MySQL InnoDB 上验证同执行多线程 {@code FOR UPDATE} 行锁并发登记 {@code doc_no} 连续唯一且零死锁。</li>
 * </ul>
 */
@Tag("mysql")
class MySqlSrcExecutionTest {

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlSrcExecutionTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @Test
    void tcSrcAll82CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        SrcCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlSrcExecutionTest.class.getResourceAsStream("/lang/TC-SRC.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(82);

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
        System.out.printf("[MySqlSrcExecutionTest] TC-SRC 在 MySQL (%s) 上运行完成：82 个通过，0 个失败%n", targetDbName);
    }

    @Test
    void runMaterialDocConstraintsPassOnRealMySql() throws Exception {
        String summary = RunMaterialDocConstraintVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL run_material_doc 物理约束反向核对全部通过");
        System.out.println("[MySqlSrcExecutionTest] " + summary);
    }

    @Test
    void concurrentRegisterDocAllocatesContiguousDocNumbersUnderInnoDbRowLockOnRealMySql() throws Exception {
        String summary = SrcRuntimeTest.verifyConcurrentRegisterDoc(
                mysqlDataSource,
                16,
                8,
                "MySQL(" + targetDbName + ")"
        );
        assertThat(summary).contains("并发登记严格连续唯一");
        System.out.println("[MySqlSrcExecutionTest] " + summary);
    }
}
