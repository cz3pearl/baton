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
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 3.1/3.2 完整验证：
 * <ul>
 *   <li>通过与 H2 同源的 {@code CaseRunner} 跑通 {@code TC-LINK-EXEC} 全部 68 条用例与 {@code TC-LINK} 全部 38 条用例
 *       （含 {@code state.corrupted_finalized} 真表落库读回、输出固定键序与前后状态核对）；</li>
 *   <li>在真实 MySQL InnoDB 上执行 {@link RunExecutionConstraintVerification} 全部唯一键、外键（含 V9/G3 物理删除拦截）、
 *       CHECK 状态机三值逻辑拦截及 65 字符列宽 {@code STORAGE_CONFLICT} 整单回滚零标识消耗实测。</li>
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
    void runExecutionConstraintsAndRollbackAtomicityPassOnRealMySql() throws Exception {
        String summary = RunExecutionConstraintVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL 运行表反向约束与回滚原子性核对全部通过");
        System.out.println("[MySqlLinkExecutionTest] " + summary);
    }
}
