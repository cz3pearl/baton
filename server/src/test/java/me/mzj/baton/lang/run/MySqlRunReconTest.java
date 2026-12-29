package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.ReconStateExpectation;
import me.mzj.baton.lang.run.state.ReconStateExporter;
import me.mzj.baton.lang.run.state.ReconStateSeeder;
import me.mzj.baton.lang.unit.RunUnassignedConstraintVerification;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单与严格模式）上的步骤 5.8
 * 完整集成与并发验证（获批方案第六章 6.3 节）：
 * <ol>
 *   <li>在真实 MySQL InnoDB 连接上执行 {@link RunUnassignedConstraintVerification#verifyAll} 全套物理约束反向核对；</li>
 *   <li>将 {@link UnitCapabilities} 与 {@link RunCapabilities} 注入清理 {@code type_*}、{@code run_*}（含 {@code run_unassigned}）
 *       与 {@code ai_*} 表的 MySQL {@code SandboxDatabaseProvider}，通过同源 {@link CaseRunner} 跑通 {@code TC-RUN-RECON.json}
 *       全量 86 条用例（29 条 {@code unit.reconstruct} + 36 条 {@code run.execute} + 21 条 {@code run.resume}），
 *       同时核对 {@link ReconStateExpectation} 十项后状态强不变量与 {@link CanonicalJsonPrinter} 规范键序一致；</li>
 *   <li>三组真实 MySQL 并发互斥与一致性快照实测：
 *       ① 双线程 {@link CyclicBarrier} 并发 {@code run.execute} 竞争同一 {@code "已就绪"} 执行（1 胜 1 报
 *         {@code EXECUTION_STATE_INVALID}，零多余文档与 {@code run_ident} 残留）；
 *       ② 双线程并发 {@code run.resume} 竞争同一 {@code "执行中"} 执行（覆盖完结态与暂停态双分支：串行化零死锁、
 *         不重复执行校验或还原检查、不重复生成 {@code "未归属"} 问题）；
 *       ③ 并发写线程 {@code run.resume}（含下层矛盾作废重建 {@code r02 -> r03}、上层回退处理中重做还原检查、
 *         未归属消去与根级上报）与高频读线程 {@link RunRuntimeService#getState} / {@link ReconStateExporter#read}
 *         在 {@code REPEATABLE_READ} 一致性快照下零跨表撕裂。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlRunReconTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String CONC_CHILD_PAIR_V1 = """
            {
              "identifier": "def/mysql_recon/child_pair",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发子配额",
              "sentence": "下限{low}至上限{high}。",
              "fields": [
                { "identifier": "low", "name": "下限", "quantity": "必填", "type": "def/core/number", "description": "区间下限" },
                { "identifier": "high", "name": "上限", "quantity": "必填", "type": "def/core/number", "description": "区间上限" }
              ],
              "type_checks": [
                { "scope": "本身", "form": "表达式", "content": "{low} 不高于 {high}" }
              ]
            }
            """;

    private static final String CONC_ROOT_WRAP_V1 = """
            {
              "identifier": "def/mysql_recon/root_wrap",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发根单",
              "sentence": "标题{title}，配额{quota}[，尾注{tail} | ，无尾注]。",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "根单标题" },
                { "identifier": "quota", "name": "配额", "quantity": "必填", "type": "def/mysql_recon/child_pair@1", "description": "下层配额复合项" },
                { "identifier": "tail", "name": "尾注", "quantity": "可选", "type": "def/core/text", "description": "可选尾注" }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlRunReconTest");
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

    public static DbCapabilities.SandboxSession openCleanMySqlReconSession(boolean seedBuiltins) throws SQLException {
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
                // 下一次 openCleanMySqlReconSession 或 @AfterAll 时统一清理
            }
        };
    }

    // =========================================================================
    // 1. 真实 MySQL InnoDB 上 V13 run_unassigned 全套物理约束反向核对
    // =========================================================================

    @Test
    void v13RunUnassignedPhysicalConstraintsMatchH2OnRealMySqlInnoDb() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(queryText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
            String summary = RunUnassignedConstraintVerification.verifyAll(
                    conn,
                    "MySQL (" + targetDbName + ")"
            );
            assertThat(summary).contains("物理约束反向核对全部通过");
            System.out.println("[MySqlRunReconTest] " + summary);
        }
    }

    // =========================================================================
    // 2. TC-RUN-RECON 全量 86 条用例同源 CaseRunner 核对（十项强不变量 + 规范键序）
    // =========================================================================

    @Test
    void tcRunReconAll86CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlRunReconTest::openCleanMySqlReconSession);
        RunCapabilities.registerAll(builder, MySqlRunReconTest::openCleanMySqlReconSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlRunReconTest.class.getResourceAsStream("/lang/TC-RUN-RECON.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(86);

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
                .containsEntry(UnitCapabilities.RECONSTRUCT, 29)
                .containsEntry(RunCapabilities.EXECUTE, 36)
                .containsEntry(RunCapabilities.RESUME, 21);
        System.out.printf(
                "[MySqlRunReconTest] TC-RUN-RECON 在 MySQL (%s) 上运行完成：86 个全部通过（29 + 36 + 21），0 失败%n",
                targetDbName
        );
    }

    // =========================================================================
    // 3. 并发双 run.execute 竞争同一 "已就绪" 执行（1 胜 1 报 EXECUTION_STATE_INVALID，零残留）
    // =========================================================================

    @Test
    void concurrentDualRunExecuteOnPlannedExecutionAllowsExactlyOneWinnerAndZeroLoserResidueOnMySql()
            throws Exception {
        FakeAiScript script1 = FakeAiScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    { "call_kind": "抽取", "match": { "field_name": "标题" }, "reply_json": { "found": true, "value": "甲单", "quote": "甲单" } },
                    { "call_kind": "定位出处", "match": { "field_name": "配额" }, "reply_json": { "found": true, "quote": "甲单配额10至30" } },
                    { "call_kind": "抽取", "match": { "field_name": "下限" }, "reply_json": { "found": true, "value": "10", "quote": "10" } },
                    { "call_kind": "抽取", "match": { "field_name": "上限" }, "reply_json": { "found": true, "value": "30", "quote": "30" } },
                    { "call_kind": "抽取", "match": { "field_name": "尾注" }, "reply_json": { "found": false, "result": "没有" } },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "下限10至上限30。" },
                      "reply_json": {
                        "covered": [{ "field": "low", "quote": "10" }, { "field": "high", "quote": "30" }],
                        "omitted": [],
                        "unassigned": [{ "quote": "甲单", "reason": "子层未归属交上层标题消去" }]
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "标题甲单" },
                      "reply_json": {
                        "covered": [{ "field": "title", "quote": "甲单" }, { "field": "quota", "quote": "甲单配额10至30" }],
                        "omitted": [],
                        "unassigned": [{ "quote": "【游离一】", "reason": "根级游离一" }]
                      }
                    }
                  ]
                }
                """));

        FakeAiScript script2 = FakeAiScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    { "call_kind": "抽取", "match": { "field_name": "标题" }, "reply_json": { "found": true, "value": "乙单", "quote": "乙单" } },
                    { "call_kind": "定位出处", "match": { "field_name": "配额" }, "reply_json": { "found": true, "quote": "乙单配额20至40" } },
                    { "call_kind": "抽取", "match": { "field_name": "下限" }, "reply_json": { "found": true, "value": "20", "quote": "20" } },
                    { "call_kind": "抽取", "match": { "field_name": "上限" }, "reply_json": { "found": true, "value": "40", "quote": "40" } },
                    { "call_kind": "抽取", "match": { "field_name": "尾注" }, "reply_json": { "found": false, "result": "没有" } },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "下限20至上限40。" },
                      "reply_json": {
                        "covered": [{ "field": "low", "quote": "20" }, { "field": "high", "quote": "40" }],
                        "omitted": [],
                        "unassigned": [{ "quote": "乙单", "reason": "子层未归属交上层标题消去" }]
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "标题乙单" },
                      "reply_json": {
                        "covered": [{ "field": "title", "quote": "乙单" }, { "field": "quota", "quote": "乙单配额20至40" }],
                        "omitted": [],
                        "unassigned": [{ "quote": "【游离二】", "reason": "根级游离二" }]
                      }
                    }
                  ]
                }
                """));

        for (int round = 1; round <= 6; round++) {
            prepareCleanPlannedExecution();
            ObjectNode before = ReconStateExporter.read(mysqlDataSource);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> err1 = new AtomicReference<>();
                AtomicReference<RunErrorCode> err2 = new AtomicReference<>();

                Future<RunExecuteResult> f1 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.executeWithRawDocs(
                                "r01",
                                List.of(RawDocInput.of("【游离一】甲单配额10至30。")),
                                "fake-default",
                                "v1",
                                script1
                        );
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<RunExecuteResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.executeWithRawDocs(
                                "r01",
                                List.of(RawDocInput.of("【游离二】乙单配额20至40。")),
                                "fake-default",
                                "v1",
                                script2
                        );
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                RunExecuteResult res1 = f1.get(30, TimeUnit.SECONDS);
                RunExecuteResult res2 = f2.get(30, TimeUnit.SECONDS);
                assertThat((res1 != null) ^ (res2 != null))
                        .as("round " + round + ": 并发双 run.execute 必须恰好 1 胜 1 负")
                        .isTrue();

                RunExecuteResult winner = res1 != null ? res1 : res2;
                RunErrorCode loserErr = res1 != null ? err2.get() : err1.get();
                assertThat(loserErr).isEqualTo(RunErrorCode.EXECUTION_STATE_INVALID);
                assertThat(winner.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                assertThat(winner.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);

                ObjectNode after = ReconStateExporter.read(mysqlDataSource);
                // 仅登记胜出线程的 1 份文档，仅分配 r01（根）与 r02（子）共 2 个标识，败方零残留
                assertThat(after.path("material_docs")).hasSize(1);
                assertThat(after.path("allocated_ids")).hasSize(2);
                assertThat(after.path("unassigned")).hasSize(2);
                assertThat(after.path("problems")).hasSize(1);

                ObjectNode okResp = MAPPER.createObjectNode();
                okResp.set("ok", ReconStateExporter.toRunExecuteResultJson(winner));
                assertThat(ReconStateExpectation.verify(
                        RunCapabilities.EXECUTE,
                        MAPPER.createObjectNode().put("execution_id", "r01"),
                        okResp,
                        before,
                        after
                )).as("round " + round + ": 并发双 run.execute 后状态必须通过十项强不变量核验").isEmpty();
            } finally {
                shutdownAndAwait(pool);
            }
        }
        System.out.printf(
                "[MySqlRunReconTest] MySQL (%s) 并发双 run.execute 6 轮排他验证全部通过%n",
                targetDbName
        );
    }

    // =========================================================================
    // 4. 并发双 run.resume 竞争同一 "执行中" 执行（串行化零死锁、不重复校验/还原检查、不重复生 "未归属" 问题）
    // =========================================================================

    @Test
    void concurrentDualRunResumeSerializesWithoutDuplicateChecksReconstructOrUnassignedProblemsOnMySql()
            throws Exception {
        // 4A. 完结型并发双 run.resume（6 轮）：先在单次串行基准运行采集精确预期的 after 快照，再跑 6 轮双线程并发竞争对比
        FakeAiScript completeResumeScript = buildContradictionRegenAndUnassignedCompleteResumeScript();
        preparePausedRunningExecutionForContradictionRegen(false);
        RunExecuteResult serialExpectedRes = new RunRuntimeService(mysqlDataSource)
                .resume("r01", "fake-default", "v1", completeResumeScript);
        ObjectNode serialExpectedAfter = ReconStateExporter.read(mysqlDataSource);
        assertThat(serialExpectedRes.execution().status())
                .as(() -> CanonicalJsonPrinter.printJsonNode(serialExpectedAfter))
                .isEqualTo(ExecutionStatus.ENDED);

        for (int round = 1; round <= 6; round++) {
            preparePausedRunningExecutionForContradictionRegen(false);
            ObjectNode before = ReconStateExporter.read(mysqlDataSource);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> err1 = new AtomicReference<>();
                AtomicReference<RunErrorCode> err2 = new AtomicReference<>();

                Future<RunExecuteResult> f1 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resume("r01", "fake-default", "v1", completeResumeScript);
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<RunExecuteResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resume("r01", "fake-default", "v1", completeResumeScript);
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                RunExecuteResult r1 = f1.get(30, TimeUnit.SECONDS);
                RunExecuteResult r2 = f2.get(30, TimeUnit.SECONDS);
                assertThat((r1 != null) ^ (r2 != null)).isTrue();
                RunExecuteResult winner = r1 != null ? r1 : r2;
                RunErrorCode loserErr = r1 != null ? err2.get() : err1.get();
                assertThat(loserErr).isEqualTo(RunErrorCode.EXECUTION_STATE_INVALID);

                ObjectNode after = ReconStateExporter.read(mysqlDataSource);
                // 并发执行结果与单次串行 run.resume 全 10 键快照逐字节完全一致（零重复校验、零重复还原检查、零重复未归属问题）
                assertThat(CanonicalJsonPrinter.printJsonNode(after))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(serialExpectedAfter));
                assertThat(CanonicalJsonPrinter.printJsonNode(ReconStateExporter.toRunExecuteResultJson(winner)))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(
                                ReconStateExporter.toRunExecuteResultJson(serialExpectedRes)
                        ));

                ObjectNode okResp = MAPPER.createObjectNode();
                okResp.set("ok", ReconStateExporter.toRunExecuteResultJson(winner));
                assertThat(ReconStateExpectation.verify(
                        RunCapabilities.RESUME,
                        MAPPER.createObjectNode().put("execution_id", "r01"),
                        okResp,
                        before,
                        after
                )).isEmpty();
            } finally {
                shutdownAndAwait(pool);
            }
        }

        // 4B. 暂停型并发双 run.resume（6 轮，根 tail 仍处于 "待引导"，执行在首笔 resume 完成子层重建、还原检查与根级未归属上报后仍保持 "执行中"）：
        //     第 2 个进入锁的线程同样成功返回，但因增量预填与终态还原守卫，绝不重复跑任何校验/还原检查，绝不重复生 "未归属" 问题！
        FakeAiScript pauseResumeScript = buildContradictionRegenAndUnassignedPauseResumeScript();
        preparePausedRunningExecutionForContradictionRegen(true);
        RunExecuteResult serialPauseRes = new RunRuntimeService(mysqlDataSource)
                .resume("r01", "fake-default", "v1", pauseResumeScript);
        assertThat(serialPauseRes.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
        ObjectNode serialPauseAfter = ReconStateExporter.read(mysqlDataSource);

        for (int round = 1; round <= 6; round++) {
            preparePausedRunningExecutionForContradictionRegen(true);
            ObjectNode before = ReconStateExporter.read(mysqlDataSource);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<RunExecuteResult> f1 = pool.submit(awaitBarrierTask(barrier, () ->
                        runService.resume("r01", "fake-default", "v1", pauseResumeScript)));
                Future<RunExecuteResult> f2 = pool.submit(awaitBarrierTask(barrier, () ->
                        runService.resume("r01", "fake-default", "v1", pauseResumeScript)));

                RunExecuteResult r1 = f1.get(30, TimeUnit.SECONDS);
                RunExecuteResult r2 = f2.get(30, TimeUnit.SECONDS);
                assertThat(r1.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
                assertThat(r2.execution().status()).isEqualTo(ExecutionStatus.RUNNING);

                ObjectNode after = ReconStateExporter.read(mysqlDataSource);
                // 两线程串行跑完后，AI 日志数、未归属记录数与问题数与单次串行完全一致（第 2 笔零额外 AI 调用、零重复未归属问题）
                assertThat(CanonicalJsonPrinter.printJsonNode(after))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(serialPauseAfter));
                assertThat(CanonicalJsonPrinter.printJsonNode(ReconStateExporter.toRunExecuteResultJson(r1)))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(
                                ReconStateExporter.toRunExecuteResultJson(serialPauseRes)
                        ));
                assertThat(CanonicalJsonPrinter.printJsonNode(ReconStateExporter.toRunExecuteResultJson(r2)))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(
                                ReconStateExporter.toRunExecuteResultJson(serialPauseRes)
                        ));

                ObjectNode okResp = MAPPER.createObjectNode();
                okResp.set("ok", ReconStateExporter.toRunExecuteResultJson(r1));
                assertThat(ReconStateExpectation.verify(
                        RunCapabilities.RESUME,
                        MAPPER.createObjectNode().put("execution_id", "r01"),
                        okResp,
                        before,
                        after
                )).isEmpty();
            } finally {
                shutdownAndAwait(pool);
            }
        }
        System.out.printf(
                "[MySqlRunReconTest] MySQL (%s) 并发双 run.resume 12 轮（6 完结态 + 6 暂停态）幂等防重验证全部通过%n",
                targetDbName
        );
    }

    // =========================================================================
    // 5. 并发写线程 run.resume（含下层重建、还原检查、未归属消去与上报）与高频 getState / ReconStateExporter.read 只读一致性快照
    // =========================================================================

    @Test
    void concurrentRunResumeWithRegenerationAndHighFrequencyReadSnapshotsNeverTearOnMySql() throws Exception {
        FakeAiScript completeResumeScript = buildContradictionRegenAndUnassignedCompleteResumeScript();
        int totalGetStateReads = 0;
        int totalExporterReads = 0;

        for (int round = 1; round <= 6; round++) {
            preparePausedRunningExecutionForContradictionRegen(false);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            int getStateReaderCount = 2;
            int exporterReaderCount = 2;
            CyclicBarrier barrier = new CyclicBarrier(1 + getStateReaderCount + exporterReaderCount);
            AtomicBoolean writerDone = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(1 + getStateReaderCount + exporterReaderCount);
            try {
                Future<RunExecuteResult> writerFuture = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resume("r01", "fake-default", "v1", completeResumeScript);
                    } finally {
                        writerDone.set(true);
                    }
                }));

                List<Future<List<ExecutionStateSnapshot>>> getStateFutures = new ArrayList<>(getStateReaderCount);
                for (int i = 0; i < getStateReaderCount; i++) {
                    getStateFutures.add(pool.submit(awaitBarrierTask(barrier, () -> {
                        List<ExecutionStateSnapshot> snaps = new ArrayList<>();
                        while (!writerDone.get()) {
                            snaps.add(runService.getState("r01"));
                        }
                        snaps.add(runService.getState("r01"));
                        snaps.add(runService.getState("r01"));
                        return snaps;
                    })));
                }

                List<Future<List<ObjectNode>>> exporterFutures = new ArrayList<>(exporterReaderCount);
                for (int i = 0; i < exporterReaderCount; i++) {
                    exporterFutures.add(pool.submit(awaitBarrierTask(barrier, () -> {
                        List<ObjectNode> snaps = new ArrayList<>();
                        while (!writerDone.get()) {
                            snaps.add(ReconStateExporter.read(mysqlDataSource));
                        }
                        snaps.add(ReconStateExporter.read(mysqlDataSource));
                        snaps.add(ReconStateExporter.read(mysqlDataSource));
                        return snaps;
                    })));
                }

                RunExecuteResult writeRes = writerFuture.get(30, TimeUnit.SECONDS);
                assertThat(writeRes.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                assertThat(writeRes.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);

                for (Future<List<ExecutionStateSnapshot>> gf : getStateFutures) {
                    List<ExecutionStateSnapshot> observed = gf.get(30, TimeUnit.SECONDS);
                    assertThat(observed).isNotEmpty();
                    totalGetStateReads += observed.size();
                    for (ExecutionStateSnapshot snap : observed) {
                        assertGetStateSnapshotConsistent(snap);
                    }
                }

                for (Future<List<ObjectNode>> ef : exporterFutures) {
                    List<ObjectNode> observed = ef.get(30, TimeUnit.SECONDS);
                    assertThat(observed).isNotEmpty();
                    totalExporterReads += observed.size();
                    for (ObjectNode snap : observed) {
                        assertReconExporterSnapshotConsistent(snap);
                    }
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }

        System.out.printf(
                "[MySqlRunReconTest] MySQL (%s) 并发 run.resume 与高频只读一致性快照零撕裂通过（getState %d 次 + ReconStateExporter %d 次）%n",
                targetDbName,
                totalGetStateReads,
                totalExporterReads
        );
    }

    // =========================================================================
    // 内部测试预置与跨表一致性快照断言辅助
    // =========================================================================

    private static void prepareCleanPlannedExecution() throws Exception {
        openCleanMySqlReconSession(true);
        ReconStateSeeder.seed(
                mysqlDataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s]
                        }
                        """.formatted(CONC_CHILD_PAIR_V1, CONC_ROOT_WRAP_V1)),
                true,
                RunCapabilities.EXECUTE
        );
        var prep = new LinkRuntimeService(mysqlDataSource)
                .prepareExecution("s1", "def/mysql_recon/root_wrap@1");
        assertThat(prep.execution().executionId()).isEqualTo("r01");
        assertThat(prep.execution().status()).isEqualTo(ExecutionStatus.PLANNED);
    }

    /**
     * 预置处于 {@code "执行中"} 的 {@code r01}：
     * 子实例 {@code r02} 的 {@code high} 刚由用户补充为 {@code 50}（与原 {@code low = 90} 产生解锁矛盾 {@code 90 > 50}），
     * 执行 {@code run.resume} 时将触发 {@code r02 -> r03} 子实例作废重建、{@code r03} 还原检查产生 2 条未归属片段
     * （其中 {@code "总单"} 被父 {@code r01#title} 覆盖消去，{@code "【子游离】"} 汇总至根上报为 {@code "未归属"} 问题交设计），
     * 父 {@code r01} 重做终态还原检查后收敛。
     */
    private static void preparePausedRunningExecutionForContradictionRegen(boolean keepTailAwaitingGuide)
            throws Exception {
        prepareCleanPlannedExecution();
        ObjectNode plan = new LinkRuntimeService(mysqlDataSource).getPlan("r01").plan();

        String tailFieldJson = keepTailAwaitingGuide
                ? """
                  { "field": "tail", "status": "待引导" }
                  """
                : """
                  { "field": "tail", "status": "已确认" }
                  """;
        String extraTailProblemJson = keepTailAwaitingGuide
                ? """
                  ,{
                    "problem_id": "p2",
                    "execution_id": "r01",
                    "kind": "不清楚",
                    "position": "inst/s1[r01]/tail",
                    "found_at": { "kind": "核验", "name": "抽取查找" },
                    "judgment": { "kind": "判断", "conclusion": "不通过", "reason": "尾注尚待用户确认" },
                    "steps": [{ "action": "交给用户", "result": "转交用户引导" }],
                    "hand_to": "用户"
                  }
                  """
                : "";

        openCleanMySqlReconSession(true);
        ReconStateSeeder.seed(
                mysqlDataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01", "r02"],
                          "executions": [
                            {
                              "execution_id": "r01",
                              "stage": "s1",
                              "entry_type": "def/mysql_recon/root_wrap@1",
                              "status": "执行中",
                              "plan": %s
                            }
                          ],
                          "material_docs": [
                            {
                              "execution_id": "r01",
                              "doc": "src/d1",
                              "source": "原始数据",
                              "content": "【根游离】总单配额区（总单初90草25正20至50【子游离】）。"
                            }
                          ],
                          "instances": [
                            {
                              "instance_id": "r01",
                              "execution_id": "r01",
                              "type": "def/mysql_recon/root_wrap@1",
                              "status": "处理中",
                              "materials": [{ "position": "src/d1", "source": "上层传下" }],
                              "fields": [
                                {
                                  "field": "title",
                                  "status": "已确认",
                                  "result": {
                                    "value_kind": "字面量",
                                    "value": "总单",
                                    "source": { "kind": "原文", "materials": ["src/d1/6~7", "src/d1/12~13"] },
                                    "status": "已确认"
                                  }
                                },
                                {
                                  "field": "quota",
                                  "status": "已确认",
                                  "result": {
                                    "value_kind": "下层实例",
                                    "child_instance_id": "r02",
                                    "source": { "kind": "原文", "materials": ["src/d1/11~31"] },
                                    "status": "已确认"
                                  }
                                },
                                %s
                              ]
                            },
                            {
                              "instance_id": "r02",
                              "execution_id": "r01",
                              "type": "def/mysql_recon/child_pair@1",
                              "parent_instance_id": "r01",
                              "parent_field": "quota",
                              "status": "处理中",
                              "materials": [{ "position": "src/d1/11~31", "source": "上层传下" }],
                              "fields": [
                                {
                                  "field": "low",
                                  "status": "已确认",
                                  "result": {
                                    "value_kind": "字面量",
                                    "value": "90",
                                    "source": { "kind": "原文", "materials": ["src/d1/15~16"] },
                                    "status": "已确认"
                                  }
                                },
                                {
                                  "field": "high",
                                  "status": "已确认",
                                  "result": {
                                    "value_kind": "字面量",
                                    "value": "50",
                                    "source": { "kind": "用户补充", "materials": ["src/d1/24~25"] },
                                    "status": "已确认"
                                  }
                                }
                              ]
                            }
                          ],
                          "problems": [
                            {
                              "problem_id": "p1",
                              "execution_id": "r01",
                              "kind": "不清楚",
                              "position": "inst/s1[r01]/quota[r02]/high",
                              "found_at": { "kind": "核验", "name": "抽取查找" },
                              "judgment": { "kind": "判断", "conclusion": "不通过", "reason": "上限此前不清楚" },
                              "steps": [{ "action": "用户补充", "result": "用户已补充上限50" }],
                              "hand_to": "用户",
                              "outcome": "已解决（用户补充）"
                            }
                            %s
                          ]
                        }
                        """.formatted(
                        CONC_CHILD_PAIR_V1,
                        CONC_ROOT_WRAP_V1,
                        CanonicalJsonPrinter.printJsonNode(plan),
                        tailFieldJson,
                        extraTailProblemJson
                )),
                true,
                RunCapabilities.RESUME
        );
    }

    private static FakeAiScript buildContradictionRegenAndUnassignedCompleteResumeScript() throws Exception {
        return FakeAiScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    { "call_kind": "抽取", "times": 1, "match": { "field_name": "下限", "is_retry": true }, "reply_json": { "found": true, "value": "25", "quote": "25" } },
                    { "call_kind": "抽取", "times": 1, "match": { "field_name": "下限", "is_retry": true }, "reply_json": { "found": true, "value": "20", "quote": "20" } },
                    { "call_kind": "抽取", "times": 2, "match": { "field_name": "上限" }, "reply_json": { "found": true, "value": "50", "quote": "50" } },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "下限25至上限50。" },
                      "reply_json": {
                        "covered": [{ "field": "low", "quote": "25" }, { "field": "high", "quote": "50" }],
                        "omitted": [{ "quote": "正20", "reason": "遗漏正式修正值正20", "field": "low" }],
                        "unassigned": []
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "下限20至上限50。" },
                      "reply_json": {
                        "covered": [{ "field": "low", "quote": "20" }, { "field": "high", "quote": "50" }],
                        "omitted": [],
                        "unassigned": [
                          { "quote": "总单", "reason": "子层总单前缀交父层title消去" },
                          { "quote": "【子游离】", "reason": "子层括注汇总至根上报" }
                        ]
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "无尾注。" },
                      "reply_json": {
                        "covered": [
                          { "field": "title", "quote": "总单配额区" },
                          { "field": "quota", "quote": "（总单初90草25正20至50【子游离】）" }
                        ],
                        "omitted": [],
                        "unassigned": [
                          { "quote": "【根游离】", "reason": "根层句首括注未归属" }
                        ]
                      }
                    }
                  ]
                }
                """));
    }

    private static FakeAiScript buildContradictionRegenAndUnassignedPauseResumeScript() throws Exception {
        return FakeAiScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    { "call_kind": "抽取", "times": 1, "match": { "field_name": "下限", "is_retry": true }, "reply_json": { "found": true, "value": "25", "quote": "25" } },
                    { "call_kind": "抽取", "times": 1, "match": { "field_name": "下限", "is_retry": true }, "reply_json": { "found": true, "value": "20", "quote": "20" } },
                    { "call_kind": "抽取", "times": 2, "match": { "field_name": "上限" }, "reply_json": { "found": true, "value": "50", "quote": "50" } },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "下限25至上限50。" },
                      "reply_json": {
                        "covered": [{ "field": "low", "quote": "25" }, { "field": "high", "quote": "50" }],
                        "omitted": [{ "quote": "正20", "reason": "遗漏正式修正值正20", "field": "low" }],
                        "unassigned": []
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "下限20至上限50。" },
                      "reply_json": {
                        "covered": [{ "field": "low", "quote": "20" }, { "field": "high", "quote": "50" }],
                        "omitted": [],
                        "unassigned": [
                          { "quote": "总单", "reason": "子层总单前缀交父层title消去" },
                          { "quote": "【子游离】", "reason": "子层括注汇总至根上报" }
                        ]
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "match": { "input_contains": "（待补：尾注）" },
                      "reply_json": {
                        "covered": [
                          { "field": "title", "quote": "总单配额区" },
                          { "field": "quota", "quote": "（总单初90草25正20至50【子游离】）" }
                        ],
                        "omitted": [],
                        "unassigned": [
                          { "quote": "【根游离】", "reason": "根层句首括注未归属" }
                        ]
                      }
                    }
                  ]
                }
                """));
    }

    private static void assertGetStateSnapshotConsistent(ExecutionStateSnapshot snap) {
        assertThat(snap.activeRootInstanceId()).isEqualTo("r01");
        Map<String, InstanceSnapshot> activeById = new HashMap<>();
        int activeRoots = 0;
        for (InstanceSnapshot inst : snap.instances()) {
            if (!inst.voided()) {
                activeById.put(inst.instanceId(), inst);
                if (inst.parentInstanceId() == null) {
                    activeRoots++;
                }
            }
        }
        assertThat(activeRoots).isEqualTo(1);

        // 验证 G2：活跃父实例 r01#quota 绑定的 child_instance_id 必须指向当前同样活跃未作废的子实例（绝不出现父指 r02 而 r02 已作废的撕裂快照）
        InstanceSnapshot root = activeById.get("r01");
        assertThat(root).isNotNull();
        FieldStateSnapshot quotaField = root.fields().stream()
                .filter(f -> "quota".equals(f.field()))
                .findFirst()
                .orElseThrow();
        ExtractionResultSnapshot er = quotaField.result();
        assertThat(er).isNotNull();
        assertThat(er.valueKind()).isEqualTo(ValueKind.COMPOSITE);
        InstanceSnapshot activeChild = activeById.get(er.childInstanceId());
        assertThat(activeChild)
                .as("活跃父字段 quota 指向的子实例必须未作废且双向绑定")
                .isNotNull();
        assertThat(activeChild.parentInstanceId()).isEqualTo("r01");

        if (snap.execution().status() == ExecutionStatus.RUNNING) {
            // 提交前快照：子实例仍为 r02（处理中），问题仅 p1
            assertThat(er.childInstanceId()).isEqualTo("r02");
            assertThat(root.status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(activeChild.status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(snap.problems()).hasSize(1);
        } else {
            // 提交后快照：执行已结束/完成，r02 已作废（voided_by=r03），r03 与 r01 均已完成，共 5 条问题（p1 不清楚用户补充、p2 矛盾自动解决、p3 遗漏自动解决、p4/p5 未归属已交设计）
            assertThat(snap.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(snap.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(er.childInstanceId()).isEqualTo("r03");
            assertThat(root.status()).isEqualTo(InstanceStatus.COMPLETED);
            assertThat(activeChild.status()).isEqualTo(InstanceStatus.COMPLETED);
            assertThat(snap.problems()).hasSize(5);
        }
    }

    private static void assertReconExporterSnapshotConsistent(ObjectNode snap) {
        assertThat(snap.path("executions")).hasSize(1);
        String execStatus = snap.path("executions").get(0).path("status").asText();
        JsonNode instances = snap.path("instances");
        JsonNode problems = snap.path("problems");
        JsonNode unassigned = snap.path("unassigned");

        Set<String> problemIds = new HashSet<>();
        for (JsonNode p : problems) {
            problemIds.add(p.path("problem_id").asText());
        }

        if ("执行中".equals(execStatus)) {
            assertThat(instances).hasSize(2);
            assertThat(unassigned).isEmpty();
            assertThat(problems).hasSize(1);
        } else {
            assertThat(execStatus).isEqualTo("已结束");
            assertThat(snap.path("executions").get(0).path("outcome").asText()).isEqualTo("完成");
            assertThat(instances).hasSize(3);
            assertThat(instances.get(1).path("instance_id").asText()).isEqualTo("r02");
            assertThat(instances.get(1).path("voided").asBoolean()).isTrue();
            assertThat(instances.get(1).path("voided_by").asText()).isEqualTo("r03");
            assertThat(instances.get(2).path("instance_id").asText()).isEqualTo("r03");
            assertThat(instances.get(2).path("status").asText()).isEqualTo("已完成");

            // 3 条未归属记录：1 条被 r01#title 已消去，2 条已上报且关联的 reported_problem_id 在同快照 problems 中完整存在（零跨表撕裂）
            assertThat(unassigned).hasSize(3);
            assertThat(unassigned.get(0).path("status").asText()).isEqualTo("已消去");
            assertThat(unassigned.get(0).path("eliminated_by_instance_id").asText()).isEqualTo("r01");
            assertThat(unassigned.get(0).path("eliminated_by_field").asText()).isEqualTo("title");
            assertThat(unassigned.get(1).path("status").asText()).isEqualTo("已上报");
            assertThat(problemIds).contains(unassigned.get(1).path("reported_problem_id").asText());
            assertThat(unassigned.get(2).path("status").asText()).isEqualTo("已上报");
            assertThat(problemIds).contains(unassigned.get(2).path("reported_problem_id").asText());
        }
    }

    private static String queryText(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static <T> Callable<T> awaitBarrierTask(CyclicBarrier barrier, Callable<T> action) {
        return () -> {
            barrier.await(15, TimeUnit.SECONDS);
            return action.call();
        };
    }

    private static void shutdownAndAwait(ExecutorService pool) {
        pool.shutdownNow();
        try {
            pool.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
