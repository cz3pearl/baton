package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.ProblemHandTo;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExporter;
import me.mzj.baton.lang.run.state.RunStateSeeder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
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
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.1 完整验证
 * （方案第六章第 2 节）：
 * <ul>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-RUN-EXEC} 全部 61 条用例，核对规范 JSON 键序与
 *       {@link RunStateExpectation} 后状态十项强不变量与 H2 逐字节一致；</li>
 *   <li>并发双 {@code start_skeleton}：同一 {@code "已就绪"} 执行在 {@code FOR UPDATE} 主键锁下恰 1 成功、
 *       另 1 {@code EXECUTION_STATE_INVALID}、只生成 1 个未作废存活根实例且失败方零脏写；</li>
 *   <li>并发双 {@code resume_skeleton}：验证两笔并发恢复在主键排他锁下严格串行等价并满足 {@link RunStateExpectation} 强不变量；</li>
 *   <li>并发 {@code resume_skeleton} 与高频 {@code get_state}：验证 {@code REPEATABLE_READ} 显式只读回滚事务
 *       跨 {@code run_execution} / {@code run_instance}* / {@code run_problem}* 三组查询绝无撕裂快照。</li>
 * </ul>
 */
@Tag("mysql")
class MySqlRunExecutionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String CONC_ITEM_V1 = """
            {
              "identifier": "def/conc/item",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发条目",
              "sentence": "条目{code}：{detail}。",
              "fields": [
                { "identifier": "code", "name": "编码", "quantity": "必填", "type": "def/core/text", "description": "条目编码" },
                { "identifier": "detail", "name": "详情", "quantity": "必填", "type": "def/core/text", "description": "条目详情" }
              ]
            }
            """;

    private static final String CONC_ROOT_V1 = """
            {
              "identifier": "def/conc/root",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发根项",
              "sentence": "标题{title}[，条目组：{items} | ，无条目]，阶段甲：{step_a}，阶段乙：{step_b}。",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "根标题" },
                {
                  "identifier": "items",
                  "name": "条目组",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/conc/item@1",
                  "description": "并发复合子实例列表"
                },
                { "identifier": "step_a", "name": "阶段甲", "quantity": "必填", "type": "def/core/text", "description": "阶段甲文本" },
                { "identifier": "step_b", "name": "阶段乙", "quantity": "必填", "type": "def/core/text", "description": "阶段乙文本" }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlRunExecutionTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @Test
    void tcRunExecAll61CasesPassAndMatchCanonicalKeyOrderOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        RunCapabilities.registerAll(
                builder,
                seedBuiltins -> MySqlTypeCatalogTest.openCleanMySqlSession(mysqlDataSource, seedBuiltins)
        );
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlRunExecutionTest.class.getResourceAsStream("/lang/TC-RUN-EXEC.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(61);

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
        System.out.printf(
                "[MySqlRunExecutionTest] TC-RUN-EXEC 在 MySQL (%s) 上运行完成：61 个通过，0 个失败%n",
                targetDbName
        );
    }

    @Test
    void concurrentDualStartSkeletonAllowsExactlyOneWinnerAndSingleActiveRootOnRealMySql() throws Exception {
        StepScript script1 = StepScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "线程一标题" },
                    { "match": { "field": "items" }, "action": "confirm_composite", "item_materials": [["src/d1"]] },
                    { "match": { "field": "code" }, "action": "confirm_literal", "value": "C1" },
                    { "match": { "field": "detail" }, "action": "confirm_literal", "value": "线程一详情" },
                    { "match": { "field": "step_a" }, "action": "confirm_literal", "value": "甲一" },
                    { "match": { "field": "step_b" }, "action": "confirm_literal", "value": "乙一" }
                  ]
                }
                """));
        StepScript script2 = StepScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "线程二标题" },
                    { "match": { "field": "items" }, "action": "confirm_empty" },
                    { "match": { "field": "step_a" }, "action": "confirm_literal", "value": "甲二" },
                    {
                      "match": { "field": "step_b" },
                      "action": "fail_problem",
                      "problem_kind": "不清楚",
                      "reason": "线程二暂停待引导"
                    }
                  ]
                }
                """));

        for (int round = 1; round <= 8; round++) {
            prepareCleanPlannedExecution();
            ObjectNode before = RunStateExporter.read(mysqlDataSource);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> err1 = new AtomicReference<>();
                AtomicReference<RunErrorCode> err2 = new AtomicReference<>();

                Future<SkeletonRunResult> f1 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.startSkeletonWithRawDocs(
                                "r01",
                                List.of(RawDocInput.of("线程一原始数据正文")),
                                script1
                        );
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<SkeletonRunResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.startSkeletonWithRawDocs(
                                "r01",
                                List.of(RawDocInput.of("线程二原始数据正文")),
                                script2
                        );
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                SkeletonRunResult res1 = f1.get(30, TimeUnit.SECONDS);
                SkeletonRunResult res2 = f2.get(30, TimeUnit.SECONDS);

                boolean oneWon = (res1 != null && res2 == null) || (res1 == null && res2 != null);
                assertThat(oneWon)
                        .as("round " + round + ": 并发双 start_skeleton 必须恰有 1 个成功、另 1 个失败")
                        .isTrue();

                SkeletonRunResult winner = res1 != null ? res1 : res2;
                RunErrorCode loserErr = res1 != null ? err2.get() : err1.get();
                assertThat(loserErr)
                        .as("round " + round + ": 失败线程必须精确返回 EXECUTION_STATE_INVALID")
                        .isEqualTo(RunErrorCode.EXECUTION_STATE_INVALID);

                ExecutionStateSnapshot stateSnap = runService.getState("r01");
                assertThat(stateSnap.activeRootInstanceId()).isEqualTo("r01");
                long activeRootCount = stateSnap.instances().stream()
                        .filter(i -> i.parentInstanceId() == null && !i.voided())
                        .count();
                assertThat(activeRootCount).isEqualTo(1L);

                ObjectNode after = RunStateExporter.read(mysqlDataSource);
                // 失败线程不得残留任何多余文档或标识
                assertThat(after.path("material_docs")).hasSize(1);
                ObjectNode okResp = MAPPER.createObjectNode();
                okResp.set("ok", RunStateExporter.toSkeletonRunResultJson(winner));
                ObjectNode reqNode = MAPPER.createObjectNode().put("execution_id", "r01");
                assertThat(RunStateExpectation.verify(
                        RunCapabilities.START_SKELETON, reqNode, okResp, before, after
                )).as("round " + round + ": 并发双 start_skeleton 后整库必须满足十项强不变量").isEmpty();
            } finally {
                shutdownAndAwait(pool);
            }
        }
        System.out.printf(
                "[MySqlRunExecutionTest] MySQL (%s) 并发双 start_skeleton 8 轮行锁排他验证全部通过%n",
                targetDbName
        );
    }

    @Test
    void concurrentDualResumeSkeletonSerializesCleanlyUnderRowLockOnRealMySql() throws Exception {
        // 子场景 A：线程 A 推进部分字段并记问题停在“执行中” vs 线程 B 推进全部剩余字段至“已结束/完成”（8 轮）
        StepScript pauseResumeScript = StepScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "items" }, "action": "confirm_empty" },
                    { "match": { "field": "step_a" }, "action": "confirm_literal", "value": "A阶段甲" },
                    {
                      "match": { "field": "step_b" },
                      "action": "fail_problem",
                      "problem_kind": "不清楚",
                      "reason": "A阶段暂停待引导"
                    }
                  ]
                }
                """));
        StepScript finishResumeScript = StepScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "items" }, "action": "confirm_composite", "item_materials": [["src/d1"]] },
                    { "match": { "field": "code" }, "action": "confirm_literal", "value": "B-01" },
                    { "match": { "field": "detail" }, "action": "confirm_literal", "value": "B条目详情" },
                    { "match": { "field": "step_a" }, "action": "confirm_literal", "value": "B阶段甲" },
                    { "match": { "field": "step_b" }, "action": "confirm_literal", "value": "B阶段乙" }
                  ]
                }
                """));

        for (int round = 1; round <= 8; round++) {
            prepareRunningExecutionWithTitleConfirmedOnly();
            ObjectNode before = RunStateExporter.read(mysqlDataSource);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> errA = new AtomicReference<>();
                AtomicReference<RunErrorCode> errB = new AtomicReference<>();

                Future<SkeletonRunResult> fA = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resumeSkeleton("r01", pauseResumeScript);
                    } catch (RunException ex) {
                        errA.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<SkeletonRunResult> fB = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resumeSkeleton("r01", finishResumeScript);
                    } catch (RunException ex) {
                        errB.set(ex.errorCode());
                        return null;
                    }
                }));

                SkeletonRunResult resA = fA.get(30, TimeUnit.SECONDS);
                SkeletonRunResult resB = fB.get(30, TimeUnit.SECONDS);
                ObjectNode after = RunStateExporter.read(mysqlDataSource);
                ObjectNode reqNode = MAPPER.createObjectNode().put("execution_id", "r01");

                if (resA == null) {
                    // 串行等价序 B -> A：B 先拿锁收口为 已结束/完成，A 后拿锁精确报 EXECUTION_STATE_INVALID
                    assertThat(resB).isNotNull();
                    assertThat(errA.get()).isEqualTo(RunErrorCode.EXECUTION_STATE_INVALID);
                    assertThat(errB.get()).isNull();
                    assertThat(resB.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                    assertThat(resB.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
                    assertThat(resB.instances()).hasSize(2);

                    ObjectNode okB = MAPPER.createObjectNode();
                    okB.set("ok", RunStateExporter.toSkeletonRunResultJson(resB));
                    assertThat(RunStateExpectation.verify(
                            RunCapabilities.RESUME_SKELETON, reqNode, okB, before, after
                    )).isEmpty();
                } else {
                    // 串行等价序 A -> B：A 先拿锁推进 3 个字段并停在 执行中；B 后拿锁在 A 提交后的快照上推进 0 个字段返回一致快照
                    assertThat(errA.get()).isNull();
                    assertThat(errB.get()).isNull();
                    assertThat(resB).isNotNull();
                    assertThat(resA.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
                    assertThat(resA.advancedFields()).hasSize(3);
                    assertThat(resA.problems()).hasSize(1);

                    assertThat(resB.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
                    assertThat(resB.advancedFields()).isEmpty();
                    assertThat(resB.instances()).isEqualTo(resA.instances());
                    assertThat(resB.problems()).isEqualTo(resA.problems());
                    // B 零推进未消耗额外标识：after 与 A 完成后的状态完全一致
                    ObjectNode okA = MAPPER.createObjectNode();
                    okA.set("ok", RunStateExporter.toSkeletonRunResultJson(resA));
                    assertThat(RunStateExpectation.verify(
                            RunCapabilities.RESUME_SKELETON, reqNode, okA, before, after
                    )).isEmpty();
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }

        // 子场景 B：两笔并发完成型 resume_skeleton 竞争同一“执行中”执行（6 轮）
        for (int round = 1; round <= 6; round++) {
            prepareRunningExecutionWithTitleConfirmedOnly();
            ObjectNode before = RunStateExporter.read(mysqlDataSource);
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                AtomicReference<RunErrorCode> err1 = new AtomicReference<>();
                AtomicReference<RunErrorCode> err2 = new AtomicReference<>();

                Future<SkeletonRunResult> f1 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resumeSkeleton("r01", finishResumeScript);
                    } catch (RunException ex) {
                        err1.set(ex.errorCode());
                        return null;
                    }
                }));
                Future<SkeletonRunResult> f2 = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resumeSkeleton("r01", finishResumeScript);
                    } catch (RunException ex) {
                        err2.set(ex.errorCode());
                        return null;
                    }
                }));

                SkeletonRunResult r1 = f1.get(30, TimeUnit.SECONDS);
                SkeletonRunResult r2 = f2.get(30, TimeUnit.SECONDS);
                assertThat((r1 != null) ^ (r2 != null)).isTrue();
                SkeletonRunResult winner = r1 != null ? r1 : r2;
                RunErrorCode loserErr = r1 != null ? err2.get() : err1.get();
                assertThat(loserErr).isEqualTo(RunErrorCode.EXECUTION_STATE_INVALID);
                assertThat(winner.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                assertThat(winner.instances()).hasSize(2);

                ObjectNode after = RunStateExporter.read(mysqlDataSource);
                // 仅有 r01（根）与 r02（唯一新建子实例）两个已分配标识，败方零消耗
                assertThat(after.path("allocated_ids")).hasSize(2);
                ObjectNode okResp = MAPPER.createObjectNode();
                okResp.set("ok", RunStateExporter.toSkeletonRunResultJson(winner));
                assertThat(RunStateExpectation.verify(
                        RunCapabilities.RESUME_SKELETON,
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
                "[MySqlRunExecutionTest] MySQL (%s) 并发双 resume_skeleton 14 轮串行等价验证全部通过%n",
                targetDbName
        );
    }

    @Test
    void concurrentResumeSkeletonAndGetStateNeverProduceTornSnapshotsOnRealMySql() throws Exception {
        // 子场景 A：写事务一次性创建 4 个复合子实例、推进 11 个字段并收口为 已结束/完成，3 个并发读线程高频 getState
        StepScript multiTreeCompleteScript = StepScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    {
                      "match": { "field": "items" },
                      "action": "confirm_composite",
                      "item_materials": [["src/d1"], ["src/d1"], ["src/d1"], ["src/d1"]]
                    },
                    { "match": { "field": "code" }, "times": 4, "action": "confirm_literal", "value": "ITEM-CODE" },
                    { "match": { "field": "detail" }, "times": 4, "action": "confirm_literal", "value": "ITEM-DETAIL" },
                    { "match": { "field": "step_a" }, "action": "confirm_literal", "value": "收尾甲" },
                    { "match": { "field": "step_b" }, "action": "confirm_literal", "value": "收尾乙" }
                  ]
                }
                """));

        int totalReadSnapshotsA = 0;
        for (int round = 1; round <= 6; round++) {
            prepareRunningExecutionWithTitleConfirmedOnly();
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            int readerCount = 3;
            CyclicBarrier barrier = new CyclicBarrier(readerCount + 1);
            AtomicBoolean writerDone = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(readerCount + 1);
            try {
                Future<SkeletonRunResult> writerFuture = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resumeSkeleton("r01", multiTreeCompleteScript);
                    } finally {
                        writerDone.set(true);
                    }
                }));

                List<Future<List<ExecutionStateSnapshot>>> readerFutures = new ArrayList<>(readerCount);
                for (int r = 0; r < readerCount; r++) {
                    readerFutures.add(pool.submit(awaitBarrierTask(barrier, () -> {
                        List<ExecutionStateSnapshot> observed = new ArrayList<>();
                        while (!writerDone.get()) {
                            observed.add(runService.getState("r01"));
                        }
                        // 写事务完成后再多读 2 次确保覆盖提交后终态快照
                        observed.add(runService.getState("r01"));
                        observed.add(runService.getState("r01"));
                        return observed;
                    })));
                }

                SkeletonRunResult writeRes = writerFuture.get(30, TimeUnit.SECONDS);
                assertThat(writeRes.execution().status()).isEqualTo(ExecutionStatus.ENDED);
                assertThat(writeRes.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
                assertThat(writeRes.instances()).hasSize(5);

                for (Future<List<ExecutionStateSnapshot>> rf : readerFutures) {
                    List<ExecutionStateSnapshot> observedList = rf.get(30, TimeUnit.SECONDS);
                    assertThat(observedList).isNotEmpty();
                    totalReadSnapshotsA += observedList.size();
                    for (ExecutionStateSnapshot snap : observedList) {
                        assertSnapshotInternallyConsistentForCompletionCase(snap);
                    }
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }

        // 子场景 B：写事务创建 3 个复合子实例并在根字段登记“不清楚”问题 p1 置“待引导”（执行保持 RUNNING），校验实例字段与问题跨表零撕裂
        StepScript multiTreeProblemScript = StepScriptValidator.validate(MAPPER.readTree("""
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    {
                      "match": { "field": "items" },
                      "action": "confirm_composite",
                      "item_materials": [["src/d1"], ["src/d1"], ["src/d1"]]
                    },
                    { "match": { "field": "code" }, "times": 3, "action": "confirm_literal", "value": "P-CODE" },
                    { "match": { "field": "detail" }, "times": 3, "action": "confirm_literal", "value": "P-DETAIL" },
                    { "match": { "field": "step_a" }, "action": "confirm_literal", "value": "已确认甲" },
                    {
                      "match": { "field": "step_b" },
                      "action": "fail_problem",
                      "problem_kind": "不清楚",
                      "reason": "并发跨表问题快照一致性核验"
                    }
                  ]
                }
                """));

        int totalReadSnapshotsB = 0;
        for (int round = 1; round <= 6; round++) {
            prepareRunningExecutionWithTitleConfirmedOnly();
            RunRuntimeService runService = new RunRuntimeService(mysqlDataSource);

            int readerCount = 3;
            CyclicBarrier barrier = new CyclicBarrier(readerCount + 1);
            AtomicBoolean writerDone = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(readerCount + 1);
            try {
                Future<SkeletonRunResult> writerFuture = pool.submit(awaitBarrierTask(barrier, () -> {
                    try {
                        return runService.resumeSkeleton("r01", multiTreeProblemScript);
                    } finally {
                        writerDone.set(true);
                    }
                }));

                List<Future<List<ExecutionStateSnapshot>>> readerFutures = new ArrayList<>(readerCount);
                for (int r = 0; r < readerCount; r++) {
                    readerFutures.add(pool.submit(awaitBarrierTask(barrier, () -> {
                        List<ExecutionStateSnapshot> observed = new ArrayList<>();
                        while (!writerDone.get()) {
                            observed.add(runService.getState("r01"));
                        }
                        observed.add(runService.getState("r01"));
                        observed.add(runService.getState("r01"));
                        return observed;
                    })));
                }

                SkeletonRunResult writeRes = writerFuture.get(30, TimeUnit.SECONDS);
                assertThat(writeRes.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
                assertThat(writeRes.instances()).hasSize(4);
                assertThat(writeRes.problems()).hasSize(1);

                for (Future<List<ExecutionStateSnapshot>> rf : readerFutures) {
                    List<ExecutionStateSnapshot> observedList = rf.get(30, TimeUnit.SECONDS);
                    assertThat(observedList).isNotEmpty();
                    totalReadSnapshotsB += observedList.size();
                    for (ExecutionStateSnapshot snap : observedList) {
                        assertSnapshotInternallyConsistentForProblemCase(snap);
                    }
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }

        System.out.printf(
                "[MySqlRunExecutionTest] MySQL (%s) 并发 resume_skeleton 与 get_state 无撕裂快照验证通过（累计核验快照 %d + %d = %d 次）%n",
                targetDbName,
                totalReadSnapshotsA,
                totalReadSnapshotsB,
                totalReadSnapshotsA + totalReadSnapshotsB
        );
    }

    // =========================================================================
    // 内部测试预置与一致性断言辅助
    // =========================================================================

    private static void prepareCleanPlannedExecution() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        RunStateSeeder.seed(
                mysqlDataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s]
                        }
                        """.formatted(CONC_ITEM_V1, CONC_ROOT_V1)),
                true,
                RunCapabilities.START_SKELETON
        );
        var prep = new LinkRuntimeService(mysqlDataSource).prepareExecution("s1", "def/conc/root@1");
        assertThat(prep.execution().executionId()).isEqualTo("r01");
        assertThat(prep.execution().status()).isEqualTo(ExecutionStatus.PLANNED);
    }

    /**
     * 预置处于 {@code "执行中"} 的 {@code r01}：仅首字段 {@code title} 为 {@code "已确认"}，
     * 其余 {@code items}、{@code step_a}、{@code step_b} 均为 {@code "待处理"}，无问题记录。
     */
    private static void prepareRunningExecutionWithTitleConfirmedOnly() throws Exception {
        prepareCleanPlannedExecution();
        ObjectNode plan = new LinkRuntimeService(mysqlDataSource).getPlan("r01").plan();
        try (Connection conn = mysqlDataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        RunStateSeeder.seed(
                mysqlDataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            {
                              "execution_id": "r01",
                              "stage": "s1",
                              "entry_type": "def/conc/root@1",
                              "status": "执行中",
                              "plan": %s
                            }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "MySQL并发恢复与一致性快照测试素材" }
                          ],
                          "instances": [
                            {
                              "instance_id": "r01",
                              "execution_id": "r01",
                              "type": "def/conc/root@1",
                              "materials": [{ "position": "src/d1", "source": "上层传下" }],
                              "fields": [
                                {
                                  "field": "title",
                                  "status": "已确认",
                                  "result": {
                                    "value_kind": "字面量",
                                    "value": "预置根标题",
                                    "source": { "kind": "原文", "materials": ["src/d1"] },
                                    "status": "已确认"
                                  }
                                }
                              ]
                            }
                          ]
                        }
                        """.formatted(CONC_ITEM_V1, CONC_ROOT_V1, CanonicalJsonPrinter.printJsonNode(plan))),
                true,
                RunCapabilities.RESUME_SKELETON
        );
    }

    private static void assertSnapshotInternallyConsistentForCompletionCase(ExecutionStateSnapshot snap) {
        assertThat(snap.activeRootInstanceId()).isEqualTo("r01");
        assertThat(snap.problems()).isEmpty();
        if (snap.execution().status() == ExecutionStatus.RUNNING) {
            // 提交前快照：只能看到唯一处理中根实例 r01，无半截子实例
            assertThat(snap.execution().outcome()).isNull();
            assertThat(snap.instances()).hasSize(1);
            InstanceSnapshot root = snap.instances().get(0);
            assertThat(root.instanceId()).isEqualTo("r01");
            assertThat(root.status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(findField(root, "title").status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(findField(root, "items").status()).isEqualTo(FieldStatus.PENDING);
            assertThat(findField(root, "items").items()).isEmpty();
            assertThat(findField(root, "step_a").status()).isEqualTo(FieldStatus.PENDING);
            assertThat(findField(root, "step_b").status()).isEqualTo(FieldStatus.PENDING);
        } else {
            // 提交后快照：execution 已结束/完成，全部 5 个复合实例必须同时为 COMPLETED 且全部字段 CONFIRMED
            assertThat(snap.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(snap.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(snap.instances()).hasSize(5);
            for (InstanceSnapshot inst : snap.instances()) {
                assertThat(inst.status()).isEqualTo(InstanceStatus.COMPLETED);
                assertThat(inst.fields()).allMatch(f -> f.status() == FieldStatus.CONFIRMED);
            }
        }
    }

    private static void assertSnapshotInternallyConsistentForProblemCase(ExecutionStateSnapshot snap) {
        assertThat(snap.activeRootInstanceId()).isEqualTo("r01");
        assertThat(snap.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
        assertThat(snap.execution().outcome()).isNull();

        if (snap.problems().isEmpty()) {
            // 提交前快照：1 个根实例，无新子实例，step_b 仍为待处理
            assertThat(snap.instances()).hasSize(1);
            InstanceSnapshot root = snap.instances().get(0);
            assertThat(root.status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(findField(root, "items").status()).isEqualTo(FieldStatus.PENDING);
            assertThat(findField(root, "step_a").status()).isEqualTo(FieldStatus.PENDING);
            assertThat(findField(root, "step_b").status()).isEqualTo(FieldStatus.PENDING);
        } else {
            // 提交后快照：3 个子实例已完成、根 step_a 已确认、根 step_b 待引导、p1 已交出给用户（三表完全同步可见）
            assertThat(snap.problems()).hasSize(1);
            ProblemSnapshot p1 = snap.problems().get(0);
            assertThat(p1.problemId()).isEqualTo("p1");
            assertThat(p1.handTo()).isEqualTo(ProblemHandTo.USER);
            assertThat(p1.outcome()).isNull();
            assertThat(p1.steps()).hasSize(1);

            assertThat(snap.instances()).hasSize(4);
            InstanceSnapshot root = snap.instances().get(0);
            assertThat(root.status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(findField(root, "items").status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(findField(root, "items").items()).hasSize(3);
            assertThat(findField(root, "step_a").status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(findField(root, "step_b").status()).isEqualTo(FieldStatus.AWAITING_GUIDE);
            for (int i = 1; i < snap.instances().size(); i++) {
                assertThat(snap.instances().get(i).status()).isEqualTo(InstanceStatus.COMPLETED);
            }
        }
    }

    private static FieldStateSnapshot findField(InstanceSnapshot inst, String fieldName) {
        return inst.fields().stream()
                .filter(f -> fieldName.equals(f.field()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到字段: " + fieldName));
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
