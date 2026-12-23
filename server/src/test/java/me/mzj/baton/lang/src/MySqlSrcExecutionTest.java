package me.mzj.baton.lang.src;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.SrcCapabilities;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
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
    void tcSrcLocAll39CasesPassMatchCanonicalKeyOrderAndRoundtripReadDocOnRealMySql() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        SrcCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlSrcExecutionTest.class.getResourceAsStream("/lang/TC-SRC-LOC.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-SRC-LOC");
        assertThat(group.cases()).hasSize(39);

        CaseRunner runner = new CaseRunner(registry);
        SrcRuntimeService liveMySqlSrcService = new SrcRuntimeService(mysqlDataSource);
        int okCaseCount = 0;
        try {
            for (CaseGroupFile.CaseItem item : group.cases()) {
                CaseRunner.CaseRunResult result = runner.runCase(item);
                assertThat(result.passed())
                        .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                        .isTrue();
                assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                        .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

                if (item.expect().has("ok")) {
                    okCaseCount++;
                    String eid = item.input().path("execution_id").asText();
                    String expectedQuote = item.input().path("quote").asText();
                    String position = result.actualResponse().path("ok").path("position").asText();

                    // 1. 直接在同一真实 MySQL 会话已预置数据行上读取定位位置切片
                    MaterialReadResult liveRead = liveMySqlSrcService.readDoc(eid, position);
                    assertThat(liveRead.text())
                            .as("MySQL (" + targetDbName + ") 正例 " + item.id() + " 同一会话直读切片须与 quote 逐字一致")
                            .isEqualTo(expectedQuote);

                    // 2. 通过绑定同一真实 MySQL 临时库的 src.read_doc 能力往返读取定位位置
                    ObjectNode readInput = JsonNodeFactory.instance.objectNode();
                    if (item.input().has("state")) {
                        readInput.set("state", item.input().get("state").deepCopy());
                    }
                    readInput.put("execution_id", eid);
                    readInput.put("position", position);
                    JsonNode readResp = registry.newCallContext().call(SrcCapabilities.READ_DOC, readInput);
                    assertThat(readResp.has("ok")).isTrue();
                    assertThat(readResp.path("ok").path("text").asText())
                            .as("MySQL (" + targetDbName + ") 正例 " + item.id() + " src.read_doc 读回切片须与 quote 逐字一致")
                            .isEqualTo(expectedQuote);
                }
            }
        } finally {
            try (Connection conn = mysqlDataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            }
        }
        assertThat(okCaseCount).isEqualTo(11);
        System.out.printf(
                "[MySqlSrcExecutionTest] TC-SRC-LOC 在 MySQL (%s) 上运行完成：39 个通过（11 个正例往返核对一致），0 个失败%n",
                targetDbName
        );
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
