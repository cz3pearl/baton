package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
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
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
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
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单与严格模式）上的步骤 6.3
 * 影响范围判定与重新生成完整集成测试：
 * <ol>
 *   <li>在真实 MySQL InnoDB 连接上执行 {@link RunAnnotationConstraintVerification#verifyAll}，核验 {@code V14}
 *       {@code run_annotation}（{@code NO_PROPAGATE} / {@code PROPAGATED}、{@code uk_run_annotation_exec_doc}）
 *       与 {@code run_annotation_evidence} 物理约束与 H2 完全一致；</li>
 *   <li>将 {@link AiCapabilities}、{@link UnitCapabilities} 与 {@link RunCapabilities} 注入清理全量 {@code type_*}、
 *       {@code run_*}、{@code ai_*} 表的 MySQL {@code SandboxDatabaseProvider}，通过同源 {@link CaseRunner} 跑通
 *       {@code TC-RUN-IMPACT.json} 全量 77 条封板用例（10 + 2 + 3 + 3 + 28 + 31），逐条核对后状态 11 项强不变量、
 *       {@link CanonicalJsonPrinter} 规范键序以及与 H2 执行后导出状态逐字节完全一致（含 {@code STORAGE_CONFLICT} 回滚与调用期留痕）；</li>
 *   <li>真实 MySQL InnoDB 行锁并发互斥实测：5 轮双线程 {@link CyclicBarrier} 并发 {@code run.answer_with_impact}
 *       竞争同一上浮传递场景（严格 1 胜完结并落表 {@code PROPAGATED} 注解与依据行，1 败报 {@code EXECUTION_STATE_INVALID}
 *       或 {@code PROBLEM_NOT_AWAITING_GUIDE}，零多余补充文档与零多余注解残留）。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlRunImpactTest {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlRunImpactTest");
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

    public static DbCapabilities.SandboxSession openCleanMySqlImpactSession(boolean seedBuiltins) throws SQLException {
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
                // 下一次 openCleanMySqlImpactSession 或 @AfterAll 时统一清理
            }
        };
    }

    // =========================================================================
    // 1. 真实 MySQL InnoDB 上 V14 run_annotation / run_annotation_evidence 全套物理约束反向核对
    // =========================================================================

    @Test
    void v14RunAnnotationAndEvidencePhysicalConstraintsMatchH2OnRealMySqlInnoDb() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(queryText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
            String summary = RunAnnotationConstraintVerification.verifyAll(
                    conn,
                    "MySQL (" + targetDbName + ")"
            );
            assertThat(summary).contains("物理约束反向核对全部通过");
            System.out.println("[MySqlRunImpactTest] " + summary);
        }
    }

    // =========================================================================
    // 2. TC-RUN-IMPACT 全量 77 条用例同源 CaseRunner 回归及与 H2 后状态逐字节对等核验
    // =========================================================================

    @Test
    void tcRunImpactAll77CasesPassAndMatchH2PostStateByteForByteOnRealMySql() throws Exception {
        CapabilityRegistry.Builder mysqlBuilder = CapabilityRegistry.builder();
        AiCapabilities.registerAll(mysqlBuilder, MySqlRunImpactTest::openCleanMySqlImpactSession);
        UnitCapabilities.registerAll(mysqlBuilder, MySqlRunImpactTest::openCleanMySqlImpactSession);
        RunCapabilities.registerAll(mysqlBuilder, MySqlRunImpactTest::openCleanMySqlImpactSession);
        CapabilityRegistry mysqlRegistry = mysqlBuilder.build();

        CapabilityRegistry.Builder h2Builder = CapabilityRegistry.builder();
        AiCapabilities.registerAll(h2Builder, H2SandboxDatabase::open);
        UnitCapabilities.registerAll(h2Builder, H2SandboxDatabase::open);
        RunCapabilities.registerAll(h2Builder, H2SandboxDatabase::open);
        CapabilityRegistry h2Registry = h2Builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlRunImpactTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(77);

        CaseRunner mysqlRunner = new CaseRunner(mysqlRegistry);
        CaseRunner h2Runner = new CaseRunner(h2Registry);

        Map<String, Integer> byCap = new HashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);

            CaseRunner.CaseRunResult mysqlRes = mysqlRunner.runCase(item);
            assertThat(mysqlRes.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + mysqlRes.failureReason())
                    .isTrue();
            String mysqlRespCanon = CanonicalJsonPrinter.printJsonNode(mysqlRes.actualResponse());
            assertThat(mysqlRespCanon)
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与 expect 逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            CaseRunner.CaseRunResult h2Res = h2Runner.runCase(item);
            assertThat(h2Res.passed()).isTrue();
            assertThat(mysqlRespCanon)
                    .as("MySQL 与 H2 在用例 " + item.id() + " 上的响应规范 JSON 须逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(h2Res.actualResponse()));

            // 针对 unit.impact_scope 与 run.answer_with_impact（含 STORAGE_CONFLICT 回滚与调用期留痕）逐字节比对 MySQL 与 H2 后状态
            if (UnitCapabilities.IMPACT_SCOPE.equals(item.capability())
                    || RunCapabilities.ANSWER_WITH_IMPACT.equals(item.capability())) {
                var mysqlCtx = mysqlRegistry.newCallContext();
                mysqlCtx.call(item.capability(), item.input());
                var h2Ctx = h2Registry.newCallContext();
                h2Ctx.call(item.capability(), item.input());

                String attachKey = UnitCapabilities.IMPACT_SCOPE.equals(item.capability())
                        ? "unit.state"
                        : "run.state";
                assertThat(CanonicalJsonPrinter.printJsonNode(mysqlCtx.attachments().get(attachKey)))
                        .as("MySQL 与 H2 在用例 " + item.id() + " 上的前后运行态导出须逐字节完全一致")
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(h2Ctx.attachments().get(attachKey)));
            }
        }

        assertThat(byCap)
                .hasSize(6)
                .containsEntry(AiCapabilities.CALL, 10)
                .containsEntry(AiCapabilities.CALL_SEQUENCE, 2)
                .containsEntry(UnitCapabilities.COMPOSITE_FIELD, 3)
                .containsEntry(UnitCapabilities.LIST_FIELD, 3)
                .containsEntry(UnitCapabilities.IMPACT_SCOPE, 28)
                .containsEntry(RunCapabilities.ANSWER_WITH_IMPACT, 31);
        System.out.printf(
                "[MySqlRunImpactTest] TC-RUN-IMPACT 在 MySQL (%s) 上运行完成：77 个全部通过（10 + 2 + 3 + 3 + 28 + 31），0 失败%n",
                targetDbName
        );
    }

    // =========================================================================
    // 3. 并发双 run.answer_with_impact（PROPAGATED 上浮重建）InnoDB 行锁排他互斥与零残留实测
    // =========================================================================

    @Test
    void concurrentDualAnswerWithImpactAllowsExactlyOneWinnerAndZeroResidueOnMySql() throws Exception {
        ObjectNode case26Input = loadCaseInput("TC-RUN-IMPACT-026");
        FakeAiScript ansScript = FakeAiScriptValidator.validate(case26Input.get("fake_ai"));
        String qText = case26Input.get("question_text").textValue();
        String aText = case26Input.get("answer_text").textValue();

        for (int round = 1; round <= 5; round++) {
            openCleanMySqlImpactSession(true);
            ObjectNode before = GuideStateSeeder.seed(
                    mysqlDataSource, case26Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT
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
                        return runService.answerWithImpact(
                                "r01", "p2", "is_member", qText, aText, null, null, ansScript
                        );
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<AnswerRunResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.answerWithImpact(
                                "r01", "p2", "is_member", qText, aText, null, null, ansScript
                        );
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                AnswerRunResult r1 = f1.get(30, TimeUnit.SECONDS);
                AnswerRunResult r2 = f2.get(30, TimeUnit.SECONDS);
                assertThat((r1 != null) ^ (r2 != null))
                        .as("round " + round + ": 并发双 run.answer_with_impact 必须恰好 1 胜 1 负")
                        .isTrue();

                AnswerRunResult winner = r1 != null ? r1 : r2;
                RunErrorCode loserErr = r1 != null ? err2.get() : err1.get();
                assertThat(loserErr).isIn(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE
                );
                assertThat(winner.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                assertThat(winner.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
                assertThat(winner.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.PROPAGATED);
                assertThat(winner.annotation().evidencePositions()).containsExactly("src/d2/7~35");

                ObjectNode after = GuideStateExporter.read(mysqlDataSource);
                assertThat(after.path("material_docs")).hasSize(beforeDocCount + 1);
                assertThat(after.path("annotations")).hasSize(beforeAnnCount + 1);

                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryInt(conn, "SELECT COUNT(*) FROM run_annotation")).isEqualTo(1);
                    assertThat(queryInt(conn, "SELECT COUNT(*) FROM run_annotation_evidence")).isEqualTo(1);
                }

                ObjectNode okResp = NF.objectNode();
                okResp.set("ok", GuideStateExporter.toAnswerRunResultJson(winner));
                assertThat(GuideStateExpectation.verify(
                        RunCapabilities.ANSWER_WITH_IMPACT,
                        NF.objectNode()
                                .put("execution_id", "r01")
                                .put("problem_id", "p2")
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
    }

    private static <T> Callable<T> awaitBarrierTask(CyclicBarrier barrier, Callable<T> task) {
        return () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return task.call();
        };
    }

    private static ObjectNode loadCaseInput(String caseId) throws Exception {
        try (InputStream in = MySqlRunImpactTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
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

    private static int queryInt(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }
}
