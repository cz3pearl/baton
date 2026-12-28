package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.3 完整验证：
 * <ol>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-RUN-COMP.json} 全量 46 条用例（17 正例 / 29 反例），
 *       断言规范 JSON 键序与十项强不变量和 H2 逐字节一致；</li>
 *   <li>并发测试 ①：双线程 {@link CyclicBarrier} 同时对同一执行、同一父实例、同一待处理复合字段调用 {@code unit.composite_field}，
 *       验证在 {@code run_execution} 主键 {@code FOR UPDATE} 排他行锁保护下恰好 1 线程成功创建子实例、1 线程返回
 *       {@code FIELD_NOT_PENDING}，零孤儿子实例、零多余标识消耗；</li>
 *   <li>并发测试 ②：8 线程同时对 8 个不同执行中具有相同去标识指纹的复合字段并发执行 {@code "定位出处"} 与递归子字段 {@code "抽取"}，
 *       验证单连接事务下零 InnoDB 死锁、每个去标识指纹在 {@code ai_cache} 经 {@code Savepoint} 唯一键回退精确写入 1 行、
 *       {@code "定位出处"} 与两个子字段 {@code "抽取"} 的 {@code ai_call_log} 各精确写入 8 行 {@code SUCCESS}，
 *       且紧随其后的第 9 笔跨执行调用 100% 命中 {@code cache_hit = true} 零后端触发。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitCompositeFieldTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String LEAF_ADDR_JSON = """
            {
              "identifier": "def/mysql_comp/leaf_addr",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "办公地址",
              "description": "并发测试办公地址",
              "sentence": "{city}市{street}。",
              "fields": [
                {
                  "identifier": "city",
                  "name": "城市",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "所在城市"
                },
                {
                  "identifier": "street",
                  "name": "街道",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "所在街道"
                }
              ]
            }
            """;

    private static final String ENTRY_HOST_JSON = """
            {
              "identifier": "def/mysql_comp/company",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发验证企业",
              "sentence": "企业总部位于{hq_addr}。",
              "fields": [
                {
                  "identifier": "hq_addr",
                  "name": "总部地址",
                  "quantity": "必填",
                  "type": "def/mysql_comp/leaf_addr@1",
                  "description": "正式总部地址"
                }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitCompositeFieldTest");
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
    void tcRunCompAll46CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitCompositeFieldTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitCompositeFieldTest.class.getResourceAsStream("/lang/TC-RUN-COMP.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(46);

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

        assertThat(okCount).isEqualTo(17);
        assertThat(errCount).isEqualTo(29);
        System.out.printf(
                "[MySqlUnitCompositeFieldTest] TC-RUN-COMP 在 MySQL (%s) 上运行完成：46 个通过（17 正 / 29 反），0 失败%n",
                targetDbName
        );
    }

    @Test
    void twoThreadsOnSameExecutionParentAndCompositeFieldSerializeViaForUpdateWithZeroOrphanChild() throws Exception {
        openCleanMySqlUnitSession(true);
        JsonNode seedState = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_comp/company@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "企业正式总部：杭州文三路。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_comp/company@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "hq_addr", "quantity": "必填", "status": "待处理" }
                      ]
                    }
                  ]
                }
                """.formatted(LEAF_ADDR_JSON, ENTRY_HOST_JSON));
        ObjectNode before = UnitStateSeeder.seed(
                mysqlDataSource,
                seedState,
                true,
                UnitCapabilities.COMPOSITE_FIELD
        );

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger notPendingCount = new AtomicInteger();
        AtomicReference<CompositeFieldResult> winnerRef = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        CompositeFieldResult res = service.compositeField(
                                "r01",
                                "hq_addr",
                                Map.of(),
                                true,
                                "fake-default",
                                "v1",
                                ctx -> {
                                    if (ctx.callKind() == AiCallKind.LOCATE_SOURCE) {
                                        return new BackendReply.ReplyText(
                                                "{\"found\":true,\"quote\":\"杭州文三路\"}"
                                        );
                                    }
                                    String fieldName = ctx.canonicalInput().path("field").path("name").asText();
                                    if ("城市".equals(fieldName)) {
                                        return new BackendReply.ReplyText(
                                                "{\"found\":true,\"value\":\"杭州\",\"quote\":\"杭州\"}"
                                        );
                                    }
                                    return new BackendReply.ReplyText(
                                            "{\"found\":true,\"value\":\"文三路\",\"quote\":\"文三路\"}"
                                    );
                                }
                        );
                        assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                        assertThat(res.instance().fields().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
                        assertThat(res.childInstance()).isNotNull();
                        assertThat(res.childInstance().instanceId()).isEqualTo("r02");
                        assertThat(res.childInstance().status()).isEqualTo(InstanceStatus.PROCESSING);
                        assertThat(res.childInstance().fields().get(0).result().literalValue()).isEqualTo("杭州");
                        assertThat(res.childInstance().fields().get(1).result().literalValue()).isEqualTo("文三路");
                        winnerRef.set(res);
                        successCount.incrementAndGet();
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

        assertThat(successCount.get()).isEqualTo(1);
        assertThat(notPendingCount.get()).isEqualTo(1);
        try (Connection conn = mysqlDataSource.getConnection()) {
            // 仅根实例 r01 + 唯一新建子实例 r02，零孤儿子实例、零多余标识分配
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident")).isEqualTo(2L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance")).isEqualTo(2L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'")).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(3L);
        }

        ObjectNode after = UnitStateExporter.read(mysqlDataSource);
        ObjectNode okResp = NF.objectNode();
        okResp.set("ok", UnitStateExporter.toCompositeFieldResultJson(winnerRef.get()));
        ObjectNode req = NF.objectNode();
        req.put("instance_id", "r01");
        req.put("field", "hq_addr");
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.COMPOSITE_FIELD,
                req,
                okResp,
                before,
                after
        )).isEmpty();
    }

    @Test
    void eightThreadsAcrossEightExecutionsWithSameStrippedFingerprintCommitCleanlyWithZeroDeadlockAndFollowUpCacheHit()
            throws Exception {
        openCleanMySqlUnitSession(true);
        int threadCount = 8;
        int totalExecutions = threadCount + 1;

        ObjectNode seedState = NF.objectNode();
        ArrayNode finalizedArr = seedState.putArray("finalized");
        finalizedArr.add(MAPPER.readTree(LEAF_ADDR_JSON));
        finalizedArr.add(MAPPER.readTree(ENTRY_HOST_JSON));
        ArrayNode allocIds = seedState.putArray("allocated_ids");
        ArrayNode executions = seedState.putArray("executions");
        ArrayNode docs = seedState.putArray("material_docs");
        ArrayNode instances = seedState.putArray("instances");

        for (int i = 1; i <= totalExecutions; i++) {
            String eid = String.format("r%02d", i);
            allocIds.add(eid);
            executions.addObject()
                    .put("execution_id", eid)
                    .put("stage", "s1")
                    .put("entry_type", "def/mysql_comp/company@1")
                    .put("status", "执行中");
            docs.addObject()
                    .put("execution_id", eid)
                    .put("doc", "src/d1")
                    .put("source", "原始数据")
                    .put("content", "跨执行同指纹并发企业总部：杭州文三路。");
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", eid);
            inst.put("execution_id", eid);
            inst.put("type", "def/mysql_comp/company@1");
            inst.put("status", "处理中");
            inst.put("voided", false);
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            inst.putArray("fields").addObject()
                    .put("field", "hq_addr")
                    .put("quantity", "必填")
                    .put("status", "待处理");
        }
        UnitStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.COMPOSITE_FIELD);

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        CyclicBarrier startBarrier = new CyclicBarrier(threadCount);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<CompositeFieldResult>> tasks = new ArrayList<>(threadCount);
            for (int i = 1; i <= threadCount; i++) {
                String eid = String.format("r%02d", i);
                tasks.add(() -> {
                    startBarrier.await(10, TimeUnit.SECONDS);
                    return service.compositeField(
                            eid,
                            "hq_addr",
                            Map.of(),
                            true,
                            "fake-default",
                            "v1",
                            ctx -> {
                                if (ctx.callKind() == AiCallKind.LOCATE_SOURCE) {
                                    return new BackendReply.ReplyText(
                                            "{\"found\":true,\"quote\":\"杭州文三路\"}"
                                    );
                                }
                                String fieldName = ctx.canonicalInput().path("field").path("name").asText();
                                if ("城市".equals(fieldName)) {
                                    return new BackendReply.ReplyText(
                                            "{\"found\":true,\"value\":\"杭州\",\"quote\":\"杭州\"}"
                                    );
                                }
                                return new BackendReply.ReplyText(
                                        "{\"found\":true,\"value\":\"文三路\",\"quote\":\"文三路\"}"
                                );
                            }
                    );
                });
            }
            List<Future<CompositeFieldResult>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<CompositeFieldResult> future : futures) {
                CompositeFieldResult res = future.get(10, TimeUnit.SECONDS);
                assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                assertThat(res.instance().fields().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(res.childInstance()).isNotNull();
                assertThat(res.childInstance().status()).isEqualTo(InstanceStatus.PROCESSING);
                assertThat(res.childInstance().fields().get(0).result().literalValue()).isEqualTo("杭州");
                assertThat(res.childInstance().fields().get(1).result().literalValue()).isEqualTo("文三路");
            }
        } finally {
            pool.shutdownNow();
        }

        // 核对第一波 8 线程并发后：每个去标识指纹（定位出处 1 + 子字段抽取 2 = 3 个指纹）在 ai_cache 精确仅 1 行，
        // "定位出处" ai_call_log 精确 8 条 SUCCESS，2 个子字段 "抽取" 各精确 8 条（合计 16 条）SUCCESS，0 条 FAILED
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '定位出处'")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '抽取'")).isEqualTo(2L);
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM ai_call_log WHERE call_kind = '定位出处' AND status = 'SUCCESS'"
            )).isEqualTo(threadCount);
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM ai_call_log WHERE call_kind = '抽取' AND status = 'SUCCESS'"
            )).isEqualTo(threadCount * 2L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'FAILED'")).isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(threadCount * 3L);
        }

        // 紧随其后执行第 9 个执行 r09：必须 100% 命中已提交的 3 条去标识 ai_cache（cache_hit = true），0 次后端调用
        String followUpEid = String.format("r%02d", totalExecutions);
        CompositeFieldResult followUpRes = service.compositeField(
                followUpEid,
                "hq_addr",
                Map.of(),
                true,
                "fake-default",
                "v1",
                ctx -> {
                    throw new AssertionError("第 9 笔跨执行同指纹调用必须 100% 命中缓存，不应触发后端: " + ctx);
                }
        );
        assertThat(followUpRes.childInstance()).isNotNull();
        assertThat(followUpRes.childInstance().fields().get(0).result().literalValue()).isEqualTo("杭州");
        assertThat(followUpRes.childInstance().fields().get(1).result().literalValue()).isEqualTo("文三路");

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(totalExecutions * 3L);
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM ai_call_log WHERE cache_hit = 1 AND status = 'SUCCESS'"
            )).isGreaterThanOrEqualTo(3L);
        }
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
