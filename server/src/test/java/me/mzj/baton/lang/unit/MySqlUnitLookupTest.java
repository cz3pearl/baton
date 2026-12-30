package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.AiCapabilities;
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
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单与
 * {@code STRICT_TRANS_TABLES} / {@code REPEATABLE-READ}）上的步骤 6.1 完整验证（获批方案第五章第 3 节）：
 * <ol>
 *   <li>注入 {@link AiCapabilities}、{@link UnitCapabilities}、{@link RunCapabilities}，通过同源 {@link CaseRunner}
 *       跑通 {@code TC-RUN-LOOKUP.json} 全量 58 条用例，核对规范 JSON 键序逐字节一致及全部后状态强不变量；</li>
 *   <li>并发测试 ①：双线程 {@link CyclicBarrier} 同时对同一执行同一子实例必填字段调用 {@code unit.lookup}
 *       （走本实例缺失 -> 父实例回查核验通过 -> 并入 {@code "回查并入"} 素材 + 上报 {@code "派发不足"}），
 *       验证 {@code run_execution} 主键 {@code FOR UPDATE} 排他锁下恰好 1 胜 1 报 {@code FIELD_NOT_PENDING}，
 *       且 {@code run_instance_material} 与 {@code "派发不足"} 问题零重复写入；</li>
 *   <li>并发测试 ②：8 线程跨 8 个执行并发执行相同去标识指纹的三段查找链（本实例缺失 -> 父实例回查未找到 ->
 *       单次推断 + 推断核验通过），验证零死锁、{@code ai_cache} 每类去标识指纹仅落 1 行、{@code ai_call_log}
 *       完整留痕且 8 个子实例目标字段全部确认为预期 {@code "推断"} 结果（含跨层逆向追溯 {@code basis_positions}）。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitLookupTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String CHILD_TASK_TYPE_JSON = """
            {
              "identifier": "def/mysql_lookup/sub_task",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发子任务",
              "params": [
                {
                  "identifier": "parent_due",
                  "name": "父级截止日",
                  "quantity": "必填",
                  "type": "def/core/time_point"
                }
              ],
              "sentence": "子任务{task_title}，计划于{finish_date}完成。",
              "fields": [
                {
                  "identifier": "task_title",
                  "name": "任务名",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "子任务名称"
                },
                {
                  "identifier": "finish_date",
                  "name": "完成日",
                  "quantity": "必填",
                  "type": "def/core/time_point",
                  "description": "计划完成日期",
                  "field_checks": [
                    {
                      "scope": "本身",
                      "form": "表达式",
                      "content": "{finish_date} 不高于 {$parent_due}"
                    }
                  ]
                }
              ]
            }
            """;

    private static final String ROOT_PLAN_TYPE_JSON = """
            {
              "identifier": "def/mysql_lookup/root_plan",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发总计划",
              "sentence": "总计划截止{due_date}，包含{sub}。",
              "fields": [
                {
                  "identifier": "due_date",
                  "name": "总截止日",
                  "quantity": "必填",
                  "type": "def/core/time_point",
                  "description": "总计划截止日期"
                },
                {
                  "identifier": "sub",
                  "name": "子项",
                  "quantity": "必填",
                  "type": "def/mysql_lookup/sub_task@1",
                  "arguments": [
                    { "param": "parent_due", "value": "{due_date}" }
                  ],
                  "description": "下属子任务"
                }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitLookupTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
        assertThat(targetDbName).startsWith("baton_check_");
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(queryText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
        }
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

    public static DbCapabilities.SandboxSession openCleanMySqlLookupSession(boolean seedBuiltins) throws SQLException {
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
                // 下一次 openCleanMySqlLookupSession 或 @AfterAll 时统一清理
            }
        };
    }

    // =========================================================================
    // 1. 全量 58 条 TC-RUN-LOOKUP 在真实 MySQL InnoDB 上规范键序与后状态核对
    // =========================================================================

    @Test
    void tcRunLookupAll58CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        AiCapabilities.registerAll(builder, MySqlUnitLookupTest::openCleanMySqlLookupSession);
        UnitCapabilities.registerAll(builder, MySqlUnitLookupTest::openCleanMySqlLookupSession);
        RunCapabilities.registerAll(builder, MySqlUnitLookupTest::openCleanMySqlLookupSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitLookupTest.class.getResourceAsStream("/lang/TC-RUN-LOOKUP.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(58);

        CaseRunner runner = new CaseRunner(registry);
        int okCount = 0;
        int errCount = 0;
        Map<String, Integer> byCap = new HashMap<>();

        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            if (item.expect().has("ok")) {
                okCount++;
            } else {
                errCount++;
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(okCount).isEqualTo(28);
        assertThat(errCount).isEqualTo(30);
        assertThat(byCap)
                .containsEntry(AiCapabilities.CALL, 9)
                .containsEntry(AiCapabilities.CALL_SEQUENCE, 3)
                .containsEntry(UnitCapabilities.LOOKUP, 41)
                .containsEntry(RunCapabilities.EXECUTE, 4)
                .containsEntry(RunCapabilities.RESUME, 1);
        System.out.printf(
                "[MySqlUnitLookupTest] TC-RUN-LOOKUP 在 MySQL (%s) 上运行完成：58 个全部通过（28 正 / 30 反），0 失败%n",
                targetDbName
        );
    }

    // =========================================================================
    // 2. 双线程 CyclicBarrier 同执行同子实例必填字段并发 unit.lookup（回查并入素材 + 上报派发不足）
    // =========================================================================

    @Test
    void twoThreadsOnSameChildLookupFieldSerializeViaExecutionForUpdateLockWithZeroDuplicateLookbackOrProblem()
            throws Exception {
        openCleanMySqlLookupSession(true);
        JsonNode seedState = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01", "r02"],
                  "executions": [
                    { "execution_id": "r01", "stage": "lk_s1", "entry_type": "def/mysql_lookup/root_plan@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "总计划截止2026-09-30；子任务：网关压测。补记：网关压测计划于2026-09-20完成。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_lookup/root_plan@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "due_date",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "2026-09-30",
                            "source": { "kind": "原文", "materials": ["src/d1/6~15"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "sub",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r02",
                            "source": { "kind": "原文", "materials": ["src/d1/17~25"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/mysql_lookup/sub_task@1",
                      "parent_instance_id": "r01",
                      "parent_field": "sub",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1/17~25", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "task_title",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "网关压测",
                            "source": { "kind": "原文", "materials": ["src/d1/21~24"] },
                            "status": "已确认"
                          }
                        },
                        { "field": "finish_date", "status": "待处理" }
                      ]
                    }
                  ]
                }
                """.formatted(CHILD_TASK_TYPE_JSON, ROOT_PLAN_TYPE_JSON));

        ObjectNode before = UnitStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.LOOKUP);
        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);

        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger winnerCount = new AtomicInteger();
        AtomicInteger notPendingCount = new AtomicInteger();
        List<LookupResult> winners = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        LookupResult res = service.lookup(
                                "r02",
                                "finish_date",
                                null,
                                "fake-default",
                                "v1",
                                req -> {
                                    if (req.callKind() == AiCallKind.EXTRACT) {
                                        if (req.promptText().contains("补记：网关压测计划于2026-09-20完成")) {
                                            return new BackendReply.ReplyText(
                                                    "{\"found\":true,\"value\":\"2026-09-20\",\"quote\":\"网关压测计划于2026-09-20完成\"}"
                                            );
                                        }
                                        return new BackendReply.ReplyText("{\"found\":false,\"result\":\"没有\"}");
                                    }
                                    if (req.callKind() == AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION) {
                                        return new BackendReply.ReplyText(
                                                "{\"conclusion\":\"是\",\"reason\":\"父级补记明确指向子任务网关压测的完成日期\"}"
                                        );
                                    }
                                    throw new IllegalStateException("预期外 AI 调用种类: " + req.callKind());
                                }
                        );
                        synchronized (winners) {
                            winners.add(res);
                        }
                        winnerCount.incrementAndGet();
                    } catch (UnitException ex) {
                        assertThat(ex.errorCode()).isEqualTo(UnitErrorCode.FIELD_NOT_PENDING);
                        notPendingCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(winnerCount.get()).isEqualTo(1);
        assertThat(notPendingCount.get()).isEqualTo(1);
        LookupResult winner = winners.get(0);
        assertThat(winner.resolution()).isEqualTo("原文（回查）");
        assertThat(winner.instance().materials()).hasSize(2);
        assertThat(winner.instance().materials().get(1).source()).isEqualTo(InstanceMaterialSource.LOOKBACK);

        FieldStateSnapshot finishState = Objects.requireNonNull(
                UnitValueCodec.findFieldState(winner.instance(), "finish_date")
        );
        assertThat(finishState.status()).isEqualTo(FieldStatus.CONFIRMED);
        assertThat(finishState.result().source().kind()).isEqualTo(ValueSourceKind.LOOKBACK);

        try (Connection conn = mysqlDataSource.getConnection()) {
            // 子实例 r02 恰好 1 条初始素材 + 1 条回查并入素材，零重复追加
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM run_instance_material WHERE source_kind = 'LOOKBACK'"
            )).isEqualTo(1L);
            // 问题表恰好 1 条自动解决 MISSING + 1 条已交给设计 UNDER_DISPATCHED，零重复上报
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM run_problem WHERE kind = 'UNDER_DISPATCHED'"
            )).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem")).isEqualTo(2L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(3L);
        }

        ObjectNode after = UnitStateExporter.read(mysqlDataSource);
        ObjectNode okResp = NF.objectNode();
        okResp.set("ok", UnitStateExporter.toLookupResultJson(winner));
        ObjectNode inputNode = NF.objectNode()
                .put("instance_id", "r02")
                .put("field", "finish_date");
        assertThat(UnitStateExpectation.verify(UnitErrorCode.CAP_LOOKUP, inputNode, okResp, before, after))
                .isEmpty();
    }

    // =========================================================================
    // 3. 8 线程跨 8 个执行并发执行同去标识指纹三段查找链（本实例缺失 -> 父回查未果 -> 推断 + 推断核验）
    // =========================================================================

    @Test
    void eightThreadsAcrossEightExecutionsWithSameStrippedFingerprintRunThreeStageLookupChainWithZeroDeadlock()
            throws Exception {
        openCleanMySqlLookupSession(true);
        int threadCount = 8;

        ObjectNode seedState = NF.objectNode();
        ArrayNode finalized = seedState.putArray("finalized");
        finalized.add(MAPPER.readTree(CHILD_TASK_TYPE_JSON));
        finalized.add(MAPPER.readTree(ROOT_PLAN_TYPE_JSON));
        ArrayNode allocIds = seedState.putArray("allocated_ids");
        ArrayNode executions = seedState.putArray("executions");
        ArrayNode docs = seedState.putArray("material_docs");
        ArrayNode instances = seedState.putArray("instances");

        Map<String, String> childIdByExec = new HashMap<>();
        for (int i = 1; i <= threadCount; i++) {
            String eid = String.format("r%02d", i * 2 - 1);
            String cid = String.format("r%02d", i * 2);
            childIdByExec.put(eid, cid);
            allocIds.add(eid);
            allocIds.add(cid);

            executions.addObject()
                    .put("execution_id", eid)
                    .put("stage", "lk_s1")
                    .put("entry_type", "def/mysql_lookup/root_plan@1")
                    .put("status", "执行中");
            docs.addObject()
                    .put("execution_id", eid)
                    .put("doc", "src/d1")
                    .put("source", "原始数据")
                    .put("content", "总计划截止2026-09-30；子任务：网关压测，须与总计划截止日同日收官。");

            ObjectNode rootInst = instances.addObject();
            rootInst.put("instance_id", eid);
            rootInst.put("execution_id", eid);
            rootInst.put("type", "def/mysql_lookup/root_plan@1");
            rootInst.put("status", "处理中");
            rootInst.put("voided", false);
            rootInst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            ArrayNode rootFields = rootInst.putArray("fields");
            ObjectNode dueField = rootFields.addObject();
            dueField.put("field", "due_date").put("status", "已确认");
            ObjectNode dueRes = dueField.putObject("result");
            dueRes.put("value_kind", "字面量").put("value", "2026-09-30").put("status", "已确认");
            dueRes.putObject("source").put("kind", "原文").putArray("materials").add("src/d1/6~15");

            ObjectNode subField = rootFields.addObject();
            subField.put("field", "sub").put("status", "已确认");
            ObjectNode subRes = subField.putObject("result");
            subRes.put("value_kind", "下层实例").put("child_instance_id", cid).put("status", "已确认");
            subRes.putObject("source").put("kind", "原文").putArray("materials").add("src/d1/17~38");

            ObjectNode childInst = instances.addObject();
            childInst.put("instance_id", cid);
            childInst.put("execution_id", eid);
            childInst.put("type", "def/mysql_lookup/sub_task@1");
            childInst.put("parent_instance_id", eid);
            childInst.put("parent_field", "sub");
            childInst.put("status", "处理中");
            childInst.put("voided", false);
            childInst.putArray("materials").addObject()
                    .put("position", "src/d1/17~38")
                    .put("source", "上层传下");
            ArrayNode childFields = childInst.putArray("fields");
            ObjectNode titleField = childFields.addObject();
            titleField.put("field", "task_title").put("status", "已确认");
            ObjectNode titleRes = titleField.putObject("result");
            titleRes.put("value_kind", "字面量").put("value", "网关压测").put("status", "已确认");
            titleRes.putObject("source").put("kind", "原文").putArray("materials").add("src/d1/21~24");
            childFields.addObject().put("field", "finish_date").put("status", "待处理");
        }

        UnitStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.LOOKUP);
        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);

        CyclicBarrier startBarrier = new CyclicBarrier(threadCount);
        CyclicBarrier inferBarrier = new CyclicBarrier(threadCount);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<LookupResult>> tasks = new ArrayList<>(threadCount);
            for (int i = 1; i <= threadCount; i++) {
                String eid = String.format("r%02d", i * 2 - 1);
                String cid = childIdByExec.get(eid);
                tasks.add(() -> {
                    startBarrier.await(10, TimeUnit.SECONDS);
                    return service.lookup(
                            cid,
                            "finish_date",
                            null,
                            "fake-default",
                            "v1",
                            req -> {
                                if (req.callKind() == AiCallKind.EXTRACT) {
                                    return new BackendReply.ReplyText("{\"found\":false,\"result\":\"没有\"}");
                                }
                                if (req.callKind() == AiCallKind.INFER) {
                                    try {
                                        inferBarrier.await(500, TimeUnit.MILLISECONDS);
                                    } catch (Exception ignored) {
                                        // 部分线程已命中刚提交的缓存时放行其余线程
                                    }
                                    return new BackendReply.ReplyText(
                                            "{\"found\":true,\"value\":\"2026-09-30\","
                                                    + "\"basis_fields\":[\"任务名\",\"父级截止日\"],"
                                                    + "\"evidence_quotes\":[\"须与总计划截止日同日收官\"],"
                                                    + "\"reasoning\":\"子任务须与父级总计划截止日同日收官，故完成日为2026-09-30\"}"
                                    );
                                }
                                if (req.callKind() == AiCallKind.VERIFY_INFERENCE) {
                                    return new BackendReply.ReplyText(
                                            "{\"conclusion\":\"是\",\"reason\":\"依据父级截止日参数与同日收官原文推断充分成立\"}"
                                    );
                                }
                                throw new IllegalStateException("预期外 AI 调用种类: " + req.callKind());
                            }
                    );
                });
            }

            List<Future<LookupResult>> futures = pool.invokeAll(tasks, 45, TimeUnit.SECONDS);
            for (int i = 0; i < threadCount; i++) {
                String eid = String.format("r%02d", (i + 1) * 2 - 1);
                String cid = childIdByExec.get(eid);
                LookupResult res = futures.get(i).get(10, TimeUnit.SECONDS);
                assertThat(res.resolution()).isEqualTo("推断");
                FieldStateSnapshot finishField = Objects.requireNonNull(
                        UnitValueCodec.findFieldState(res.instance(), "finish_date")
                );
                assertThat(finishField.status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(finishField.result().literalValue()).isEqualTo("2026-09-30");
                assertThat(finishField.result().source().kind()).isEqualTo(ValueSourceKind.INFERENCE);
                assertThat(finishField.result().source().basisPositions()).containsExactly(
                        "inst/lk_s1[" + eid + "]/sub[" + cid + "]/task_title",
                        "inst/lk_s1[" + eid + "]/due_date"
                );
            }
        } finally {
            pool.shutdownNow();
        }

        try (Connection conn = mysqlDataSource.getConnection()) {
            // 4 个去标识调用指纹（本实例抽取、父回查抽取、推断、推断核验），每个指纹在 ai_cache 仅精确写入 1 行
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(4L);
            assertThat(queryCount(conn, "SELECT COUNT(DISTINCT fingerprint) FROM ai_cache")).isEqualTo(4L);
            // 8 个执行 × 每执行 4 次调用 = 32 条 SUCCESS 调用留痕
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'"))
                    .isEqualTo(threadCount * 4L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log"))
                    .isEqualTo(threadCount * 4L);
        }

        ObjectNode exportedAfter = UnitStateExporter.read(mysqlDataSource);
        assertThat(exportedAfter.path("ai_cache")).hasSize(4);
        assertThat(exportedAfter.path("ai_call_logs")).hasSize(threadCount * 4);
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static String queryText(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }
}
