package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceStatus;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.5 完整验证：
 * <ol>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-RUN-CHK.json} 全量 50 条用例（27 正 / 23 反），
 *       断言规范 JSON 键序与十项强不变量和 H2 100% 一致；</li>
 *   <li>MySQL InnoDB 列宽物理边界与整单原子回滚实测：
 *       ① 矛盾局部重抽写入 4000 vs 4001 字符 {@code run_field_value.literal_value VARCHAR(4000)}；
 *       ② 实例级自然语言类型校验 512 vs 513 字符 {@code ai_call_log.instance_position VARCHAR(512)}
 *         （验证前序表达式校验已产生的局部重抽缓存、日志、问题与字段变更在 513 字符超限时整单原子回滚，{@code after == before}）；</li>
 *   <li>MySQL 并发排他与跨执行去实例标识缓存去重实测：
 *       ① 同执行双线程 {@link CyclicBarrier} 对同一含矛盾可局部重抽实例并发调用 {@code typeCheck}，验证 {@code FOR UPDATE}
 *          排他串行无撕裂（首线程重抽修复矛盾后，次线程直接判定通过，无重复问题或死锁）；
 *       ② 8 线程跨 8 个不同执行对同去标识指纹的自然语言类型校验并发调用 {@code typeCheck}，验证零死锁、{@code ai_cache}
 *          经 {@code Savepoint} 精确只写 1 行、{@code ai_call_log} 精确写 8 行 {@code SUCCESS}，第 9 个执行 100% 命中缓存。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitTypeCheckTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String CONC_BUDGET_TYPE_JSON = """
            {
              "identifier": "def/mysql_chk/budget",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发预算核对",
              "sentence": "备注{note}下界{low}上界{high}。",
              "fields": [
                {
                  "identifier": "note",
                  "name": "备注",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "预算备注说明"
                },
                {
                  "identifier": "low",
                  "name": "下界",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "最小预算"
                },
                {
                  "identifier": "high",
                  "name": "上界",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "最大预算"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{low} 不高于 {high}"
                },
                {
                  "scope": "本身",
                  "form": "自然语言",
                  "content": "{note} 与 {low} 及 {high} 口径一致"
                }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitTypeCheckTest");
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

    public static DbCapabilities.SandboxSession openCleanMySqlUnitSession(boolean seedBuiltins) throws SQLException {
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
                // 下一次 openCleanMySqlUnitSession 或 @AfterAll 时统一清理
            }
        };
    }

    @Test
    void tcRunChkAll50CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitTypeCheckTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitTypeCheckTest.class.getResourceAsStream("/lang/TC-RUN-CHK.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(50);

        CaseRunner runner = new CaseRunner(registry);
        int okCount = 0;
        int errCount = 0;
        for (CaseGroupFile.CaseItem item : group.cases()) {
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

        assertThat(okCount).isEqualTo(27);
        assertThat(errCount).isEqualTo(23);
        System.out.printf(
                "[MySqlUnitTypeCheckTest] TC-RUN-CHK 在 MySQL (%s) 上运行完成：50 个通过（27 正 / 23 反），0 失败%n",
                targetDbName
        );
    }

    @Test
    void mysqlColumnWidthPhysicalBoundariesForLocalReextract4001AndInstancePosition512Vs513RollbackAtomically()
            throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitTypeCheckTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        // 1. 矛盾局部重抽写入 4000 字符字面量成功 vs 4001 字符超出 run_field_value.literal_value VARCHAR(4000) 整单回滚
        String note4000 = "甲".repeat(4000);
        String note4001 = "乙".repeat(4001);
        String docContent = "初填备注短文；重抽4000：" + note4000 + "；重抽4001：" + note4001 + "；预算100至200。";

        for (int len : List.of(4000, 4001)) {
            String reextractedNote = (len == 4000) ? note4000 : note4001;
            JsonNode req = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [%s],
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_chk/budget@1", "status": "执行中" }
                        ],
                        "material_docs": [
                          { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "%s" }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/mysql_chk/budget@1",
                            "status": "处理中",
                            "materials": [{ "position": "src/d1", "source": "上层传下" }],
                            "fields": [
                              {
                                "field": "note", "quantity": "必填", "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "短文", "source": { "kind": "原文", "materials": ["src/d1/5~6"] }, "status": "已确认" }
                              },
                              {
                                "field": "low", "quantity": "必填", "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "100", "source": { "kind": "原文", "materials": ["src/d1/1~3"] }, "status": "已确认" }
                              },
                              {
                                "field": "high", "quantity": "必填", "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "200", "source": { "kind": "原文", "materials": ["src/d1/1~3"] }, "status": "已确认" }
                              }
                            ]
                          }
                        ]
                      },
                      "instance_id": "r01",
                      "check_index": 2,
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          {
                            "call_kind": "类型校验（自然语言）",
                            "times": 1,
                            "reply_json": {
                              "conclusion": "否",
                              "involved_fields": ["note"],
                              "reason": "初填备注短文不完整需重抽"
                            }
                          },
                          {
                            "call_kind": "抽取",
                            "match": { "field_name": "备注", "is_retry": true },
                            "reply_json": {
                              "found": true,
                              "value": "%s",
                              "quote": "%s"
                            }
                          },
                          {
                            "call_kind": "类型校验（自然语言）",
                            "times": 1,
                            "reply_json": {
                              "conclusion": "是",
                              "reason": "重抽后备注与预算口径一致"
                            }
                          }
                        ]
                      }
                    }
                    """.formatted(CONC_BUDGET_TYPE_JSON, docContent, reextractedNote, reextractedNote));

            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.TYPE_CHECK, req);
            JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                    .verify(req, resp, ctx.attachments())).isEmpty();

            if (len == 4000) {
                assertThat(resp.has("ok")).isTrue();
                assertThat(resp.path("ok").path("check_results").get(0).path("status").asText())
                        .isEqualTo("重试后通过");
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryCount(
                            conn,
                            "SELECT CHAR_LENGTH(literal_value) FROM run_field_value WHERE literal_value LIKE '甲%'"
                    )).isEqualTo(4000L);
                }
            } else {
                assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
                assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem")).isZero();
                    assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isZero();
                    assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isZero();
                }
            }
        }

        // 2. 深层实例链 inst.position() 512 字符精确落库 vs 513 字符触发 STORAGE_CONFLICT 整单原子回滚
        ObjectNode req512 = UnitTypeCheckRuntimeTest.buildDeepPositionTypeCheckRequest(512);
        CallContext ctx512 = registry.newCallContext();
        JsonNode resp512 = ctx512.call(UnitCapabilities.TYPE_CHECK, req512);
        assertThat(resp512.has("ok")).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                .verify(req512, resp512, ctx512.attachments())).isEmpty();
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(
                    conn,
                    "SELECT CHAR_LENGTH(instance_position) FROM ai_call_log WHERE call_kind = '类型校验（自然语言）'"
            )).isEqualTo(512L);
        }

        ObjectNode req513 = UnitTypeCheckRuntimeTest.buildDeepPositionTypeCheckRequest(513);
        CallContext ctx513 = registry.newCallContext();
        JsonNode resp513 = ctx513.call(UnitCapabilities.TYPE_CHECK, req513);
        assertThat(resp513).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
        JsonNode states513 = ctx513.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(CanonicalJsonPrinter.printJsonNode(states513.get("after")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(states513.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                .verify(req513, resp513, ctx513.attachments())).isEmpty();
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem")).isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isZero();
        }
    }

    @Test
    void sameExecutionTwoThreadsSerializeViaForUpdateAndCrossExecutionEightThreadsDeduplicateCacheViaSavepoint()
            throws Exception {
        // 1. 同执行双线程并发对含矛盾可局部重抽实例调用 typeCheck：FOR UPDATE 行锁串行保护下无撕裂、无重复问题
        openCleanMySqlUnitSession(true);
        JsonNode sameExecState = MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_chk/budget@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "常规预算：初填300（实际更正为80），上限200。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_chk/budget@1",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "note", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "常规预算", "source": { "kind": "原文", "materials": ["src/d1/1~4"] }, "status": "已确认" }
                        },
                        {
                          "field": "low", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "300", "source": { "kind": "原文", "materials": ["src/d1/8~10"] }, "status": "已确认" }
                        },
                        {
                          "field": "high", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "200", "source": { "kind": "原文", "materials": ["src/d1/23~25"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(CONC_BUDGET_TYPE_JSON));
        UnitStateSeeder.seed(mysqlDataSource, sameExecState, true, UnitCapabilities.TYPE_CHECK);

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        AiInvocationBackend sameExecBackend = ctx -> {
            if (ctx.callKind() == AiCallKind.EXTRACT) {
                String fname = ctx.canonicalInput().path("field").path("name").asText();
                if ("下界".equals(fname)) {
                    return new BackendReply.ReplyText("{\"found\":true,\"value\":\"80\",\"quote\":\"80\"}");
                }
                return new BackendReply.ReplyText("{\"found\":true,\"value\":\"200\",\"quote\":\"200\"}");
            }
            return new BackendReply.ReplyText("{\"conclusion\":\"是\",\"reason\":\"口径一致\"}");
        };

        CyclicBarrier twoBarrier = new CyclicBarrier(2);
        ExecutorService twoPool = Executors.newFixedThreadPool(2);
        List<TypeCheckResult> sameExecResults = new ArrayList<>(2);
        try {
            List<Future<TypeCheckResult>> futures = new ArrayList<>(2);
            for (int t = 0; t < 2; t++) {
                futures.add(twoPool.submit(() -> {
                    twoBarrier.await(10, TimeUnit.SECONDS);
                    return service.typeCheck("r01", Map.of(), 1, "fake-default", "v1", sameExecBackend);
                }));
            }
            for (Future<TypeCheckResult> f : futures) {
                sameExecResults.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            twoPool.shutdownNow();
        }

        List<String> firstCheckStatuses = sameExecResults.stream()
                .map(r -> r.checkResults().get(0).status())
                .toList();
        // 首获锁线程局部重抽修复矛盾返回 "重试后通过"（新增 1 条问题 p1），次获锁线程读到修复后新值直接返回 "通过"（新增 0 条问题）
        assertThat(firstCheckStatuses).containsExactlyInAnyOrder("重试后通过", "通过");
        for (TypeCheckResult r : sameExecResults) {
            assertThat(r.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(UnitValueCodec.findFieldState(r.instance(), "low").status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(UnitValueCodec.findFieldState(r.instance(), "low").result().literalValue()).isEqualTo("80");
        }
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident")).isEqualTo(1L);
        }

        // 2. 跨 8 个执行并发对相同去标识指纹的自然语言类型校验发起调用：Savepoint 唯一键去重 + 第 9 个执行 100% 命中缓存
        openCleanMySqlUnitSession(true);
        int threadCount = 8;
        int totalExecutions = threadCount + 1;

        ObjectNode multiExecState = NF.objectNode();
        multiExecState.putArray("finalized").add(MAPPER.readTree(CONC_BUDGET_TYPE_JSON));
        ArrayNode allocIds = multiExecState.putArray("allocated_ids");
        ArrayNode executions = multiExecState.putArray("executions");
        ArrayNode docs = multiExecState.putArray("material_docs");
        ArrayNode instances = multiExecState.putArray("instances");

        for (int i = 1; i <= totalExecutions; i++) {
            String eid = String.format("r%02d", i);
            allocIds.add(eid);
            executions.addObject()
                    .put("execution_id", eid)
                    .put("stage", "s1")
                    .put("entry_type", "def/mysql_chk/budget@1")
                    .put("status", "执行中");
            docs.addObject()
                    .put("execution_id", eid)
                    .put("doc", "src/d1")
                    .put("source", "原始数据")
                    .put("content", "并发核对预算：下界100，上界200。");
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", eid);
            inst.put("execution_id", eid);
            inst.put("type", "def/mysql_chk/budget@1");
            inst.put("status", "处理中");
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            ArrayNode fields = inst.putArray("fields");
            // note 故意填入含当前实例标识的实例位置文本 "inst/s1[r0X]/note"，检验 bindings[*].value 去实例标识指纹归一化！
            addConfirmedLiteralField(fields, "note", "inst/s1[" + eid + "]/note", "src/d1/1~6");
            addConfirmedLiteralField(fields, "low", "100", "src/d1/10~12");
            addConfirmedLiteralField(fields, "high", "200", "src/d1/16~18");
        }
        UnitStateSeeder.seed(mysqlDataSource, multiExecState, true, UnitCapabilities.TYPE_CHECK);

        CyclicBarrier eightBarrier = new CyclicBarrier(threadCount);
        ExecutorService eightPool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<TypeCheckResult>> tasks = new ArrayList<>(threadCount);
            for (int i = 1; i <= threadCount; i++) {
                String eid = String.format("r%02d", i);
                tasks.add(() -> {
                    eightBarrier.await(10, TimeUnit.SECONDS);
                    return service.typeCheck(
                            eid,
                            Map.of(),
                            2,
                            "fake-default",
                            "v1",
                            ctx -> {
                                assertThat(ctx.callKind()).isEqualTo(AiCallKind.TYPE_CHECK_NL);
                                assertThat(ctx.instancePosition()).isEqualTo("inst/s1[" + eid + "]");
                                return new BackendReply.ReplyText(
                                        "{\"conclusion\":\"是\",\"reason\":\"跨执行并发自然语言类型校验通过\"}"
                                );
                            }
                    );
                });
            }
            List<Future<TypeCheckResult>> futures = eightPool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<TypeCheckResult> future : futures) {
                TypeCheckResult res = future.get(10, TimeUnit.SECONDS);
                assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                assertThat(res.checkResults()).hasSize(1);
                assertThat(res.checkResults().get(0).checkIndex()).isEqualTo(2);
                assertThat(res.checkResults().get(0).status()).isEqualTo("通过");
            }
        } finally {
            eightPool.shutdownNow();
        }

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '类型校验（自然语言）'"))
                    .isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'"))
                    .isEqualTo(threadCount);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'FAILED'")).isZero();
        }

        // 第 9 个执行 r09：bindings[*].value 为 "inst/s1[r09]/note"，去标识后同指纹，100% 命中缓存（0 次后端调用）
        String followUpEid = String.format("r%02d", totalExecutions);
        TypeCheckResult followUpRes = service.typeCheck(
                followUpEid,
                Map.of(),
                2,
                "fake-default",
                "v1",
                ctx -> {
                    throw new AssertionError("第 9 个执行跨实例同指纹调用必须 100% 命中缓存，不应调用后端: " + ctx);
                }
        );
        assertThat(followUpRes.checkResults()).hasSize(1);
        assertThat(followUpRes.checkResults().get(0).status()).isEqualTo("通过");

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(totalExecutions);
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM ai_call_log WHERE cache_hit = 1 AND status = 'SUCCESS'"
            )).isGreaterThanOrEqualTo(1L);
        }
    }

    private static void addConfirmedLiteralField(
            ArrayNode fields,
            String fieldIdent,
            String value,
            String materialPos
    ) {
        ObjectNode f = fields.addObject();
        f.put("field", fieldIdent);
        f.put("quantity", "必填");
        f.put("status", "已确认");
        ObjectNode res = f.putObject("result");
        res.put("value_kind", "字面量");
        res.put("value", value);
        ObjectNode src = res.putObject("source");
        src.put("kind", "原文");
        src.putArray("materials").add(materialPos);
        res.put("status", "已确认");
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
