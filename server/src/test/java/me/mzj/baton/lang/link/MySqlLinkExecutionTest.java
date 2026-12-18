package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.execution.ExecutionPlanApiException;
import me.mzj.baton.execution.ExecutionPlanService;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.typelibrary.TypeLibraryLock;
import me.mzj.baton.typelibrary.TypeLibraryService;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.CrossModuleExecutionConcurrencyVerifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertSame;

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

    @Test
    void executionPlanServiceEndToEndV9RollbackAndCrossModuleConcurrencyPassOnRealMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNodeFactory nf = JsonNodeFactory.instance;

        TypeLibraryLock sharedLock = new TypeLibraryLock();
        TypeLibraryService typeService = new TypeLibraryService(mysqlDataSource, sharedLock);
        ExecutionPlanService execService = new ExecutionPlanService(mysqlDataSource, sharedLock);
        assertSame(typeService.sharedLock(), execService.sharedLock());
        assertThat(sharedLock.isFair()).isTrue();

        try (Connection conn = mysqlDataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        // 1. 导入定稿 samples.json + goal.json（共 18 个样例类型），端到端验证 preview / prepare / list / detail / plan
        Path samplesDir = findRepoRoot().resolve("docs/design/types");
        List<String> allEntries = new ArrayList<>();
        for (String fileName : List.of("samples.json", "goal.json")) {
            String raw = Files.readString(samplesDir.resolve(fileName), StandardCharsets.UTF_8);
            ObjectNode prevReq = nf.objectNode();
            prevReq.put("text", raw);
            ObjectNode prevResp = typeService.previewImport(mapper.writeValueAsBytes(prevReq));
            ObjectNode impReq = nf.objectNode();
            impReq.put("text", raw);
            impReq.set("preview", prevResp);
            typeService.confirmImport(mapper.writeValueAsBytes(impReq));
            ObjectNode finReq = nf.objectNode();
            finReq.put("design", prevResp.get("design").asText());
            ObjectNode finResp = typeService.finalizeDesign(mapper.writeValueAsBytes(finReq));
            assertThat(finResp.path("finalized").asBoolean()).isTrue();
            for (JsonNode v : finResp.get("versions")) {
                allEntries.add(v.get("identifier").asText() + "@" + v.get("version").asInt());
            }
        }
        assertThat(allEntries).hasSize(18);

        // 2. 65 字符合法 stage 在 MySQL InnoDB 严格模式下报 409 STORAGE_CONFLICT 且整单回滚零 run_ident 消耗
        ObjectNode msPreview = execService.preview(
                "{\"entry_type\":\"def/sample/param/milestone@1\"}".getBytes(StandardCharsets.UTF_8));
        String msOriginalPlanJson = msPreview.get("plan_json").asText();
        String stage65 = "s" + "a".repeat(64);
        ObjectNode tooLongReq = buildPreparePayload(nf, stage65, "def/sample/param/milestone@1", msOriginalPlanJson);
        assertThatThrownBy(() -> execService.prepare(mapper.writeValueAsBytes(tooLongReq)))
                .isInstanceOf(ExecutionPlanApiException.class)
                .satisfies(ex -> {
                    ExecutionPlanApiException apiEx = (ExecutionPlanApiException) ex;
                    assertThat(apiEx.status().value()).isEqualTo(409);
                    assertThat(apiEx.errorCode()).isEqualTo("STORAGE_CONFLICT");
                });
        assertThat(queryCount("run_ident")).isZero();
        assertThat(queryCount("run_execution")).isZero();
        assertThat(queryCount("run_plan")).isZero();

        // 3. 18 个样例类型逐一 preview + prepare + detail + plan，首个分配标识严格从 r01 开始
        for (int i = 0; i < allEntries.size(); i++) {
            String entry = allEntries.get(i);
            ObjectNode prev = execService.preview(
                    ("{\"entry_type\":\"" + entry + "\"}").getBytes(StandardCharsets.UTF_8));
            assertThat(prev.get("linked").asBoolean()).isTrue();
            String planJson = prev.get("plan_json").asText();
            ObjectNode prep = execService.prepare(mapper.writeValueAsBytes(
                    buildPreparePayload(nf, "mysql_s" + (i + 1), entry, planJson)));
            String expectedId = String.format("r%02d", i + 1);
            assertThat(prep.path("execution").path("execution_id").asText()).isEqualTo(expectedId);
            assertThat(execService.getExecutionPlan(expectedId).get("plan_json").asText()).isEqualTo(planJson);
        }
        assertThat(execService.listExecutions(null).get("executions")).hasSize(18);

        // 4. MySQL DATETIME 列字面时间在不同 JVM 默认时区下零偏移
        String milestoneExecId = findExecutionIdByEntry(execService, "def/sample/param/milestone@1");
        try (Connection conn = mysqlDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("UPDATE run_execution SET created_at = '2026-08-09 10:11:12', "
                    + "updated_at = '2026-08-09 10:11:13' WHERE ident = '" + milestoneExecId + "'");
            stmt.executeUpdate("UPDATE run_plan SET created_at = '2026-08-09 10:11:14' "
                    + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = '" + milestoneExecId + "')");
        }
        TimeZone origTz = TimeZone.getDefault();
        try {
            for (String tzId : List.of("UTC", "Asia/Shanghai", "America/Los_Angeles")) {
                TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                ObjectNode p = execService.getExecutionPlan(milestoneExecId);
                assertThat(p.path("execution").path("created_at").asText()).isEqualTo("2026-08-09T10:11:12");
                assertThat(p.path("execution").path("updated_at").asText()).isEqualTo("2026-08-09T10:11:13");
                assertThat(p.path("plan_created_at").asText()).isEqualTo("2026-08-09T10:11:14");
            }
        } finally {
            TimeZone.setDefault(origTz);
        }

        // 5. V9 快照不可变：person@1 标为不再推荐 + person@2 级联升出 milestone@2 + 作废原执行后，plan_json 逐字节不变
        typeService.deprecateVersion("{\"name\":\"def/sample/basic/person@1\"}".getBytes(StandardCharsets.UTF_8));
        typeService.createDesign("{\"name\":\"MySQL_V9人员升版\"}".getBytes(StandardCharsets.UTF_8));
        ObjectNode draftResp = typeService.createDraft(
                "{\"design\":\"MySQL_V9人员升版\",\"identifier\":\"def/sample/basic/person\"}"
                        .getBytes(StandardCharsets.UTF_8));
        ObjectNode updatedPerson = draftResp.get("entry").deepCopy();
        updatedPerson.put("description", "MySQL 二版人员说明");
        ObjectNode saveReq = nf.objectNode();
        saveReq.put("design", "MySQL_V9人员升版");
        saveReq.set("entry", updatedPerson);
        typeService.saveDraft(mapper.writeValueAsBytes(saveReq));
        ObjectNode finPerson = typeService.finalizeDesign(
                "{\"design\":\"MySQL_V9人员升版\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(finPerson.path("finalized").asBoolean()).isTrue();

        ObjectNode ms2Prev = execService.preview(
                "{\"entry_type\":\"def/sample/param/milestone@2\"}".getBytes(StandardCharsets.UTF_8));
        ObjectNode ms2Prep = execService.prepare(mapper.writeValueAsBytes(
                buildPreparePayload(nf, "mysql_ms2", "def/sample/param/milestone@2", ms2Prev.get("plan_json").asText())));
        String r19Id = ms2Prep.path("execution").path("execution_id").asText();
        assertThat(r19Id).isEqualTo("r19");

        JsonNode curDetail = execService.getExecutionDetail(milestoneExecId).get("execution");
        ObjectNode voidReq = nf.objectNode();
        voidReq.put("execution_id", milestoneExecId);
        voidReq.put("superseded_by", r19Id);
        ObjectNode expCur = nf.objectNode();
        expCur.put("stage", curDetail.get("stage").asText());
        expCur.put("entry_type", "def/sample/param/milestone@1");
        expCur.put("status", "已就绪");
        voidReq.set("expected_current", expCur);
        ObjectNode voided = execService.voidExecution(mapper.writeValueAsBytes(voidReq));
        assertThat(voided.path("execution").path("outcome").asText()).isEqualTo("已作废");

        ObjectNode afterVoidPlan = execService.getExecutionPlan(milestoneExecId);
        assertThat(afterVoidPlan.get("plan_json").asText()).isEqualTo(msOriginalPlanJson);

        // 6. 跨模块共享公平锁并发读写实测
        String concSummary = CrossModuleExecutionConcurrencyVerifier.verify(
                mysqlDataSource,
                CrossModuleExecutionConcurrencyVerifier.directServiceClient(typeService, execService),
                10,
                "MySQL(" + targetDbName + ")"
        );
        assertThat(concSummary).contains("零撕裂、零异常、标识严格连续唯一、快照 100% 逐字节不变");
        System.out.println("[MySqlLinkExecutionTest] " + concSummary);
    }

    private static ObjectNode buildPreparePayload(
            JsonNodeFactory nf,
            String stage,
            String entryType,
            String planJson
    ) {
        ObjectNode req = nf.objectNode();
        req.put("stage", stage);
        req.put("entry_type", entryType);
        ObjectNode exp = nf.objectNode();
        exp.put("entry_type", entryType);
        exp.put("plan_json", planJson);
        req.set("expected_preview", exp);
        return req;
    }

    private static String findExecutionIdByEntry(ExecutionPlanService execService, String entryType) {
        for (JsonNode item : execService.listExecutions(null).get("executions")) {
            if (entryType.equals(item.get("entry_type").asText())) {
                return item.get("execution_id").asText();
            }
        }
        throw new IllegalStateException("未找到入口类型的执行记录: " + entryType);
    }

    private static long queryCount(String table) throws SQLException {
        try (Connection conn = mysqlDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("docs/design/types"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("未找到包含 docs/design/types 的仓库根目录");
    }
}
