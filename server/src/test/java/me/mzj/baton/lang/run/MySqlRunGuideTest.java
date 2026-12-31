package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.unit.RunAnnotationConstraintVerification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单与严格模式）上的步骤 6.2
 * 完整集成与并发互斥验证（获批方案第四章第 1/4 层）：
 * <ol>
 *   <li>在真实 MySQL InnoDB 连接上执行 {@link RunAnnotationConstraintVerification#verifyAll} 全套物理约束反向核对；</li>
 *   <li>将 {@link AiCapabilities}、{@link UnitCapabilities} 与 {@link RunCapabilities} 注入清理 {@code type_*}、
 *       {@code run_*}（含 {@code run_annotation} / {@code run_annotation_evidence}）与 {@code ai_*} 表的 MySQL
 *       {@code SandboxDatabaseProvider}，通过同源 {@link CaseRunner} 跑通 {@code TC-RUN-GUIDE.json} 全量 93 条用例
 *       （6 + 1 + 26 + 32 + 28），逐条核对后状态 11 项强不变量与 {@link CanonicalJsonPrinter} 规范键序逐字节一致；</li>
 *   <li>两组真实 MySQL InnoDB 行锁并发互斥实测：
 *       ① 双线程 {@link CyclicBarrier} 并发 {@code run.answer_local} 竞争同一显式 {@code problem_id = "p1"}
 *         （严格 1 胜完结至 {@code 已结束 / 完成}，1 败报 {@code EXECUTION_STATE_INVALID} 或
 *         {@code PROBLEM_NOT_AWAITING_GUIDE}，零多余补充文档与零多余注解残留）；
 *       ② 双线程 {@link CyclicBarrier} 并发 {@code run.mark_missing_temp} 竞争同一显式 {@code problem_id = "p1"}
 *         （严格 1 胜保持 {@code 执行中} 并置为 {@code "暂缺"}，1 败报 {@code PROBLEM_NOT_AWAITING_GUIDE}，零跨表撕裂）。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlRunGuideTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlRunGuideTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @AfterAll
    static void cleanUpTables() throws SQLException {
        if (mysqlDataSource != null) {
            try (Connection conn = mysqlDataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
        }
    }

    public static DbCapabilities.SandboxSession openCleanMySqlGuideSession(boolean seedBuiltins) throws SQLException {
        try (Connection conn = mysqlDataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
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
                // 下一次 openCleanMySqlGuideSession 或 @AfterAll 时统一清理
            }
        };
    }

    // =========================================================================
    // 1. 真实 MySQL InnoDB 上 V14 run_annotation 全套物理约束反向核对
    // =========================================================================

    @Test
    void v14RunAnnotationPhysicalConstraintsMatchH2OnRealMySqlInnoDb() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(queryText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
            String summary = RunAnnotationConstraintVerification.verifyAll(
                    conn,
                    "MySQL (" + targetDbName + ")"
            );
            assertThat(summary).contains("物理约束反向核对全部通过");
            System.out.println("[MySqlRunGuideTest] " + summary);
        }
    }

    // =========================================================================
    // 2. TC-RUN-GUIDE 全量 93 条用例同源 CaseRunner 核对（11 项强不变量 + 规范键序）
    // =========================================================================

    @Test
    void tcRunGuideAll93CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        AiCapabilities.registerAll(builder, MySqlRunGuideTest::openCleanMySqlGuideSession);
        UnitCapabilities.registerAll(builder, MySqlRunGuideTest::openCleanMySqlGuideSession);
        RunCapabilities.registerAll(builder, MySqlRunGuideTest::openCleanMySqlGuideSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlRunGuideTest.class.getResourceAsStream("/lang/TC-RUN-GUIDE.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(93);

        CaseRunner runner = new CaseRunner(registry);
        Map<String, Integer> byCap = new HashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(byCap)
                .containsEntry(AiCapabilities.CALL, 6)
                .containsEntry(AiCapabilities.CALL_SEQUENCE, 1)
                .containsEntry(UnitCapabilities.GUIDE_QUESTION, 26)
                .containsEntry(RunCapabilities.ANSWER_LOCAL, 32)
                .containsEntry(RunCapabilities.MARK_MISSING_TEMP, 28);
        System.out.printf(
                "[MySqlRunGuideTest] TC-RUN-GUIDE 在 MySQL (%s) 上运行完成：93 个全部通过（6 + 1 + 26 + 32 + 28），0 失败%n",
                targetDbName
        );
    }

    // =========================================================================
    // 2b. TC-RUN-END 全量 32 条用例在真实 MySQL InnoDB 上同源 CaseRunner 核对及与 H2 后状态逐字节对等
    // =========================================================================

    @Test
    void tcRunEndAll32CasesPassAndMatchH2PostStateByteForByteOnRealMySql() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        AiCapabilities.registerAll(builder, MySqlRunGuideTest::openCleanMySqlGuideSession);
        UnitCapabilities.registerAll(builder, MySqlRunGuideTest::openCleanMySqlGuideSession);
        RunCapabilities.registerAll(builder, MySqlRunGuideTest::openCleanMySqlGuideSession);
        CapabilityRegistry mysqlRegistry = builder.build();
        CapabilityRegistry h2Registry = DefaultCapabilities.registry();

        CaseGroupFile group;
        try (InputStream in = MySqlRunGuideTest.class.getResourceAsStream("/lang/TC-RUN-END.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(32);

        CaseRunner mysqlRunner = new CaseRunner(mysqlRegistry);
        CaseRunner h2Runner = new CaseRunner(h2Registry);
        Map<String, Integer> byCap = new HashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);

            CaseRunner.CaseRunResult mysqlRes = mysqlRunner.runCase(item);
            assertThat(mysqlRes.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + mysqlRes.failureReason())
                    .isTrue();
            CaseRunner.CaseRunResult h2Res = h2Runner.runCase(item);
            assertThat(h2Res.passed())
                    .as("H2 用例 " + item.id() + " 失败: " + h2Res.failureReason())
                    .isTrue();

            String expectedJson = CanonicalJsonPrinter.printJsonNode(item.expect());
            String mysqlRespJson = CanonicalJsonPrinter.printJsonNode(mysqlRes.actualResponse());
            String h2RespJson = CanonicalJsonPrinter.printJsonNode(h2Res.actualResponse());
            assertThat(mysqlRespJson)
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 响应须与期望逐字节一致")
                    .isEqualTo(expectedJson);
            assertThat(mysqlRespJson)
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 响应须与 H2 逐字节一致")
                    .isEqualTo(h2RespJson);

            CallContext mysqlCtx = mysqlRegistry.newCallContext();
            JsonNode mysqlRawOut = mysqlCtx.call(item.capability(), item.input());
            CallContext h2Ctx = h2Registry.newCallContext();
            JsonNode h2RawOut = h2Ctx.call(item.capability(), item.input());
            assertThat(CanonicalJsonPrinter.printJsonNode(mysqlRawOut))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(h2RawOut));

            JsonNode mysqlStates = mysqlCtx.attachments().get(RunCapabilities.STATE_ATTACHMENT);
            JsonNode h2States = h2Ctx.attachments().get(RunCapabilities.STATE_ATTACHMENT);
            assertThat(mysqlStates).as("MySQL 用例 " + item.id() + " 状态快照附件").isNotNull();
            assertThat(h2States).as("H2 用例 " + item.id() + " 状态快照附件").isNotNull();
            assertThat(CanonicalJsonPrinter.printJsonNode(mysqlStates.get("before")))
                    .as("用例 " + item.id() + " MySQL 与 H2 前置快照逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(h2States.get("before")));
            assertThat(CanonicalJsonPrinter.printJsonNode(mysqlStates.get("after")))
                    .as("用例 " + item.id() + " MySQL 与 H2 后置快照逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(h2States.get("after")));
        }

        assertThat(byCap)
                .containsEntry(RunCapabilities.EXECUTE, 4)
                .containsEntry(RunCapabilities.RESUME, 1)
                .containsEntry(RunCapabilities.ANSWER_LOCAL, 1)
                .containsEntry(RunCapabilities.ANSWER_WITH_IMPACT, 1)
                .containsEntry(RunCapabilities.MARK_MISSING_TEMP, 1)
                .containsEntry(RunCapabilities.CONFIRM_MISSING_TEMP, 24);
        System.out.printf(
                "[MySqlRunGuideTest] TC-RUN-END 在 MySQL (%s) 上运行完成：32 个全部通过且与 H2 前后状态逐字节一致%n",
                targetDbName
        );
    }

    // =========================================================================
    // 3. 并发双 run.answer_local 与并发双 run.mark_missing_temp 排他互斥与零残留实测
    // =========================================================================

    @Test
    void concurrentDualAnswerLocalAndDualMarkMissingTempAllowExactlyOneWinnerAndZeroResidueOnMySql()
            throws Exception {
        ObjectNode case16Input = loadCaseInput("TC-RUN-GUIDE-016");
        FakeAiScript ansScript = FakeAiScriptValidator.validate(case16Input.get("fake_ai"));
        String qText = case16Input.get("question_text").textValue();
        String aText = case16Input.get("answer_text").textValue();

        // 3.1 并发双 run.answer_local（显式 problem_id = "p1"）：胜者完结执行，败者报 EXECUTION_STATE_INVALID 或 PROBLEM_NOT_AWAITING_GUIDE
        for (int round = 1; round <= 5; round++) {
            openCleanMySqlGuideSession(true);
            ObjectNode before = GuideStateSeeder.seed(
                    mysqlDataSource, case16Input.get("state"), true, RunCapabilities.ANSWER_LOCAL
            );
            int beforeDocCount = before.path("material_docs").size();
            int beforeAnnCount = before.path("annotations").size();
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> err1 = new AtomicReference<>();
                AtomicReference<RunErrorCode> err2 = new AtomicReference<>();

                Future<AnswerRunResult> f1 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.answerLocal("r01", "p1", "is_member", qText, aText, null, null, ansScript);
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<AnswerRunResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.answerLocal("r01", "p1", "is_member", qText, aText, null, null, ansScript);
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                AnswerRunResult r1 = f1.get(30, TimeUnit.SECONDS);
                AnswerRunResult r2 = f2.get(30, TimeUnit.SECONDS);
                assertThat((r1 != null) ^ (r2 != null))
                        .as("round " + round + ": 并发双 run.answer_local 必须恰好 1 胜 1 负")
                        .isTrue();

                AnswerRunResult winner = r1 != null ? r1 : r2;
                RunErrorCode loserErr = r1 != null ? err2.get() : err1.get();
                assertThat(loserErr).isIn(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE
                );
                assertThat(winner.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                assertThat(winner.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);

                ObjectNode after = GuideStateExporter.read(mysqlDataSource);
                assertThat(after.path("material_docs")).hasSize(beforeDocCount + 1);
                assertThat(after.path("annotations")).hasSize(beforeAnnCount + 1);

                ObjectNode okResp = NF.objectNode();
                okResp.set("ok", GuideStateExporter.toAnswerRunResultJson(winner));
                assertThat(GuideStateExpectation.verify(
                        RunCapabilities.ANSWER_LOCAL,
                        NF.objectNode()
                                .put("execution_id", "r01")
                                .put("problem_id", "p1")
                                .put("asking_field", "is_member")
                                .put("question_text", qText)
                                .put("answer_text", aText),
                        okResp,
                        before,
                        after
                )).isEmpty();
            } finally {
                pool.shutdownNow();
            }
        }

        // 3.2 并发双 run.mark_missing_temp（显式 problem_id = "p1"）：胜者保持 '执行中' 置暂缺，败者报 PROBLEM_NOT_AWAITING_GUIDE
        ObjectNode case24Input = loadCaseInput("TC-RUN-GUIDE-024");
        FakeAiScript missScript = FakeAiScriptValidator.validate(case24Input.get("fake_ai"));
        String providedBy = case24Input.get("provided_by").textValue();
        String provideWhen = case24Input.get("provide_when").textValue();

        for (int round = 1; round <= 5; round++) {
            openCleanMySqlGuideSession(true);
            ObjectNode before = GuideStateSeeder.seed(
                    mysqlDataSource, case24Input.get("state"), true, RunCapabilities.MARK_MISSING_TEMP
            );
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> err1 = new AtomicReference<>();
                AtomicReference<RunErrorCode> err2 = new AtomicReference<>();

                Future<MarkMissingTempResult> f1 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.markMissingTemp(
                                "r01", "p1", providedBy, provideWhen, null, null, missScript
                        );
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<MarkMissingTempResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.markMissingTemp(
                                "r01", "p1", providedBy, provideWhen, null, null, missScript
                        );
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                MarkMissingTempResult r1 = f1.get(30, TimeUnit.SECONDS);
                MarkMissingTempResult r2 = f2.get(30, TimeUnit.SECONDS);
                assertThat((r1 != null) ^ (r2 != null))
                        .as("round " + round + ": 并发双 run.mark_missing_temp 必须恰好 1 胜 1 负")
                        .isTrue();

                MarkMissingTempResult winner = r1 != null ? r1 : r2;
                RunErrorCode loserErr = r1 != null ? err2.get() : err1.get();
                assertThat(loserErr).isEqualTo(RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE);
                assertThat(winner.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
                assertThat(winner.problem().outcome().label()).isEqualTo("暂缺");

                ObjectNode after = GuideStateExporter.read(mysqlDataSource);
                assertThat(after.path("annotations")).isEmpty();

                ObjectNode okResp = NF.objectNode();
                okResp.set("ok", GuideStateExporter.toMarkMissingTempResultJson(winner));
                assertThat(GuideStateExpectation.verify(
                        RunCapabilities.MARK_MISSING_TEMP,
                        NF.objectNode()
                                .put("execution_id", "r01")
                                .put("problem_id", "p1")
                                .put("provided_by", providedBy)
                                .put("provide_when", provideWhen),
                        okResp,
                        before,
                        after
                )).isEmpty();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static <T> Callable<T> awaitBarrierTask(CyclicBarrier barrier, Callable<T> task) {
        return () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return task.call();
        };
    }

    private static ObjectNode loadCaseInput(String caseId) throws Exception {
        try (InputStream in = MySqlRunGuideTest.class.getResourceAsStream("/lang/TC-RUN-GUIDE.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            for (CaseGroupFile.CaseItem item : group.cases()) {
                if (caseId.equals(item.id())) {
                    return (ObjectNode) item.input().deepCopy();
                }
            }
        }
        throw new IllegalArgumentException("未找到用例: " + caseId);
    }

    private static String queryText(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }
}
