package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiInvocationBackend;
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
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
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
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.4 完整验证：
 * <ol>
 *   <li>通过与 H2 同源的 {@link CaseRunner} 跑通 {@code TC-RUN-LIST.json} 全量 93 条用例
 *       （{@code unit.list_field} 54 条：28 正 / 26 反；{@code unit.ref_field} 39 条：14 正 / 25 反），
 *       断言规范 JSON 键序与十项强不变量和 H2 逐字节一致；</li>
 *   <li>并发测试 ①：双线程 {@link CyclicBarrier} 分别对同一执行下的同一待处理静态复合列表字段（{@code unit.list_field}，
 *       {@code enter_children: true}）与同一待处理单值引用字段（{@code unit.ref_field}）并发发起调用，验证在 {@code run_execution}
 *       主键 {@code FOR UPDATE} 排他行锁保护下恰好 1 线程成功落表、1 线程返回 {@code FIELD_NOT_PENDING}，零重复子实例、
 *       零重复 {@code LIST_ITEM_LEAF}、零多余 {@code run_ident} 消耗；</li>
 *   <li>并发测试 ②：8 线程同时对 8 个不同执行中具有相同去标识指纹的静态复合列表宿主并发执行 {@code unit.list_field}
 *       （串联触发父复合列表 {@code "列项"}、{@code "列全核验"}、子实例值列表 {@code "列项"}、{@code "列全核验"}、{@code "抽取"}
 *       与子实例单值引用 {@code "选择"} 共 6 个唯一去标识指纹），验证单连接事务下零 InnoDB 死锁、每个唯一指纹在 {@code ai_cache}
 *       经 {@code Savepoint} 唯一键回退精确只写 1 行、{@code ai_call_log} 在 8 个执行下完整记录 48 条 {@code SUCCESS} 日志，
 *       且随后的第 9 个执行调用 100% 命中 {@code cache_hit = true}、后端触发次数为 0。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitListAndRefFieldTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SUB_SQUAD_JSON = """
            {
              "identifier": "def/mysql_list/squad",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发小组",
              "description": "并发测试小组",
              "sentence": "小组代号：{tags}，主代号：{primary_tag}。",
              "fields": [
                {
                  "identifier": "tags",
                  "name": "代号列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "type": "def/core/text",
                  "description": "小组代号清单"
                },
                {
                  "identifier": "primary_tag",
                  "name": "主代号",
                  "quantity": "必填",
                  "ref_target": "tags",
                  "description": "从代号列表中选择主代号"
                }
              ]
            }
            """;

    private static final String ENTRY_DEPT_JSON = """
            {
              "identifier": "def/mysql_list/dept",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发部门",
              "sentence": "下辖小组：{squads}，标杆小组：{star_squad}。",
              "fields": [
                {
                  "identifier": "squads",
                  "name": "小组列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "type": "def/mysql_list/squad@1",
                  "description": "部门下辖小组清单"
                },
                {
                  "identifier": "star_squad",
                  "name": "标杆小组",
                  "quantity": "必填",
                  "ref_target": "squads",
                  "description": "从小组列表挑选标杆小组"
                }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitListAndRefFieldTest");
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
    void tcRunListAll93CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitListAndRefFieldTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitListAndRefFieldTest.class.getResourceAsStream("/lang/TC-RUN-LIST.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(93);

        CaseRunner runner = new CaseRunner(registry);
        int listOk = 0;
        int listErr = 0;
        int refOk = 0;
        int refErr = 0;
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            boolean isOk = item.expect().has("ok");
            if (UnitCapabilities.LIST_FIELD.equals(item.capability())) {
                if (isOk) {
                    listOk++;
                } else {
                    listErr++;
                }
            } else {
                if (isOk) {
                    refOk++;
                } else {
                    refErr++;
                }
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(listOk).isEqualTo(28);
        assertThat(listErr).isEqualTo(26);
        assertThat(refOk).isEqualTo(14);
        assertThat(refErr).isEqualTo(25);
        System.out.printf(
                "[MySqlUnitListAndRefFieldTest] TC-RUN-LIST 在 MySQL (%s) 上运行完成：93 个通过（list 28正/26反，ref 14正/25反），0 失败%n",
                targetDbName
        );
    }

    @Test
    void twoThreadsOnSameExecutionSerializeViaForUpdateForBothListFieldAndRefField() throws Exception {
        openCleanMySqlUnitSession(true);
        JsonNode seedState = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_list/dept@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "一分队：代号青龙，主代号青龙；标杆定为一分队。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_list/dept@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    }
                  ]
                }
                """.formatted(SUB_SQUAD_JSON, ENTRY_DEPT_JSON));
        ObjectNode beforeList = UnitStateSeeder.seed(
                mysqlDataSource,
                seedState,
                true,
                UnitCapabilities.LIST_FIELD
        );

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        AiInvocationBackend squadListBackend = buildDeterministicSquadBackend();

        // 阶段 A：双线程同时竞争 r01#squads (unit.list_field, enter_children: true)
        CyclicBarrier listBarrier = new CyclicBarrier(2);
        AtomicInteger listSuccessCount = new AtomicInteger();
        AtomicInteger listNotPendingCount = new AtomicInteger();
        AtomicReference<ListFieldResult> listWinnerRef = new AtomicReference<>();

        ExecutorService listPool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(listPool.submit(() -> {
                    listBarrier.await(10, TimeUnit.SECONDS);
                    try {
                        ListFieldResult res = service.listField(
                                "r01",
                                "squads",
                                Map.of(),
                                true,
                                "fake-default",
                                "v1",
                                squadListBackend
                        );
                        assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                        assertThat(res.childInstances()).hasSize(1);
                        InstanceSnapshot child = res.childInstances().get(0);
                        assertThat(child.instanceId()).isEqualTo("r02");
                        assertThat(child.status()).isEqualTo(InstanceStatus.PROCESSING);
                        FieldStateSnapshot childTags = UnitValueCodec.findFieldState(child, "tags");
                        assertThat(childTags.status()).isEqualTo(FieldStatus.CONFIRMED);
                        assertThat(childTags.items()).hasSize(1);
                        assertThat(childTags.items().get(0).itemId()).isEqualTo("r03");
                        FieldStateSnapshot childPrimary = UnitValueCodec.findFieldState(child, "primary_tag");
                        assertThat(childPrimary.status()).isEqualTo(FieldStatus.CONFIRMED);
                        assertThat(childPrimary.result().refTargetId()).isEqualTo("r03");
                        listWinnerRef.set(res);
                        listSuccessCount.incrementAndGet();
                    } catch (UnitException ex) {
                        assertThat(ex.errorCode()).isEqualTo(UnitErrorCode.FIELD_NOT_PENDING);
                        listNotPendingCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            listPool.shutdownNow();
        }

        assertThat(listSuccessCount.get()).isEqualTo(1);
        assertThat(listNotPendingCount.get()).isEqualTo(1);
        try (Connection conn = mysqlDataSource.getConnection()) {
            // r01 (根) + r02 (复合子实例) + r03 (子实例代号 LIST_ITEM_LEAF) = 精确 3 个标识与 3 行 run_instance
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident")).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance")).isEqualTo(3L);
        }

        ObjectNode afterList = UnitStateExporter.read(mysqlDataSource);
        ObjectNode listOkResp = NF.objectNode();
        listOkResp.set("ok", UnitStateExporter.toListFieldResultJson(listWinnerRef.get()));
        ObjectNode listReq = NF.objectNode();
        listReq.put("instance_id", "r01");
        listReq.put("field", "squads");
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.LIST_FIELD,
                listReq,
                listOkResp,
                beforeList,
                afterList
        )).isEmpty();

        // 阶段 B：在同一执行上，双线程同时竞争 r01#star_squad (unit.ref_field)
        ObjectNode beforeRef = afterList.deepCopy();
        CyclicBarrier refBarrier = new CyclicBarrier(2);
        AtomicInteger refSuccessCount = new AtomicInteger();
        AtomicInteger refNotPendingCount = new AtomicInteger();
        AtomicReference<RefFieldResult> refWinnerRef = new AtomicReference<>();

        ExecutorService refPool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(refPool.submit(() -> {
                    refBarrier.await(10, TimeUnit.SECONDS);
                    try {
                        RefFieldResult res = service.refField(
                                "r01",
                                "star_squad",
                                Map.of(),
                                "fake-default",
                                "v1",
                                ctx -> new BackendReply.ReplyText(
                                        "{\"found\":true,\"selected\":\"1\",\"quote\":\"标杆定为一分队\"}"
                                )
                        );
                        FieldStateSnapshot starSnap = UnitValueCodec.findFieldState(res.instance(), "star_squad");
                        assertThat(starSnap.status()).isEqualTo(FieldStatus.CONFIRMED);
                        assertThat(starSnap.result().valueKind()).isEqualTo(ValueKind.REF);
                        assertThat(starSnap.result().refTargetId()).isEqualTo("r02");
                        refWinnerRef.set(res);
                        refSuccessCount.incrementAndGet();
                    } catch (UnitException ex) {
                        assertThat(ex.errorCode()).isEqualTo(UnitErrorCode.FIELD_NOT_PENDING);
                        refNotPendingCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            refPool.shutdownNow();
        }

        assertThat(refSuccessCount.get()).isEqualTo(1);
        assertThat(refNotPendingCount.get()).isEqualTo(1);
        try (Connection conn = mysqlDataSource.getConnection()) {
            // 单值引用零新增 run_ident、零新增 run_instance
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident")).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance")).isEqualTo(3L);
        }

        ObjectNode afterRef = UnitStateExporter.read(mysqlDataSource);
        ObjectNode refOkResp = NF.objectNode();
        refOkResp.set("ok", UnitStateExporter.toRefFieldResultJson(refWinnerRef.get()));
        ObjectNode refReq = NF.objectNode();
        refReq.put("instance_id", "r01");
        refReq.put("field", "star_squad");
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.REF_FIELD,
                refReq,
                refOkResp,
                beforeRef,
                afterRef
        )).isEmpty();
    }

    @Test
    void eightThreadsAcrossEightExecutionsWithSameStrippedFingerprintsDeduplicateCacheViaSavepointAndHitOnFollowUp()
            throws Exception {
        openCleanMySqlUnitSession(true);
        int threadCount = 8;
        int totalExecutions = threadCount + 1;

        ObjectNode seedState = NF.objectNode();
        ArrayNode finalizedArr = seedState.putArray("finalized");
        finalizedArr.add(MAPPER.readTree(SUB_SQUAD_JSON));
        finalizedArr.add(MAPPER.readTree(ENTRY_DEPT_JSON));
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
                    .put("entry_type", "def/mysql_list/dept@1")
                    .put("status", "执行中");
            docs.addObject()
                    .put("execution_id", eid)
                    .put("doc", "src/d1")
                    .put("source", "原始数据")
                    .put("content", "一分队：代号青龙，主代号青龙；标杆定为一分队。");
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", eid);
            inst.put("execution_id", eid);
            inst.put("type", "def/mysql_list/dept@1");
            inst.put("status", "处理中");
            inst.put("voided", false);
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
        }
        UnitStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.LIST_FIELD);

        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);
        AiInvocationBackend squadListBackend = buildDeterministicSquadBackend();
        CyclicBarrier startBarrier = new CyclicBarrier(threadCount);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<ListFieldResult>> tasks = new ArrayList<>(threadCount);
            for (int i = 1; i <= threadCount; i++) {
                String eid = String.format("r%02d", i);
                tasks.add(() -> {
                    startBarrier.await(10, TimeUnit.SECONDS);
                    return service.listField(
                            eid,
                            "squads",
                            Map.of(),
                            true,
                            "fake-default",
                            "v1",
                            squadListBackend
                    );
                });
            }
            List<Future<ListFieldResult>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<ListFieldResult> future : futures) {
                ListFieldResult res = future.get(10, TimeUnit.SECONDS);
                assertThat(res.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
                assertThat(res.childInstances()).hasSize(1);
                InstanceSnapshot child = res.childInstances().get(0);
                assertThat(child.status()).isEqualTo(InstanceStatus.PROCESSING);
                FieldStateSnapshot childTags = UnitValueCodec.findFieldState(child, "tags");
                assertThat(childTags.status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(childTags.items()).hasSize(1);
                String leafId = childTags.items().get(0).itemId();
                FieldStateSnapshot childPrimary = UnitValueCodec.findFieldState(child, "primary_tag");
                assertThat(childPrimary.status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(childPrimary.result().refTargetId()).isEqualTo(leafId);
            }
        } finally {
            pool.shutdownNow();
        }

        // 每个执行串联 6 笔 AI 调用（父列项、父列全核验、子列项、子列全核验、子代号抽取、子主代号选择）：
        // ai_cache 精确只落 6 行，ai_call_log 精确 8 * 6 = 48 行 SUCCESS，0 行 FAILED
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(6L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '列项'")).isEqualTo(2L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '列全核验'")).isEqualTo(2L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '抽取'")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache WHERE call_kind = '选择'")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'"))
                    .isEqualTo(threadCount * 6L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'FAILED'")).isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(threadCount * 6L);
        }

        // 第 9 个执行 r09：6 笔 AI 调用必须 100% 命中已提交的去标识缓存（cache_hit = true），0 次后端触发
        String followUpEid = String.format("r%02d", totalExecutions);
        ListFieldResult followUpRes = service.listField(
                followUpEid,
                "squads",
                Map.of(),
                true,
                "fake-default",
                "v1",
                ctx -> {
                    throw new AssertionError("第 9 个执行跨实例同指纹调用必须 100% 命中缓存，不应触发后端: " + ctx);
                }
        );
        assertThat(followUpRes.childInstances()).hasSize(1);
        InstanceSnapshot followChild = followUpRes.childInstances().get(0);
        String followLeafId = UnitValueCodec.findFieldState(followChild, "tags").items().get(0).itemId();
        assertThat(UnitValueCodec.findFieldState(followChild, "primary_tag").result().refTargetId())
                .isEqualTo(followLeafId);

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(6L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(totalExecutions * 6L);
            assertThat(queryCount(
                    conn,
                    "SELECT COUNT(*) FROM ai_call_log WHERE cache_hit = 1 AND status = 'SUCCESS'"
            )).isGreaterThanOrEqualTo(6L);
        }
    }

    private static AiInvocationBackend buildDeterministicSquadBackend() {
        return ctx -> {
            String fieldName = ctx.canonicalInput().path("field").path("name").asText();
            if (ctx.callKind() == AiCallKind.LIST_ITEMS) {
                if ("小组列表".equals(fieldName)) {
                    return new BackendReply.ReplyText(
                            "{\"items\":[{\"quote\":\"一分队：代号青龙，主代号青龙\"}]}"
                    );
                }
                return new BackendReply.ReplyText(
                        "{\"items\":[{\"quote\":\"：代号青龙\"}]}"
                );
            }
            if (ctx.callKind() == AiCallKind.VERIFY_LIST_COMPLETENESS) {
                return new BackendReply.ReplyText(
                        "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"已列全且无重复\"}"
                );
            }
            if (ctx.callKind() == AiCallKind.EXTRACT) {
                return new BackendReply.ReplyText(
                        "{\"found\":true,\"value\":\"青龙\",\"quote\":\"青龙\"}"
                );
            }
            return new BackendReply.ReplyText(
                    "{\"found\":true,\"selected\":\"1\",\"quote\":\"主代号青龙\"}"
            );
        };
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
