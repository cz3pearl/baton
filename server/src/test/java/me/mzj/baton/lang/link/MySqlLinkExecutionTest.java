package me.mzj.baton.lang.link;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 3.1–3.3 完整验证：
 * <ul>
 *   <li>通过与 H2 同源的 {@code CaseRunner} 跑通 {@code TC-LINK-EXEC} 全部 68 条用例、{@code TC-LINK} 全部 38 条用例与
 *       {@code TC-PLAN} 全部 52 条用例（含 {@code state.corrupted_finalized} 与 {@code run_plan} 真表落库读回、输出固定键序与前后状态核对）；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link ExecutionPlanTest#verifyCrossCapabilityV9Immutability} 两条跨能力 V9 快照不可变串联实测；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link RunExecutionConstraintVerification} 全部唯一键、外键（含 {@code run_execution} 与 {@code run_plan}
 *       物理删除硬拦截证明 V9/G3）、CHECK 约束及 65 字符列宽 {@code STORAGE_CONFLICT} 整单回滚零标识消耗实测。</li>
 * </ul>
 */
@Tag("mysql")
class MySqlLinkExecutionTest {

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlLinkExecutionTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @Test
    void tcLinkExecAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LinkCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        MySqlTypeCatalogTest.runGroupOnMySql(builder, "TC-LINK-EXEC", targetDbName, "MySqlLinkExecutionTest");
    }

    @Test
    void tcLinkAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LinkCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        MySqlTypeCatalogTest.runGroupOnMySql(builder, "TC-LINK", targetDbName, "MySqlLinkExecutionTest");
    }

    @Test
    void tcPlanAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LinkCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        MySqlTypeCatalogTest.runGroupOnMySql(builder, "TC-PLAN", targetDbName, "MySqlLinkExecutionTest");
    }

    @Test
    void crossCapabilityV9PlanSnapshotImmutabilityPassesOnRealMySql() throws Exception {
        ExecutionPlanTest.verifyCrossCapabilityV9Immutability(mysqlDataSource, "MySQL(" + targetDbName + ")");
        System.out.println("[MySqlLinkExecutionTest] MySQL (" + targetDbName + ") 两条跨能力 V9 计划快照不可变串联验证通过");
    }

    @Test
    void runExecutionConstraintsAndRollbackAtomicityPassOnRealMySql() throws Exception {
        String summary = RunExecutionConstraintVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL 运行表反向约束与回滚原子性核对全部通过");
        System.out.println("[MySqlLinkExecutionTest] " + summary);
    }
}
