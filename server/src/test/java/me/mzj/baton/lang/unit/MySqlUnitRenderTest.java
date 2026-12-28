package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExporter;
import me.mzj.baton.lang.run.state.RunStateSeeder;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.7 完整验证：
 * <ol>
 *   <li>核验会话 {@code @@sql_mode} 包含 {@code STRICT_TRANS_TABLES} 且 {@code @@transaction_isolation} 为
 *       {@code REPEATABLE-READ}，通过同源 {@link CaseRunner} 逐条执行 {@code TC-RENDER.json} 全量 37 条封板用例
 *       （29 正例 / 8 反例），断言 {@code passed()}、{@link UnitStateExpectation} 零差异与
 *       {@link CanonicalJsonPrinter} 逐字节键序一致；</li>
 *   <li>真实 MySQL InnoDB {@code REPEATABLE READ} 跨连接 MVCC 一致性只读快照隔离验证：连接 A 在
 *       {@link JdbcTransactions#readConsistentSnapshot} 内建立 {@code ReadView} 后，不受独立连接 B 已提交写事务
 *       （{@link InstRuntimeService#voidSubtree}、{@link InstRuntimeService#putField} 与
 *       {@link SrcRuntimeService#registerDoc}）干扰，且事务结束后无条件回滚并恢复连接原 {@code autoCommit} 与原隔离级别；</li>
 *   <li>12 线程 {@link CyclicBarrier} 高并发只读渲染测试：在涵盖静态复合嵌套、列表与二级链式引用、已作废历史快照及全部 7 种
 *       {@code R6} 定义/部件复合实例的种子库上，12 线程同时并发循环调用 {@link UnitRuntimeService#render}、
 *       {@link UnitRuntimeService#renderFromJson} 与 {@link UnitCapabilities#RENDER}，断言零锁冲突、零异常、
 *       输出与期望逐字相等且并发前后 {@link RunStateExporter#read} 6 键快照逐字节完全不变。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitRenderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitRenderTest");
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

    public static DbCapabilities.SandboxSession openCleanMySqlRenderSession(boolean seedBuiltins) throws SQLException {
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
                // 下一次 openCleanMySqlRenderSession 或 @AfterAll 统一清理
            }
        };
    }

    // =========================================================================
    // 1. 真实 MySQL TC-RENDER.json 全量 37 条同源回归
    // =========================================================================

    @Test
    void tcRenderAll37CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("SELECT @@sql_mode")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).contains("STRICT_TRANS_TABLES");
            }
            try (ResultSet rs = stmt.executeQuery("SELECT @@transaction_isolation")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("REPEATABLE-READ");
            }
        }

        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitRenderTest::openCleanMySqlRenderSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitRenderTest.class.getResourceAsStream("/lang/TC-RENDER.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(37);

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
                    .as("MySQL (" + targetDbName + ") 用例 " + item.id() + " 规范 JSON 须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            CallContext ctx = registry.newCallContext();
            JsonNode directResp = ctx.call(item.capability(), item.input());
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.RENDER)
                    .verify(item.input(), directResp, ctx.attachments())).isEmpty();
            JsonNode att = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(RunStateExpectation.actualFieldNames(att.get("before")))
                    .isEqualTo(UnitStateExpectation.LEVEL_A_TOP_STATE_KEYS);
            assertThat(CanonicalJsonPrinter.printJsonNode(att.get("after")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(att.get("before")));
        }

        assertThat(okCount).isEqualTo(29);
        assertThat(errCount).isEqualTo(8);
        System.out.printf(
                "[MySqlUnitRenderTest] TC-RENDER 在 MySQL (%s) 上运行完成：37 个通过（29 正 / 8 反），0 失败%n",
                targetDbName
        );
    }

    // =========================================================================
    // 2. 真实 MySQL InnoDB REPEATABLE READ 跨连接 MVCC 一致性只读快照与连接状态恢复测试
    // =========================================================================

    @Test
    void repeatableReadConsistentSnapshotIsolatesRenderFromConcurrentCommittedWritesAndRestoresConnectionState()
            throws Exception {
        openCleanMySqlRenderSession(true);
        JsonNode mvccSeedState = MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/mysql_mvcc/member",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "快照成员",
                      "sentence": "成员{mname}。",
                      "fields": [
                        { "identifier": "mname", "name": "姓名", "quantity": "必填", "type": "def/core/text", "description": "成员姓名" }
                      ]
                    },
                    {
                      "identifier": "def/mysql_mvcc/host",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "快照宿主",
                      "sentence": "成员{members}，组长{leader}，基础值域{base_vtd}，衍生值域{derived_vtd}，备注{remark}。",
                      "fields": [
                        {
                          "identifier": "members", "name": "成员列表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "type": "def/mysql_mvcc/member@1"
                        },
                        {
                          "identifier": "leader", "name": "组长", "quantity": "必填",
                          "ref_target": "members", "description": "指向成员列表"
                        },
                        { "identifier": "base_vtd", "name": "基础值域", "quantity": "必填", "type": "def/core/value_type_def", "description": "被派生的基础定义" },
                        { "identifier": "derived_vtd", "name": "衍生值域", "quantity": "必填", "type": "def/core/value_type_def", "description": "引用 dyn/s1[r01]/base_vtd" },
                        { "identifier": "remark", "name": "备注", "quantity": "必填", "type": "def/core/text", "description": "待填写备注" }
                      ]
                    }
                  ],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_mvcc/host@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "张三与李四，分值0至100，连接B新备注。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01", "execution_id": "r01", "type": "def/mysql_mvcc/host@1",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "members", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r02", "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" },
                            { "item_seq": 2, "item_id": "r03", "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/4~5"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "leader", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "引用", "ref_target_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        {
                          "field": "base_vtd", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "定义数据", "child_instance_id": "r04", "source": { "kind": "定义", "materials": ["src/d1/7~13"] }, "status": "已确认" }
                        },
                        {
                          "field": "derived_vtd", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "定义数据", "child_instance_id": "r05", "source": { "kind": "定义", "materials": ["src/d1/7~13"] }, "status": "已确认" }
                        },
                        { "field": "remark", "quantity": "必填", "status": "待处理" }
                      ]
                    },
                    {
                      "instance_id": "r02", "execution_id": "r01", "type": "def/mysql_mvcc/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "张三", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r03", "execution_id": "r01", "type": "def/mysql_mvcc/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 2,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "李四", "source": { "kind": "原文", "materials": ["src/d1/4~5"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r04", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "base_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/number", "source": { "kind": "定义", "materials": ["src/d1/7~13"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/7~13"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "0", "source": { "kind": "定义", "materials": ["src/d1/9~9"] }, "status": "已确认" } },
                        { "field": "max_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "100", "source": { "kind": "定义", "materials": ["src/d1/11~13"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r05", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "derived_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "dyn/s1[r01]/base_vtd", "source": { "kind": "定义", "materials": ["src/d1/7~13"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/7~13"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    }
                  ]
                }
                """);
        ObjectNode initialExported = RunStateSeeder.seed(mysqlDataSource, mvccSeedState, true, UnitCapabilities.RENDER);
        String initialCanonical = CanonicalJsonPrinter.printJsonNode(initialExported);
        String expectedPreWriteRoot = "成员成员张三、成员李四，组长成员张三，基础值域0 ~ 100，衍生值域0 ~ 100，备注（待补：备注）。";
        String expectedPostWriteRoot = "成员成员张三、成员李四，组长成员张三，基础值域0 ~ 100，衍生值域dyn/s1[r01]/base_vtd，备注连接B新备注。";

        UnitRuntimeService renderService = new UnitRuntimeService(mysqlDataSource);

        try (Connection connA = mysqlDataSource.getConnection()) {
            // 故意将连接 A 原隔离级别设为 READ_COMMITTED 且 autoCommit=true，同时检验提升为 REPEATABLE_READ 与回滚后的原样恢复
            connA.setAutoCommit(true);
            connA.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            DataSource singleConnDsA = new NonClosingSingleConnectionDataSource(connA);

            String snapshotResult = JdbcTransactions.readConsistentSnapshot(singleConnDsA, txConn -> {
                assertThat(txConn.getAutoCommit()).isFalse();
                assertThat(txConn.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                try (Statement st = txConn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT @@transaction_isolation")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("REPEATABLE-READ");
                }

                // 步骤 1：在连接 A 上执行首次只读渲染，建立 InnoDB REPEATABLE READ ReadView
                RenderResult firstRoot = renderService.renderOnConnection(txConn, "r01");
                RenderResult firstDerived = renderService.renderOnConnection(txConn, "r05");
                assertThat(firstRoot.rendered()).isEqualTo(expectedPreWriteRoot);
                assertThat(firstDerived.rendered()).isEqualTo("0 ~ 100");
                assertThat(CanonicalJsonPrinter.printJsonNode(RunStateExporter.export(txConn)))
                        .isEqualTo(initialCanonical);

                // 步骤 2：在连接 A 只读事务尚未结束期间，由独立连接 B 提交三项写事务：
                // ① InstRuntimeService.voidSubtree 作废 r04（使新事务中 r05 的 dyn/s1[r01]/base_vtd 失去活跃目标回退原串）
                // ② InstRuntimeService.putField 确认 r01#remark = "连接B新备注"
                // ③ SrcRuntimeService.registerDoc 登记新素材文档 src/d2
                InstRuntimeService writerInstService = new InstRuntimeService(mysqlDataSource);
                writerInstService.voidSubtree("r04", "连接B提交作废基础值域子实例", null);
                writerInstService.putField(new PutFieldInput(
                        "r01",
                        "remark",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        new ExtractionInput(
                                ValueKind.LITERAL,
                                "连接B新备注",
                                null,
                                null,
                                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of("src/d1/15~20")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ),
                        false,
                        null
                ));
                new SrcRuntimeService(mysqlDataSource).registerDoc(
                        "r01",
                        "用户补充",
                        "连接B登记的第二份补充素材文档。",
                        null
                );

                // 独立连接 C 立即读到连接 B 已提交的新状态
                assertThat(renderService.render("r05").rendered()).isEqualTo("dyn/s1[r01]/base_vtd");
                assertThat(renderService.render("r01").rendered()).isEqualTo(expectedPostWriteRoot);
                assertThat(RunStateExporter.read(mysqlDataSource).path("material_docs")).hasSize(2);

                // 步骤 3：连接 A 再次执行 renderOnConnection 与状态导出，仍稳定读到 ReadView 建立时刻的一致性快照
                RenderResult secondRootOnA = renderService.renderOnConnection(txConn, "r01");
                RenderResult secondDerivedOnA = renderService.renderOnConnection(txConn, "r05");
                assertThat(secondDerivedOnA.rendered()).isEqualTo("0 ~ 100");
                assertThat(secondRootOnA.rendered()).isEqualTo(expectedPreWriteRoot);
                assertThat(CanonicalJsonPrinter.printJsonNode(RunStateExporter.export(txConn)))
                        .isEqualTo(initialCanonical);
                return secondRootOnA.rendered();
            });

            assertThat(snapshotResult).isEqualTo(expectedPreWriteRoot);
            // 回滚后连接 A 的原 autoCommit 与原隔离级别均精确恢复
            assertThat(connA.getAutoCommit()).isTrue();
            assertThat(connA.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);

            // 异常退出分支（例如 INSTANCE_NOT_FOUND）同样无条件回滚并恢复连接原 autoCommit 与原隔离级别
            assertThatThrownBy(() -> JdbcTransactions.readConsistentSnapshot(
                    singleConnDsA,
                    txConn -> renderService.renderOnConnection(txConn, "r99")
            ))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.INSTANCE_NOT_FOUND));
            assertThat(connA.getAutoCommit()).isTrue();
            assertThat(connA.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);

            // 只读快照事务回滚结束后，在连接 A 上开启新快照即可读到连接 B 已提交的新状态
            String freshOnA = JdbcTransactions.readConsistentSnapshot(
                    singleConnDsA,
                    txConn -> renderService.renderOnConnection(txConn, "r01").rendered()
            );
            assertThat(freshOnA).isEqualTo(expectedPostWriteRoot);
        }
    }

    // =========================================================================
    // 3. 12 线程 CyclicBarrier 高并发只读渲染零锁冲突与零副作用测试
    // =========================================================================

    @Test
    void twelveThreadsConcurrentReadOnlyRenderCoversCompositesChainRefsVoidedAndAllSevenR6TypesWithZeroMutation()
            throws Exception {
        // 3.1 预置涵盖静态复合嵌套、列表与二级链式引用、已作废历史快照及全部 7 种 R6 定义/部件复合实例的干净 MySQL 种子库
        openCleanMySqlRenderSession(true);
        JsonNode seedState = buildConcurrencyRichSeedState();
        ObjectNode seededBefore = RunStateSeeder.seed(mysqlDataSource, seedState, true, UnitCapabilities.RENDER);
        String beforeCanonical = CanonicalJsonPrinter.printJsonNode(seededBefore);

        Map<String, RenderResult> expectedTargets = buildExpectedConcurrencyRenderResults();
        assertThat(expectedTargets).hasSize(12);

        UnitRuntimeService mysqlService = new UnitRuntimeService(mysqlDataSource);
        CapabilityRegistry defaultH2CapRegistry = DefaultCapabilities.registry();

        int threadCount = 12;
        int roundsPerThread = 4;
        CyclicBarrier barrier = new CyclicBarrier(threadCount);
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>(threadCount);
            List<Map.Entry<String, RenderResult>> targetEntries = new ArrayList<>(expectedTargets.entrySet());

            for (int t = 0; t < threadCount; t++) {
                int threadIdx = t;
                tasks.add(() -> {
                    barrier.await(15, TimeUnit.SECONDS);
                    int verifiedCalls = 0;
                    for (int round = 0; round < roundsPerThread; round++) {
                        for (int k = 0; k < targetEntries.size(); k++) {
                            Map.Entry<String, RenderResult> target =
                                    targetEntries.get((threadIdx + round + k) % targetEntries.size());
                            String targetId = target.getKey();
                            RenderResult expected = target.getValue();

                            // ① MySQL 编程式只读渲染入口 UnitRuntimeService.render
                            RenderResult actualDirect = mysqlService.render(targetId);
                            assertThat(actualDirect).isEqualTo(expected);
                            verifiedCalls++;

                            // ② MySQL JSON 只读渲染入口 UnitRuntimeService.renderFromJson
                            ObjectNode body = NF.objectNode().put("instance_id", targetId);
                            RenderResult actualJson = mysqlService.renderFromJson(body, false);
                            assertThat(actualJson).isEqualTo(expected);
                            verifiedCalls++;
                        }

                        // ③ 每线程每轮在列表叶子项 r04 与不存在项 r99 上并发验证只读报错分支
                        for (String notFoundId : List.of("r04", "r99")) {
                            assertThatThrownBy(() -> mysqlService.render(notFoundId))
                                    .isInstanceOf(UnitException.class)
                                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                            .isEqualTo(UnitErrorCode.INSTANCE_NOT_FOUND));
                            verifiedCalls++;
                        }

                        // ④ 并发通过 UnitCapabilities.RENDER 调用并对照 MySQL 渲染输出逐字节相等
                        Map.Entry<String, RenderResult> capTarget =
                                targetEntries.get((threadIdx + round) % targetEntries.size());
                        ObjectNode capReq = NF.objectNode();
                        capReq.set("state", seedState.deepCopy());
                        capReq.put("instance_id", capTarget.getKey());
                        CallContext capCtx = defaultH2CapRegistry.newCallContext();
                        JsonNode capResp = capCtx.call(UnitCapabilities.RENDER, capReq);
                        ObjectNode expectedCapResp = NF.objectNode();
                        expectedCapResp.set("ok", UnitStateExporter.toRenderResultJson(capTarget.getValue()));
                        assertThat(CanonicalJsonPrinter.printJsonNode(capResp))
                                .isEqualTo(CanonicalJsonPrinter.printJsonNode(expectedCapResp));
                        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.RENDER)
                                .verify(capReq, capResp, capCtx.attachments())).isEmpty();
                        verifiedCalls++;
                    }
                    return verifiedCalls;
                });
            }

            List<Future<Integer>> futures = pool.invokeAll(tasks, 60, TimeUnit.SECONDS);
            int totalCalls = 0;
            for (Future<Integer> f : futures) {
                assertThat(f.isCancelled()).isFalse();
                totalCalls += f.get(15, TimeUnit.SECONDS);
            }
            assertThat(totalCalls).isEqualTo(threadCount * roundsPerThread * (targetEntries.size() * 2 + 3));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }

        // 并发前后 MySQL RunStateExporter.read 6 键状态快照逐字节完全不变
        ObjectNode afterRichConcurrent = RunStateExporter.read(mysqlDataSource);
        assertThat(RunStateExpectation.actualFieldNames(afterRichConcurrent))
                .isEqualTo(UnitStateExpectation.LEVEL_A_TOP_STATE_KEYS);
        assertThat(CanonicalJsonPrinter.printJsonNode(afterRichConcurrent)).isEqualTo(beforeCanonical);

        // 3.2 在干净内置种子 MySQL 库上以无清空只读 SandboxDatabaseProvider 直接由 12 线程并发调用 UnitCapabilities.RENDER
        openCleanMySqlRenderSession(true);
        ObjectNode emptyBefore = RunStateExporter.read(mysqlDataSource);
        String emptyBeforeCanonical = CanonicalJsonPrinter.printJsonNode(emptyBefore);

        CapabilityRegistry.Builder roBuilder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(roBuilder, seedBuiltins -> new DbCapabilities.SandboxSession() {
            @Override
            public DataSource dataSource() {
                return mysqlDataSource;
            }

            @Override
            public void close() {
            }
        });
        CapabilityRegistry mysqlReadOnlyCapRegistry = roBuilder.build();

        CyclicBarrier capBarrier = new CyclicBarrier(threadCount);
        ExecutorService capPool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Callable<Void>> capTasks = new ArrayList<>(threadCount);
            List<JsonNode> roRequests = List.of(
                    NF.objectNode().put("instance_id", "r01"),
                    NF.objectNode().put("instance_id", "BAD!"),
                    NF.objectNode(),
                    NF.arrayNode()
            );
            List<String> expectedErrors = List.of(
                    "INSTANCE_NOT_FOUND",
                    "INSTANCE_ID_INVALID",
                    "FORMAT_STRUCTURE_INVALID",
                    "FORMAT_STRUCTURE_INVALID"
            );

            for (int t = 0; t < threadCount; t++) {
                int threadIdx = t;
                capTasks.add(() -> {
                    capBarrier.await(15, TimeUnit.SECONDS);
                    for (int round = 0; round < 3; round++) {
                        int idx = (threadIdx + round) % roRequests.size();
                        JsonNode req = roRequests.get(idx);
                        CallContext ctx = mysqlReadOnlyCapRegistry.newCallContext();
                        JsonNode resp = ctx.call(UnitCapabilities.RENDER, req);
                        assertThat(resp.path("error").asText()).isEqualTo(expectedErrors.get(idx));
                        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.RENDER)
                                .verify(req, resp, ctx.attachments())).isEmpty();
                    }
                    return null;
                });
            }
            List<Future<Void>> capFutures = capPool.invokeAll(capTasks, 60, TimeUnit.SECONDS);
            for (Future<Void> f : capFutures) {
                assertThat(f.isCancelled()).isFalse();
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            capPool.shutdownNow();
            capPool.awaitTermination(10, TimeUnit.SECONDS);
        }

        ObjectNode emptyAfter = RunStateExporter.read(mysqlDataSource);
        assertThat(CanonicalJsonPrinter.printJsonNode(emptyAfter)).isEqualTo(emptyBeforeCanonical);
    }

    // =========================================================================
    // 内部辅助方法与非关闭单连接代理 DataSource（类名不以 Test 结尾）
    // =========================================================================

    private static JsonNode buildConcurrencyRichSeedState() throws Exception {
        return MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/mysql_conc/member",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "并发成员",
                      "sentence": "成员{mname}（等级{grade}）。",
                      "fields": [
                        { "identifier": "mname", "name": "姓名", "quantity": "必填", "type": "def/core/text", "description": "成员姓名" },
                        { "identifier": "grade", "name": "等级", "quantity": "必填", "type": "def/core/text", "description": "成员等级" }
                      ]
                    },
                    {
                      "identifier": "def/mysql_conc/team",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "并发团队",
                      "sentence": "团队“{tname}”，成员：{members}，核心候选：{shortlist}，总牵头：{chief}[，副手：{deputies} | ，没有副手]，标签：{tags}，分值定义：{score_vtd}，衍生定义：{derived_vtd}，扩展结构：{ext_ctd}。",
                      "fields": [
                        { "identifier": "tname", "name": "队名", "quantity": "必填", "type": "def/core/text", "description": "团队名称" },
                        {
                          "identifier": "members", "name": "成员表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "type": "def/mysql_conc/member@1"
                        },
                        {
                          "identifier": "shortlist", "name": "候选表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "ref_target": "members", "description": "一级引用列表"
                        },
                        {
                          "identifier": "chief", "name": "总牵头", "quantity": "必填",
                          "ref_target": "shortlist", "description": "二级链式引用指向候选表"
                        },
                        {
                          "identifier": "deputies", "name": "副手表", "quantity": "列表",
                          "list_spec": { "min_items": 0 }, "ref_target": "members", "description": "可空副手列表"
                        },
                        {
                          "identifier": "tags", "name": "标签表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "type": "def/core/text", "description": "团队标签"
                        },
                        { "identifier": "score_vtd", "name": "分值定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "分值范围与选项" },
                        { "identifier": "derived_vtd", "name": "衍生定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "路径派生值定义" },
                        { "identifier": "ext_ctd", "name": "扩展结构", "quantity": "必填", "type": "def/core/composite_type_def", "description": "复合定义数据" }
                      ]
                    }
                  ],
                  "allocated_ids": [
                    "r01", "r02", "r03", "r04", "r05", "r06", "r07", "r08",
                    "r09", "r10", "r11", "r12", "r13", "r14", "r15", "r16", "r17"
                  ],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_conc/team@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "星火团队：陈工S级、周工待定，标签平台与核心，分值优与良0至100，动态巡检单。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01", "execution_id": "r01", "type": "def/mysql_conc/team@1",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "tname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "星火", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" } },
                        {
                          "field": "members", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r02", "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/6~9"] }, "status": "已确认" },
                            { "item_seq": 2, "item_id": "r03", "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/11~14"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "shortlist", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r04", "value_kind": "引用", "ref_target_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/6~9"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "chief", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "引用", "ref_target_id": "r04", "source": { "kind": "原文", "materials": ["src/d1/6~9"] }, "status": "已确认" }
                        },
                        { "field": "deputies", "quantity": "列表", "status": "已确认", "items": [] },
                        {
                          "field": "tags", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r05", "value_kind": "字面量", "value": "平台", "source": { "kind": "原文", "materials": ["src/d1/18~19"] }, "status": "已确认" },
                            { "item_seq": 2, "item_id": "r06", "value_kind": "字面量", "value": "核心", "source": { "kind": "原文", "materials": ["src/d1/21~22"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "score_vtd", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r07", "source": { "kind": "定义", "materials": ["src/d1/24~33"] }, "status": "已确认" } },
                        { "field": "derived_vtd", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r10", "source": { "kind": "定义", "materials": ["src/d1/24~33"] }, "status": "已确认" } },
                        { "field": "ext_ctd", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r11", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r02", "execution_id": "r01", "type": "def/mysql_conc/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 1,
                      "status": "已完成", "voided": false,
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "陈工", "source": { "kind": "原文", "materials": ["src/d1/6~7"] }, "status": "已确认" } },
                        { "field": "grade", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "S级", "source": { "kind": "原文", "materials": ["src/d1/8~9"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r03", "execution_id": "r01", "type": "def/mysql_conc/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 2,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "周工", "source": { "kind": "原文", "materials": ["src/d1/11~12"] }, "status": "已确认" } },
                        { "field": "grade", "quantity": "必填", "status": "待引导" }
                      ]
                    },
                    {
                      "instance_id": "r07", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "score_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/number", "source": { "kind": "定义", "materials": ["src/d1/24~33"] }, "status": "已确认" } },
                        {
                          "field": "options", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r08", "value_kind": "字面量", "value": "90", "source": { "kind": "定义", "materials": ["src/d1/26~26"] }, "status": "已确认" },
                            { "item_seq": 2, "item_id": "r09", "value_kind": "字面量", "value": "80", "source": { "kind": "定义", "materials": ["src/d1/28~28"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/24~33"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "0", "source": { "kind": "定义", "materials": ["src/d1/29~29"] }, "status": "已确认" } },
                        { "field": "max_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "100", "source": { "kind": "定义", "materials": ["src/d1/31~33"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r10", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "derived_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{score_vtd}", "source": { "kind": "定义", "materials": ["src/d1/24~33"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/24~33"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r11", "execution_id": "r01", "type": "def/core/composite_type_def",
                      "parent_instance_id": "r01", "parent_field": "ext_ctd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "巡检单", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "动态巡检单", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "params", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r12", "value_kind": "下层实例", "child_instance_id": "r12", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "sentence", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "巡检项{check_items}。", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        {
                          "field": "fields", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r13", "value_kind": "下层实例", "child_instance_id": "r13", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "type_checks", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r16", "value_kind": "下层实例", "child_instance_id": "r16", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r12", "execution_id": "r01", "type": "def/core/param",
                      "parent_instance_id": "r11", "parent_field": "params", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_owner", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "责任人", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "必填", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r13", "execution_id": "r01", "type": "def/core/field",
                      "parent_instance_id": "r11", "parent_field": "fields", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "check_items", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "巡检清单", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "列表", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "list_spec", "quantity": "可选", "status": "已确认", "result": { "value_kind": "下层实例", "child_instance_id": "r14", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "ref_target", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "arguments", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r15", "value_kind": "下层实例", "child_instance_id": "r15", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "description", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "逐项巡检结果", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "field_checks", "quantity": "列表", "status": "已确认", "items": [] }
                      ]
                    },
                    {
                      "instance_id": "r14", "execution_id": "r01", "type": "def/core/list_spec",
                      "parent_instance_id": "r13", "parent_field": "list_spec",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "min_items", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "1", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "max_items", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r15", "execution_id": "r01", "type": "def/core/argument",
                      "parent_instance_id": "r13", "parent_field": "arguments", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "param", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_owner", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "value", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{$p_owner}", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r16", "execution_id": "r01", "type": "def/core/check",
                      "parent_instance_id": "r11", "parent_field": "type_checks", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "scope", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "本身", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "form", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "自然语言", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } },
                        { "field": "content", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "巡检清单完整无缺漏", "source": { "kind": "定义", "materials": ["src/d1/35~39"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r17", "execution_id": "r01", "type": "def/mysql_conc/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 1,
                      "status": "已完成", "voided": true, "void_reason": "重新生成前的历史已作废成员快照", "voided_by": "r02",
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "历史孙工", "source": { "kind": "原文", "materials": ["src/d1/6~9"] }, "status": "已确认" } },
                        { "field": "grade", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "A级", "source": { "kind": "原文", "materials": ["src/d1/6~9"] }, "status": "已确认" } }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "不清楚",
                      "position": "inst/s1[r01]/members[r03]/grade",
                      "found_at": { "kind": "核验", "name": "抽取查找" },
                      "judgment": { "kind": "判断", "conclusion": "不清楚", "reason": "周工等级在原文写待定" },
                      "steps": [
                        { "step_no": 1, "action": "交给用户", "result": "转交用户引导确认等级" }
                      ],
                      "hand_to": "用户"
                    }
                  ]
                }
                """);
    }

    private static Map<String, RenderResult> buildExpectedConcurrencyRenderResults() {
        Map<String, RenderResult> map = new LinkedHashMap<>();
        map.put("r01", new RenderResult(
                "r01",
                "inst/s1[r01]",
                "def/mysql_conc/team@1",
                "团队“星火”，成员：成员陈工（等级S级）、成员周工（等级（待补：等级）），核心候选：成员陈工（等级S级），"
                        + "总牵头：成员陈工（等级S级），没有副手，标签：平台、核心，分值定义：90、80，0 ~ 100，"
                        + "衍生定义：90、80，0 ~ 100，扩展结构：动态巡检单。"
        ));
        map.put("r02", new RenderResult(
                "r02",
                "inst/s1[r01]/members[r02]",
                "def/mysql_conc/member@1",
                "成员陈工（等级S级）。"
        ));
        map.put("r03", new RenderResult(
                "r03",
                "inst/s1[r01]/members[r03]",
                "def/mysql_conc/member@1",
                "成员周工（等级（待补：等级））。"
        ));
        map.put("r07", new RenderResult(
                "r07",
                "inst/s1[r01]/score_vtd[r07]",
                "def/core/value_type_def",
                "90、80，0 ~ 100"
        ));
        map.put("r10", new RenderResult(
                "r10",
                "inst/s1[r01]/derived_vtd[r10]",
                "def/core/value_type_def",
                "90、80，0 ~ 100"
        ));
        map.put("r11", new RenderResult(
                "r11",
                "inst/s1[r01]/ext_ctd[r11]",
                "def/core/composite_type_def",
                "动态巡检单"
        ));
        map.put("r12", new RenderResult(
                "r12",
                "inst/s1[r01]/ext_ctd[r11]/params[r12]",
                "def/core/param",
                "参数责任人（p_owner）：必填，类型为def/core/text。"
        ));
        map.put("r13", new RenderResult(
                "r13",
                "inst/s1[r01]/ext_ctd[r11]/fields[r13]",
                "def/core/field",
                "巡检清单（check_items）：列表，至少1项，不限最多项数，类型为def/core/text，不是引用，传参p_owner = {$p_owner}，逐项巡检结果，无字段校验。"
        ));
        map.put("r14", new RenderResult(
                "r14",
                "inst/s1[r01]/ext_ctd[r11]/fields[r13]/list_spec[r14]",
                "def/core/list_spec",
                "至少1项，不限最多项数。"
        ));
        map.put("r15", new RenderResult(
                "r15",
                "inst/s1[r01]/ext_ctd[r11]/fields[r13]/arguments[r15]",
                "def/core/argument",
                "p_owner = {$p_owner}"
        ));
        map.put("r16", new RenderResult(
                "r16",
                "inst/s1[r01]/ext_ctd[r11]/type_checks[r16]",
                "def/core/check",
                "（本身，自然语言）巡检清单完整无缺漏"
        ));
        map.put("r17", new RenderResult(
                "r17",
                "inst/s1[r01]/members[r17]",
                "def/mysql_conc/member@1",
                "成员历史孙工（等级A级）。"
        ));
        return map;
    }

    /**
     * 复用同一底层物理 {@link Connection} 且屏蔽 {@code close()} 的只读测试辅助 {@link DataSource}
     *（用于实测 {@link JdbcTransactions#readConsistentSnapshot} 在同一会话内建立 MVCC {@code ReadView} 及回滚恢复原隔离级别与 {@code autoCommit}）。
     */
    private static final class NonClosingSingleConnectionDataSource implements DataSource {

        private final Connection underlying;

        private NonClosingSingleConnectionDataSource(Connection underlying) {
            this.underlying = underlying;
        }

        @Override
        public Connection getConnection() {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("close".equals(method.getName())) {
                            return null;
                        }
                        if ("isClosed".equals(method.getName())) {
                            return underlying.isClosed();
                        }
                        return method.invoke(underlying, args);
                    }
            );
        }

        @Override
        public Connection getConnection(String username, String password) {
            return getConnection();
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            return underlying.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return iface.isInstance(this) || underlying.isWrapperFor(iface);
        }
    }
}
