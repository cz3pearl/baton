package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.2 完整验证：
 * <ol>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-RUN-VAL.json} 全量 60 条用例（30 正例 / 30 反例），
 *       断言规范 JSON 键序与十项强不变量和 H2 逐字节一致；</li>
 *   <li>并发测试 ①：双线程 {@link CyclicBarrier} 同时对同一执行同一实例的同一待处理值字段调用 {@code unit.value_field}，
 *       验证在 {@code run_execution} 主键 {@code FOR UPDATE} 锁保护下恰好 1 线程成功确认、1 线程返回 {@code FIELD_NOT_PENDING} 且零脏写；</li>
 *   <li>并发测试 ②：8 线程同时对 8 个不同执行中具有相同去标识指纹的值字段首次调用 {@code unit.value_field}，
 *       验证单连接事务下 {@code fk_ai_call_log_execution} 零死锁、{@code ai_cache} 经 {@code Savepoint} 唯一键回退精确写入 1 行、
 *       {@code ai_call_log} 精确写入 8 行 {@code SUCCESS} 且 8 个实例字段全部确认为预期值。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitValueFieldTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String ENTRY_TYPE_JSON = """
            {
              "identifier": "def/mysql_val/schedule",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发验证日程",
              "sentence": "会议为{event_name}。",
              "fields": [
                {
                  "identifier": "event_name",
                  "name": "会议名称",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "会议正式名称"
                }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitValueFieldTest");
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
    void tcRunValAll60CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitValueFieldTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitValueFieldTest.class.getResourceAsStream("/lang/TC-RUN-VAL.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(60);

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

        assertThat(okCount).isEqualTo(30);
        assertThat(errCount).isEqualTo(30);
        System.out.printf("[MySqlUnitValueFieldTest] TC-RUN-VAL 在 MySQL (%s) 上运行完成：60 个通过（30 正 / 30 反），0 失败%n", targetDbName);
    }

    @Test
    void twoThreadsOnSameExecutionAndFieldSerializeCleanlyViaExecutionForUpdateLock() throws Exception {
        openCleanMySqlUnitSession(true);
        JsonNode seedState = MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_val/schedule@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "架构评审会定于今日下午召开。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_val/schedule@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "event_name", "quantity": "必填", "status": "待处理" }
                      ]
                    }
                  ]
                }
                """.formatted(ENTRY_TYPE_JSON));
        UnitStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.VALUE_FIELD);

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger notPendingCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        ValueFieldResult res = service.valueField(
                                "r01",
                                "event_name",
                                Map.of(),
                                "fake-default",
                                "v1",
                                ctx -> new BackendReply.ReplyText(
                                        "{\"found\":true,\"value\":\"架构评审会\",\"quote\":\"架构评审会\"}"
                                )
                        );
                        assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                        assertThat(res.instance().fields().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
                        assertThat(res.instance().fields().get(0).result().literalValue()).isEqualTo("架构评审会");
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
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(1L);
        }
    }

    @Test
    void eightThreadsAcrossEightExecutionsWithSameStrippedFingerprintCommitCleanlyWithZeroFkDeadlock()
            throws Exception {
        openCleanMySqlUnitSession(true);
        int threadCount = 8;

        ObjectNode seedState = NF.objectNode();
        seedState.putArray("finalized").add(MAPPER.readTree(ENTRY_TYPE_JSON));
        ArrayNode allocIds = seedState.putArray("allocated_ids");
        ArrayNode executions = seedState.putArray("executions");
        ArrayNode docs = seedState.putArray("material_docs");
        ArrayNode instances = seedState.putArray("instances");

        for (int i = 1; i <= threadCount; i++) {
            String eid = String.format("r%02d", i);
            allocIds.add(eid);
            executions.addObject()
                    .put("execution_id", eid)
                    .put("stage", "s1")
                    .put("entry_type", "def/mysql_val/schedule@1")
                    .put("status", "执行中");
            docs.addObject()
                    .put("execution_id", eid)
                    .put("doc", "src/d1")
                    .put("source", "原始数据")
                    .put("content", "跨执行同指纹并发会议：架构评审会准时召开。");
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", eid);
            inst.put("execution_id", eid);
            inst.put("type", "def/mysql_val/schedule@1");
            inst.put("status", "处理中");
            inst.put("voided", false);
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            inst.putArray("fields").addObject()
                    .put("field", "event_name")
                    .put("quantity", "必填")
                    .put("status", "待处理");
        }
        UnitStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.VALUE_FIELD);

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        CyclicBarrier startBarrier = new CyclicBarrier(threadCount);
        CyclicBarrier backendBarrier = new CyclicBarrier(threadCount);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<ValueFieldResult>> tasks = new ArrayList<>(threadCount);
            for (int i = 1; i <= threadCount; i++) {
                String eid = String.format("r%02d", i);
                tasks.add(() -> {
                    startBarrier.await(10, TimeUnit.SECONDS);
                    return service.valueField(
                            eid,
                            "event_name",
                            Map.of(),
                            "fake-default",
                            "v1",
                            ctx -> {
                                try {
                                    // 促使全部未命中缓存在同一时刻竞争 uk_ai_cache_fingerprint 与 fk_ai_call_log_execution
                                    backendBarrier.await(500, TimeUnit.MILLISECONDS);
                                } catch (Exception ignored) {
                                    // 若部分线程因前序线程已提交而直接命中缓存，放行其余线程
                                }
                                return new BackendReply.ReplyText(
                                        "{\"found\":true,\"value\":\"架构评审会\",\"quote\":\"架构评审会\"}"
                                );
                            }
                    );
                });
            }
            List<Future<ValueFieldResult>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<ValueFieldResult> future : futures) {
                ValueFieldResult res = future.get(10, TimeUnit.SECONDS);
                assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                assertThat(res.instance().fields().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(res.instance().fields().get(0).result().literalValue()).isEqualTo("架构评审会");
            }
        } finally {
            pool.shutdownNow();
        }

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'"))
                    .isEqualTo(threadCount);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log"))
                    .isEqualTo(threadCount);
        }

        ObjectNode exportedAfter = UnitStateExporter.read(mysqlDataSource);
        assertThat(exportedAfter.path("ai_cache")).hasSize(1);
        assertThat(exportedAfter.path("ai_call_logs")).hasSize(threadCount);
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
