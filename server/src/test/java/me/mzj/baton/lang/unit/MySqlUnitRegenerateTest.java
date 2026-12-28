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
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单）上的步骤 5.6 完整验证：
 * <ol>
 *   <li>在 MySQL {@code STRICT_TRANS_TABLES} + InnoDB {@code REPEATABLE READ} 下逐条跑通 {@code TC-RUN-REGEN.json}
 *       全量 49 条封板用例（23 正例 / 26 反例），同时核对 {@link UnitStateExpectation} 后状态不变量与
 *       {@link CanonicalJsonPrinter} 逐字节键序一致；</li>
 *   <li>真实 MySQL 唯一槽位、状态检查约束与列宽回滚实测：
 *       ① 同一复合列表槽位 {@code (parent_instance_id, parent_field_ident, item_seq)} 连续 3 次 {@code unit.regenerate}
 *         作废重建不触发 {@code uk_run_instance_active_list_item} 唯一冲突且满足 {@code chk_run_instance_voided}；
 *       ② 严格区分两条路径核验 {@code chk_run_instance_status}（回退 {@code PROCESSING} 时 {@code completed_at = NULL}）：
 *         路径一经带 {@link UnitStateExpectation} 的 {@link UnitCapabilities} 验证 {@code regenerated: true} 时旧
 *         {@code COMPLETED} 目标实例作废、未重建 {@code COMPLETED} 祖先链回退 {@code PROCESSING} 且 {@code completed_at = NULL}
 *         （不在祖先链上的已完成兄弟实例保持 {@code COMPLETED}）；路径二直接调用编程式
 *         {@link UnitRuntimeService#regenerate} 在合成 {@code COMPLETED} 根实例上验证 {@code regenerated: false}
 *         各回退分支落库 {@code status = 'PROCESSING'} 与 {@code completed_at IS NULL}；
 *       ③ 核验 {@code reason} 255/256、{@code literal_value} 4000/4001、{@code ai_call_log.instance_position} 512/513
 *         在真实 MySQL 下的成功落库与 {@code STORAGE_CONFLICT} 整单原子回滚（{@code after == before}）；</li>
 *   <li>真实 MySQL 并发互斥与跨执行缓存去重实测：
 *       ① 同 {@code execution_id} 多线程经 {@link CyclicBarrier} 并发对同一活动列表子实例发起 {@code unit.regenerate}，
 *         由 {@code run_execution} {@code FOR UPDATE} 串行化，仅 1 线程胜出完成重建，其余线程确定性返回
 *         {@code INSTANCE_ALREADY_VOIDED}，无双生活动实例或孤儿实例；
 *       ② 不同 {@code execution_id} 多线程并发发起 {@code unit.regenerate} 且重建字段具相同去标识指纹，零死锁全部成功，
 *         {@code ai_cache} 唯一指纹仅落 1 条记录且 {@code ai_call_log} 完整追加。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlUnitRegenerateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String MEMBER_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/member",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "成员项",
              "sentence": "成员{mname}。",
              "fields": [
                {
                  "identifier": "mname",
                  "name": "成员姓名",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "团队成员姓名"
                }
              ]
            }
            """;

    private static final String TEAM_LIST_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/team",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "团队",
              "sentence": "成员{members}，组长{leader}。",
              "fields": [
                {
                  "identifier": "members",
                  "name": "成员列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "type": "def/mysql_regen/member@1",
                  "description": "成员清单"
                },
                {
                  "identifier": "leader",
                  "name": "组长",
                  "quantity": "必填",
                  "ref_target": "members",
                  "description": "指定组长引用"
                }
              ]
            }
            """;

    private static final String BRANCH_BOX_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/box",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "单元块",
              "sentence": "数值{num}。",
              "fields": [
                {
                  "identifier": "num",
                  "name": "块数值",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "单元块数值"
                }
              ]
            }
            """;

    private static final String BRANCH_PROJ_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/proj",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "子项目",
              "sentence": "内含{box}。",
              "fields": [
                {
                  "identifier": "box",
                  "name": "核心块",
                  "quantity": "必填",
                  "type": "def/mysql_regen/box@1",
                  "description": "项目核心块"
                }
              ]
            }
            """;

    private static final String DUAL_ROOT_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/dual_root",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "双分支根",
              "sentence": "左{left_proj}右{right_proj}。",
              "fields": [
                {
                  "identifier": "left_proj",
                  "name": "左项目",
                  "quantity": "必填",
                  "type": "def/mysql_regen/proj@1",
                  "description": "左侧子项目"
                },
                {
                  "identifier": "right_proj",
                  "name": "右项目",
                  "quantity": "必填",
                  "type": "def/mysql_regen/proj@1",
                  "description": "右侧兄弟子项目"
                }
              ]
            }
            """;

    private static final String SYNTH_ROOT_LOCAL_REEXTRACT_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/synth_pair",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "合成根数值对",
              "params": [
                {
                  "identifier": "cap",
                  "name": "上限参数",
                  "quantity": "必填",
                  "type": "def/core/number"
                }
              ],
              "sentence": "低{low}高{high}。",
              "fields": [
                {
                  "identifier": "low",
                  "name": "低值",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "下界数值"
                },
                {
                  "identifier": "high",
                  "name": "高值",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "上界数值"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{$cap} 不低于 1"
                },
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{low} 不高于 {high}"
                }
              ]
            }
            """;

    private static final String SYNTH_ROOT_RELTIME_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/synth_rel",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "合成根相对时序",
              "sentence": "起{t1}止{t2}。",
              "fields": [
                {
                  "identifier": "t1",
                  "name": "起点相对时间",
                  "quantity": "必填",
                  "type": "def/core/relative_time",
                  "description": "起点事件时间"
                },
                {
                  "identifier": "t2",
                  "name": "终点相对时间",
                  "quantity": "必填",
                  "type": "def/core/relative_time",
                  "description": "终点事件时间"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{t1} 不高于 {t2}"
                }
              ]
            }
            """;

    private static final String CROSS_EXEC_SINGLE_FIELD_TYPE_JSON = """
            {
              "identifier": "def/mysql_regen/single_doc",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "单字段摘要",
              "sentence": "摘要{summary}。",
              "fields": [
                {
                  "identifier": "summary",
                  "name": "摘要文本",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "单字段跨执行同指纹抽取"
                }
              ]
            }
            """;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlUnitRegenerateTest");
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

    // =========================================================================
    // 1. 真实 MySQL 全量 49 条封板用例（STRICT_TRANS_TABLES + REPEATABLE READ）
    // =========================================================================

    @Test
    void tcRunRegenAll49CasesPassAndMatchCanonicalKeyOrderOnRealMySqlInnoDb() throws Exception {
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(queryText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
        }

        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitRegenerateTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        CaseGroupFile group;
        try (InputStream in = MySqlUnitRegenerateTest.class.getResourceAsStream("/lang/TC-RUN-REGEN.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.cases()).hasSize(49);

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

        assertThat(okCount).isEqualTo(23);
        assertThat(errCount).isEqualTo(26);
        System.out.printf(
                "[MySqlUnitRegenerateTest] TC-RUN-REGEN 在 MySQL (%s) 上运行完成：49 个通过（23 正 / 26 反），0 失败%n",
                targetDbName
        );
    }

    // =========================================================================
    // 2. 真实 MySQL 唯一槽位、chk_run_instance_status 双路径回退与列宽整单回滚实测
    // =========================================================================

    @Test
    void mysqlActiveListItemSlotConstraintCompletedStatusReopenDualPathsAndColumnWidthAtomicRollbacks()
            throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitRegenerateTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();

        // 2.1 同 (parent_instance_id, parent_field_ident, item_seq=1) 复合列表项连续 3 次作废重建：
        //     验证不触发 uk_run_instance_active_list_item 冲突，且全程满足 chk_run_instance_voided 与 R2 链式留痕
        openCleanMySqlUnitSession(true);
        JsonNode listSlotState = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01", "r02", "r03"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_regen/team@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "成员一：张伟（修订1张甲，修订2张乙，修订3张丙）；成员二：李娜；组长候选：首轮张甲、次轮张乙、三轮张丙。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/team@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "members",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r02",
                              "value_kind": "下层实例",
                              "child_instance_id": "r02",
                              "source": { "kind": "原文", "materials": ["src/d1/1~24"] },
                              "status": "已确认"
                            },
                            {
                              "item_seq": 2,
                              "item_id": "r03",
                              "value_kind": "下层实例",
                              "child_instance_id": "r03",
                              "source": { "kind": "原文", "materials": ["src/d1/26~31"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "leader",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "引用",
                            "ref_target_id": "r02",
                            "source": { "kind": "原文", "materials": ["src/d1/36~37"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/member@1",
                      "parent_instance_id": "r01",
                      "parent_field": "members",
                      "item_seq": 1,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~24", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "mname",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "张伟",
                            "source": { "kind": "原文", "materials": ["src/d1/5~6"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/member@1",
                      "parent_instance_id": "r01",
                      "parent_field": "members",
                      "item_seq": 2,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/26~31", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "mname",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "李娜",
                            "source": { "kind": "原文", "materials": ["src/d1/30~31"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(MEMBER_TYPE_JSON, TEAM_LIST_TYPE_JSON));
        UnitStateSeeder.seed(mysqlDataSource, listSlotState, true, UnitCapabilities.REGENERATE);
        UnitRuntimeService directService = new UnitRuntimeService(mysqlDataSource);

        String currentSlot1Id = "r02";
        List<String> newNames = List.of("张甲", "张乙", "张丙");
        List<String> allocatedChain = new ArrayList<>();
        allocatedChain.add(currentSlot1Id);

        for (int round = 0; round < 3; round++) {
            String nextName = newNames.get(round);
            ObjectNode beforeRound = UnitStateExporter.read(mysqlDataSource);
            RegenerateResult roundRes = directService.regenerate(
                    currentSlot1Id,
                    "显式重建",
                    "第" + (round + 1) + "轮列表槽位重建",
                    null,
                    Map.of(),
                    "fake-default",
                    "v1",
                    aiCtx -> {
                        if (aiCtx.callKind() == AiCallKind.EXTRACT) {
                            return new BackendReply.ReplyText(
                                    "{\"found\":true,\"value\":\"" + nextName + "\",\"quote\":\"" + nextName + "\"}"
                            );
                        }
                        if (aiCtx.callKind() == AiCallKind.SELECT) {
                            String uniqueLeaderQuote = switch (nextName) {
                                case "张甲" -> "首轮张甲";
                                case "张乙" -> "次轮张乙";
                                default -> "三轮张丙";
                            };
                            return new BackendReply.ReplyText(
                                    "{\"found\":true,\"selected\":\"1\",\"quote\":\"" + uniqueLeaderQuote + "\"}"
                            );
                        }
                        throw new AssertionError("未预期调用: " + aiCtx.callKind());
                    }
            );
            assertThat(roundRes.regenerated()).isTrue();
            ObjectNode afterRound = UnitStateExporter.read(mysqlDataSource);
            ObjectNode syntheticReq = NF.objectNode()
                    .put("target_instance_id", currentSlot1Id)
                    .put("trigger", "显式重建");
            ObjectNode okWrapper = NF.objectNode();
            okWrapper.set("ok", UnitStateExporter.toRegenerateResultJson(roundRes));
            assertThat(UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    syntheticReq,
                    okWrapper,
                    beforeRound,
                    afterRound
            )).isEmpty();

            currentSlot1Id = roundRes.newTargetInstanceId();
            allocatedChain.add(currentSlot1Id);
        }

        // allocatedChain = [r02, r04, r05, r06]
        assertThat(allocatedChain).containsExactly("r02", "r04", "r05", "r06");
        try (Connection conn = mysqlDataSource.getConnection()) {
            long r01Id = queryLong(conn, "SELECT id FROM run_instance WHERE ident = 'r01'");
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE parent_instance_id = " + r01Id
                            + " AND parent_field_ident = 'members' AND item_seq = 1"
            )).isEqualTo(4L);
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE parent_instance_id = " + r01Id
                            + " AND parent_field_ident = 'members' AND item_seq = 1 AND voided = 0 AND active_marker = 1"
            )).isEqualTo(1L);
            assertThat(queryText(
                    conn,
                    "SELECT ident FROM run_instance WHERE parent_instance_id = " + r01Id
                            + " AND parent_field_ident = 'members' AND item_seq = 1 AND voided = 0"
            )).isEqualTo("r06");

            // 验证 R2 链式 voided_by 未被后轮覆写：r02->r04, r04->r05, r05->r06
            for (int i = 0; i < 3; i++) {
                String oldIdent = allocatedChain.get(i);
                String expectedByIdent = allocatedChain.get(i + 1);
                assertThat(queryText(
                        conn,
                        "SELECT b.ident FROM run_instance a JOIN run_instance b ON b.id = a.voided_by_instance_id "
                                + "WHERE a.ident = '" + oldIdent + "' AND a.voided = 1 AND a.active_marker IS NULL "
                                + "AND a.voided_at IS NOT NULL"
                )).isEqualTo(expectedByIdent);
            }
            // 兄弟列表项 r03 (item_seq=2) 仍保持 COMPLETED 且 completed_at 非空
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE ident = 'r03' AND status = 'COMPLETED' "
                            + "AND completed_at IS NOT NULL AND voided = 0 AND active_marker = 1"
            )).isEqualTo(1L);
        }

        // 2.2 严格区分两条测试路径核验 MySQL chk_run_instance_status（回退 PROCESSING 时 completed_at = NULL）：
        // 路径 ①：经带 UnitStateExpectation 全不变量核验的 UnitCapabilities 验证 regenerated: true
        JsonNode path1Req = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s, %s, %s],
                    "allocated_ids": ["r01", "r02", "r03", "r04", "r05"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_regen/dual_root@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "左块初10新99，右块20。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/mysql_regen/dual_root@1",
                        "status": "已完成",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "left_proj", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~8"] }, "status": "已确认" }
                          },
                          {
                            "field": "right_proj", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "下层实例", "child_instance_id": "r04", "source": { "kind": "原文", "materials": ["src/d1/10~13"] }, "status": "已确认" }
                          }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/mysql_regen/proj@1",
                        "parent_instance_id": "r01",
                        "parent_field": "left_proj",
                        "status": "已完成",
                        "materials": [{ "position": "src/d1/1~8", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "box", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/1~8"] }, "status": "已确认" }
                          }
                        ]
                      },
                      {
                        "instance_id": "r03",
                        "execution_id": "r01",
                        "type": "def/mysql_regen/box@1",
                        "parent_instance_id": "r02",
                        "parent_field": "box",
                        "status": "已完成",
                        "materials": [{ "position": "src/d1/1~8", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "num", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "10", "source": { "kind": "原文", "materials": ["src/d1/4~5"] }, "status": "已确认" }
                          }
                        ]
                      },
                      {
                        "instance_id": "r04",
                        "execution_id": "r01",
                        "type": "def/mysql_regen/proj@1",
                        "parent_instance_id": "r01",
                        "parent_field": "right_proj",
                        "status": "已完成",
                        "materials": [{ "position": "src/d1/10~13", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "box", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "下层实例", "child_instance_id": "r05", "source": { "kind": "原文", "materials": ["src/d1/10~13"] }, "status": "已确认" }
                          }
                        ]
                      },
                      {
                        "instance_id": "r05",
                        "execution_id": "r01",
                        "type": "def/mysql_regen/box@1",
                        "parent_instance_id": "r04",
                        "parent_field": "box",
                        "status": "已完成",
                        "materials": [{ "position": "src/d1/10~13", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "num", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "20", "source": { "kind": "原文", "materials": ["src/d1/12~13"] }, "status": "已确认" }
                          }
                        ]
                      }
                    ]
                  },
                  "target_instance_id": "r03",
                  "trigger": "显式重建",
                  "reason": "更新左分支底层块",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "块数值" },
                        "reply_json": { "found": true, "value": "99", "quote": "99" }
                      }
                    ]
                  }
                }
                """.formatted(BRANCH_BOX_TYPE_JSON, BRANCH_PROJ_TYPE_JSON, DUAL_ROOT_TYPE_JSON));

        CallContext path1Ctx = registry.newCallContext();
        JsonNode path1Resp = path1Ctx.call(UnitCapabilities.REGENERATE, path1Req);
        assertThat(path1Resp.path("ok").path("regenerated").asBoolean()).isTrue();
        assertThat(path1Resp.path("ok").path("new_target_instance_id").asText()).isEqualTo("r06");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(path1Req, path1Resp, path1Ctx.attachments())).isEmpty();

        try (Connection conn = mysqlDataSource.getConnection()) {
            // 重建祖先链 r01、r02 与新建起点 r06 均为 PROCESSING 且 completed_at IS NULL
            for (String procId : List.of("r01", "r02", "r06")) {
                assertThat(queryLong(
                        conn,
                        "SELECT COUNT(*) FROM run_instance WHERE ident = '" + procId
                                + "' AND voided = 0 AND status = 'PROCESSING' AND completed_at IS NULL"
                )).isEqualTo(1L);
            }
            // 旧 COMPLETED 起点 r03 已作废，保留原 COMPLETED 状态与非空 completed_at
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE ident = 'r03' AND voided = 1 "
                            + "AND status = 'COMPLETED' AND completed_at IS NOT NULL"
            )).isEqualTo(1L);
            // 不在重建祖先链上的兄弟子树 r04、r05 保持 COMPLETED 且 completed_at IS NOT NULL（G4）
            for (String sibId : List.of("r04", "r05")) {
                assertThat(queryLong(
                        conn,
                        "SELECT COUNT(*) FROM run_instance WHERE ident = '" + sibId
                                + "' AND voided = 0 AND status = 'COMPLETED' AND completed_at IS NOT NULL"
                )).isEqualTo(1L);
            }
        }

        // 路径 ②：针对 regenerated: false 分支对合成 COMPLETED 根目标实例的防御性回退，
        //         直调编程式 UnitRuntimeService.regenerate(...) 在根实例上通过 JDBC 核对 status='PROCESSING' 且 completed_at IS NULL
        //         （不经 UnitStateExpectation 校验该合成违反 G4 前提的场景，且无父实例失衡问题）
        // (2a) regenerated: false 分支 ④（无消费者单值字段局部重抽）
        openCleanMySqlUnitSession(true);
        JsonNode synthPairCompletedRootState = MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_regen/synth_pair@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "低值初填300更正80，高值200。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/synth_pair@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "low", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "300", "source": { "kind": "原文", "materials": ["src/d1/5~7"] }, "status": "已确认" }
                        },
                        {
                          "field": "high", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "200", "source": { "kind": "原文", "materials": ["src/d1/15~17"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(SYNTH_ROOT_LOCAL_REEXTRACT_TYPE_JSON));
        UnitStateSeeder.seed(mysqlDataSource, synthPairCompletedRootState, true, UnitCapabilities.REGENERATE);
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE ident = 'r01' AND status = 'COMPLETED' AND completed_at IS NOT NULL"
            )).isEqualTo(1L);
        }
        RegenerateResult localReextractOnCompletedRoot = directService.regenerate(
                "r01",
                "类型校验矛盾",
                null,
                null,
                Map.of("cap", MAPPER.readTree("{\"kind\":\"value\",\"value\":\"10\"}")),
                "fake-default",
                "v1",
                aiCtx -> {
                    String fname = aiCtx.canonicalInput().path("field").path("name").asText();
                    if ("低值".equals(fname)) {
                        return new BackendReply.ReplyText("{\"found\":true,\"value\":\"80\",\"quote\":\"80\"}");
                    }
                    return new BackendReply.ReplyText("{\"found\":true,\"value\":\"200\",\"quote\":\"200\"}");
                }
        );
        assertThat(localReextractOnCompletedRoot.regenerated()).isFalse();
        assertThat(localReextractOnCompletedRoot.instances()).hasSize(1);
        assertThat(localReextractOnCompletedRoot.instances().get(0).status()).isEqualTo(InstanceStatus.PROCESSING);
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE ident = 'r01' AND voided = 0 "
                            + "AND status = 'PROCESSING' AND completed_at IS NULL"
            )).isEqualTo(1L);
        }

        // (2b) regenerated: false 分支 ③（纯参数矛盾直交用户）
        openCleanMySqlUnitSession(true);
        UnitStateSeeder.seed(mysqlDataSource, synthPairCompletedRootState, true, UnitCapabilities.REGENERATE);
        RegenerateResult pureParamOnCompletedRoot = directService.regenerate(
                "r01",
                "类型校验矛盾",
                null,
                null,
                Map.of("cap", MAPPER.readTree("{\"kind\":\"value\",\"value\":\"-5\"}")),
                "fake-default",
                "v1",
                aiCtx -> {
                    throw new AssertionError("纯参数矛盾分支不应调用 AI 后端");
                }
        );
        assertThat(pureParamOnCompletedRoot.regenerated()).isFalse();
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE ident = 'r01' AND voided = 0 "
                            + "AND status = 'PROCESSING' AND completed_at IS NULL"
            )).isEqualTo(1L);
        }

        // (2c) regenerated: false 分支 ②（不同事件相对时间无法比较得 UNCLEAR 直交用户）
        openCleanMySqlUnitSession(true);
        JsonNode synthRelCompletedRootState = MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_regen/synth_rel@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "立项后1天启动，验收前2天截止。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/synth_rel@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "t1", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "\\"立项\\" 后 1 天", "source": { "kind": "原文", "materials": ["src/d1/1~5"] }, "status": "已确认" }
                        },
                        {
                          "field": "t2", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "\\"验收\\" 前 2 天", "source": { "kind": "原文", "materials": ["src/d1/9~13"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(SYNTH_ROOT_RELTIME_TYPE_JSON));
        UnitStateSeeder.seed(mysqlDataSource, synthRelCompletedRootState, true, UnitCapabilities.REGENERATE);
        RegenerateResult relTimeOnCompletedRoot = directService.regenerate(
                "r01",
                "类型校验矛盾",
                null,
                null,
                Map.of(),
                "fake-default",
                "v1",
                aiCtx -> {
                    throw new AssertionError("相对时间 UNCLEAR 分支不应调用 AI 后端");
                }
        );
        assertThat(relTimeOnCompletedRoot.regenerated()).isFalse();
        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE ident = 'r01' AND voided = 0 "
                            + "AND status = 'PROCESSING' AND completed_at IS NULL"
            )).isEqualTo(1L);
        }

        // 2.3 MySQL 列宽物理边界（reason 255/256、literal_value 4000/4001、ai_call_log.instance_position 512/513）
        // (a) reason 255 字符精确落库 vs 256 字符 STORAGE_CONFLICT 整单回滚
        for (int rLen : List.of(255, 256)) {
            ObjectNode reasonReq = ((ObjectNode) path1Req).deepCopy();
            reasonReq.put("reason", "原".repeat(rLen));
            CallContext rCtx = registry.newCallContext();
            JsonNode rResp = rCtx.call(UnitCapabilities.REGENERATE, reasonReq);
            JsonNode rStates = rCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                    .verify(reasonReq, rResp, rCtx.attachments())).isEmpty();
            if (rLen == 255) {
                assertThat(rResp.has("ok")).isTrue();
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryLong(
                            conn,
                            "SELECT CHAR_LENGTH(void_reason) FROM run_instance WHERE ident = 'r03'"
                    )).isEqualTo(255L);
                }
            } else {
                assertThat(rResp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
                assertThat(CanonicalJsonPrinter.printJsonNode(rStates.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(rStates.get("before")));
            }
        }

        // (b) literal_value 4000 字符成功落库 vs 4001 字符 STORAGE_CONFLICT 整单回滚
        ObjectNode r2BaseState = UnitRegenerateRuntimeTest.buildR2AndDownstreamPropagationState();
        for (int litLen : List.of(4000, 4001)) {
            String litText = (litLen == 4000 ? "甲" : "乙").repeat(litLen);
            ObjectNode litReq = UnitRegenerateRuntimeTest.buildMidFlightLiteralLengthRegenRequest(r2BaseState, litText);
            CallContext lCtx = registry.newCallContext();
            JsonNode lResp = lCtx.call(UnitCapabilities.REGENERATE, litReq);
            JsonNode lStates = lCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                    .verify(litReq, lResp, lCtx.attachments())).isEmpty();
            if (litLen == 4000) {
                assertThat(lResp.has("ok")).isTrue();
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryLong(
                            conn,
                            "SELECT CHAR_LENGTH(literal_value) FROM run_field_value WHERE literal_value LIKE '甲%'"
                    )).isEqualTo(4000L);
                }
            } else {
                assertThat(lResp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
                assertThat(CanonicalJsonPrinter.printJsonNode(lStates.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(lStates.get("before")));
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_cache")).isZero();
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_call_log")).isZero();
                }
            }
        }

        // (c) ai_call_log.instance_position 512 字符成功落库 vs 513 字符 STORAGE_CONFLICT 整单回滚
        for (int posLen : List.of(512, 513)) {
            ObjectNode posReq = UnitRegenerateRuntimeTest.buildDeepPositionRegenRequest(posLen);
            CallContext pCtx = registry.newCallContext();
            JsonNode pResp = pCtx.call(UnitCapabilities.REGENERATE, posReq);
            JsonNode pStates = pCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                    .verify(posReq, pResp, pCtx.attachments())).isEmpty();
            if (posLen == 512) {
                assertThat(pResp.has("ok")).isTrue();
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryLong(
                            conn,
                            "SELECT MAX(CHAR_LENGTH(instance_position)) FROM ai_call_log"
                    )).isEqualTo(512L);
                }
            } else {
                assertThat(pResp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
                assertThat(CanonicalJsonPrinter.printJsonNode(pStates.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(pStates.get("before")));
                try (Connection conn = mysqlDataSource.getConnection()) {
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_cache")).isZero();
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_call_log")).isZero();
                }
            }
        }
    }

    // =========================================================================
    // 3. 真实 MySQL 同执行并发互斥（FOR UPDATE）与跨执行缓存去重实测
    // =========================================================================

    private record ConcurrentAttemptOutcome(RegenerateResult okResult, UnitErrorCode errorCode) {
    }

    @Test
    void sameExecutionConcurrentRegenerateSerializesViaForUpdateAndCrossExecutionDeduplicatesAiCache()
            throws Exception {
        UnitRuntimeService service = new UnitRuntimeService(mysqlDataSource);

        // 3.1 同 execution_id 6 线程通过 CyclicBarrier 并发对同一活动列表子实例 r02 发起 unit.regenerate：
        //     由 run_execution FOR UPDATE 行锁严格串行化，仅 1 线程胜出完成作废重建，其余 5 线程确定性报 INSTANCE_ALREADY_VOIDED
        openCleanMySqlUnitSession(true);
        JsonNode sameExecState = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01", "r02", "r03"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/mysql_regen/team@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "一号成员：张伟（更新为张新）；二号成员：李娜；组长：张新。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/team@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "members",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r02",
                              "value_kind": "下层实例",
                              "child_instance_id": "r02",
                              "source": { "kind": "原文", "materials": ["src/d1/1~13"] },
                              "status": "已确认"
                            },
                            {
                              "item_seq": 2,
                              "item_id": "r03",
                              "value_kind": "下层实例",
                              "child_instance_id": "r03",
                              "source": { "kind": "原文", "materials": ["src/d1/15~21"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "leader",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "引用",
                            "ref_target_id": "r02",
                            "source": { "kind": "原文", "materials": ["src/d1/26~27"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/member@1",
                      "parent_instance_id": "r01",
                      "parent_field": "members",
                      "item_seq": 1,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~13", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "mname", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "张伟", "source": { "kind": "原文", "materials": ["src/d1/6~7"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/mysql_regen/member@1",
                      "parent_instance_id": "r01",
                      "parent_field": "members",
                      "item_seq": 2,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/15~21", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "mname", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "李娜", "source": { "kind": "原文", "materials": ["src/d1/20~21"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(MEMBER_TYPE_JSON, TEAM_LIST_TYPE_JSON));
        ObjectNode sameBefore = UnitStateSeeder.seed(
                mysqlDataSource,
                sameExecState,
                true,
                UnitCapabilities.REGENERATE
        );

        AiInvocationBackend sameExecBackend = aiCtx -> {
            if (aiCtx.callKind() == AiCallKind.EXTRACT) {
                return new BackendReply.ReplyText("{\"found\":true,\"value\":\"张新\",\"quote\":\"张新\"}");
            }
            if (aiCtx.callKind() == AiCallKind.SELECT) {
                return new BackendReply.ReplyText("{\"found\":true,\"selected\":\"1\",\"quote\":\"组长：张新\"}");
            }
            throw new AssertionError("未预期 AI 调用: " + aiCtx.callKind());
        };

        int sameExecThreads = 6;
        CyclicBarrier sameBarrier = new CyclicBarrier(sameExecThreads);
        ExecutorService samePool = Executors.newFixedThreadPool(sameExecThreads);
        List<ConcurrentAttemptOutcome> outcomes = new ArrayList<>(sameExecThreads);
        try {
            List<Future<ConcurrentAttemptOutcome>> futures = new ArrayList<>(sameExecThreads);
            for (int t = 0; t < sameExecThreads; t++) {
                futures.add(samePool.submit(() -> {
                    sameBarrier.await(10, TimeUnit.SECONDS);
                    try {
                        RegenerateResult ok = service.regenerate(
                                "r02",
                                "显式重建",
                                "同执行并发互斥测试",
                                null,
                                Map.of(),
                                "fake-default",
                                "v1",
                                sameExecBackend
                        );
                        return new ConcurrentAttemptOutcome(ok, null);
                    } catch (UnitException ex) {
                        return new ConcurrentAttemptOutcome(null, ex.errorCode());
                    }
                }));
            }
            for (Future<ConcurrentAttemptOutcome> f : futures) {
                outcomes.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            samePool.shutdownNow();
        }

        List<RegenerateResult> winners = outcomes.stream()
                .filter(o -> o.okResult() != null)
                .map(ConcurrentAttemptOutcome::okResult)
                .toList();
        List<UnitErrorCode> losers = outcomes.stream()
                .filter(o -> o.errorCode() != null)
                .map(ConcurrentAttemptOutcome::errorCode)
                .toList();

        assertThat(winners).hasSize(1);
        assertThat(losers)
                .hasSize(sameExecThreads - 1)
                .containsOnly(UnitErrorCode.INSTANCE_ALREADY_VOIDED);

        RegenerateResult winner = winners.get(0);
        assertThat(winner.regenerated()).isTrue();
        assertThat(winner.newTargetInstanceId()).isEqualTo("r04");
        assertThat(winner.voidedIds()).containsExactly("r02");

        ObjectNode sameAfter = UnitStateExporter.read(mysqlDataSource);
        assertThat(RunStateExpectation.verifyG1AndG2ActiveInstanceGraph(sameBefore, sameAfter, new ArrayList<>()))
                .isEmpty();
        try (Connection conn = mysqlDataSource.getConnection()) {
            long r01Id = queryLong(conn, "SELECT id FROM run_instance WHERE ident = 'r01'");
            assertThat(queryLong(
                    conn,
                    "SELECT COUNT(*) FROM run_instance WHERE parent_instance_id = " + r01Id
                            + " AND parent_field_ident = 'members' AND item_seq = 1 AND voided = 0 AND active_marker = 1"
            )).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM run_ident")).isEqualTo(4L);
        }

        // 3.2 跨 8 个不同 execution_id 多线程并发发起 unit.regenerate 且重建字段具有相同去标识指纹：
        //     零死锁全部成功，ai_cache 唯一指纹仅落 1 条记录，ai_call_log 完整追加 8 条，第 9 个执行 100% 命中缓存
        openCleanMySqlUnitSession(true);
        int crossThreads = 8;
        int totalExecs = crossThreads + 1;

        ObjectNode multiExecState = NF.objectNode();
        multiExecState.putArray("finalized").add(MAPPER.readTree(CROSS_EXEC_SINGLE_FIELD_TYPE_JSON));
        ArrayNode allocIds = multiExecState.putArray("allocated_ids");
        ArrayNode executions = multiExecState.putArray("executions");
        ArrayNode docs = multiExecState.putArray("material_docs");
        ArrayNode instances = multiExecState.putArray("instances");

        for (int i = 1; i <= totalExecs; i++) {
            String eid = String.format("r%02d", i);
            allocIds.add(eid);
            executions.addObject()
                    .put("execution_id", eid)
                    .put("stage", "s1")
                    .put("entry_type", "def/mysql_regen/single_doc@1")
                    .put("status", "执行中");
            docs.addObject()
                    .put("execution_id", eid)
                    .put("doc", "src/d1")
                    .put("source", "原始数据")
                    .put("content", "旧版摘要草稿；定稿统一摘要：季度核算闭环达标。");
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", eid);
            inst.put("execution_id", eid);
            inst.put("type", "def/mysql_regen/single_doc@1");
            inst.put("status", "已完成");
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            ObjectNode fObj = inst.putArray("fields").addObject();
            fObj.put("field", "summary");
            fObj.put("quantity", "必填");
            fObj.put("status", "已确认");
            ObjectNode rObj = fObj.putObject("result");
            rObj.put("value_kind", "字面量");
            rObj.put("value", "旧版摘要草稿");
            rObj.putObject("source").put("kind", "原文").putArray("materials").add("src/d1/1~6");
            rObj.put("status", "已确认");
        }
        UnitStateSeeder.seed(mysqlDataSource, multiExecState, true, UnitCapabilities.REGENERATE);

        CyclicBarrier crossBarrier = new CyclicBarrier(crossThreads);
        ExecutorService crossPool = Executors.newFixedThreadPool(crossThreads);
        try {
            List<Callable<RegenerateResult>> tasks = new ArrayList<>(crossThreads);
            for (int i = 1; i <= crossThreads; i++) {
                String eid = String.format("r%02d", i);
                tasks.add(() -> {
                    crossBarrier.await(10, TimeUnit.SECONDS);
                    return service.regenerate(
                            eid,
                            "显式重建",
                            "跨执行同指纹并发重建",
                            null,
                            Map.of(),
                            "fake-default",
                            "v1",
                            aiCtx -> {
                                assertThat(aiCtx.callKind()).isEqualTo(AiCallKind.EXTRACT);
                                return new BackendReply.ReplyText(
                                        "{\"found\":true,\"value\":\"季度核算闭环达标\",\"quote\":\"季度核算闭环达标\"}"
                                );
                            }
                    );
                });
            }
            List<Future<RegenerateResult>> futures = crossPool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            for (Future<RegenerateResult> f : futures) {
                RegenerateResult res = f.get(10, TimeUnit.SECONDS);
                assertThat(res.regenerated()).isTrue();
                assertThat(res.newTargetInstanceId()).isNotBlank();
                assertThat(res.voidedIds()).hasSize(1);
            }
        } finally {
            crossPool.shutdownNow();
        }

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'"))
                    .isEqualTo(crossThreads);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'FAILED'")).isZero();
        }

        // 第 9 个执行 r09 发起重建：新根实例具有相同去标识指纹，100% 命中 ai_cache（0 次后端调用）
        String ninthEid = String.format("r%02d", totalExecs);
        RegenerateResult ninthRes = service.regenerate(
                ninthEid,
                "显式重建",
                "第九执行验证跨执行缓存复用",
                null,
                Map.of(),
                "fake-default",
                "v1",
                aiCtx -> {
                    throw new AssertionError("第 9 个执行跨实例同指纹重建必须 100% 命中 ai_cache，不应调用后端: " + aiCtx);
                }
        );
        assertThat(ninthRes.regenerated()).isTrue();
        assertThat(ninthRes.cacheHitCount()).isEqualTo(1);

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_call_log WHERE status = 'SUCCESS'"))
                    .isEqualTo(totalExecs);
        }
    }

    // =========================================================================
    // 4. 真实 MySQL 多层祖先链兄弟字段校验失败跨层增量传播与中途 AI 失败 G2 守恒验证
    // =========================================================================

    @Test
    void multiLevelAncestorSiblingFieldCheckFailureIncrementalPropagationAndMidFlightG2OnMySql() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, MySqlUnitRegenerateTest::openCleanMySqlUnitSession);
        CapabilityRegistry registry = builder.build();
        UnitRuntimeService directService = new UnitRuntimeService(mysqlDataSource);

        // 4.1 3 层实例树正常完成路径（Root r01 -> Mid r02 -> Leaf r03）
        ObjectNode threeLvState = UnitRegenerateRuntimeTest.buildThreeLevelSiblingFailurePropagationState();
        ObjectNode threeLvOkReq = NF.objectNode();
        threeLvOkReq.set("state", threeLvState.deepCopy());
        threeLvOkReq.put("target_instance_id", "r03");
        threeLvOkReq.put("trigger", "显式重建");
        threeLvOkReq.put("reason", "MySQL三层跨层兄弟校验失败传播");
        threeLvOkReq.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "叶值" },
                      "reply_json": { "found": true, "value": "20", "quote": "20" }
                    },
                    {
                      "call_kind": "字段校验（自然语言）",
                      "match": { "field_name": "中层核准" },
                      "reply_json": { "conclusion": "是", "evidence_quotes": ["核准"], "reason": "核准口径一致" }
                    }
                  ]
                }
                """));

        CallContext okCtx = registry.newCallContext();
        JsonNode okResp = okCtx.call(UnitCapabilities.REGENERATE, threeLvOkReq);
        assertThat(okResp.has("ok")).as("MySQL 3 层跨层传播正常路径必须成功: " + okResp).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(threeLvOkReq, okResp, okCtx.attachments())).isEmpty();
        assertThat(okResp.path("ok").path("new_target_instance_id").asText()).isEqualTo("r08");

        List<String> voidedIds = new ArrayList<>();
        okResp.path("ok").path("voided_ids").forEach(n -> voidedIds.add(n.textValue()));
        assertThat(voidedIds).containsExactly("r03", "r04", "r05", "r06", "r07");

        try (Connection conn = mysqlDataSource.getConnection()) {
            UnitRegenerateRuntimeTest.assertZeroBrokenReferencesSqlG2(conn);
            long r08Id = queryLong(conn, "SELECT id FROM run_instance WHERE ident = 'r08'");
            for (String vid : List.of("r03", "r04", "r05", "r06", "r07")) {
                assertThat(queryLong(
                        conn,
                        "SELECT COUNT(*) FROM run_instance WHERE ident = '" + vid
                                + "' AND voided = 1 AND active_marker IS NULL AND voided_by_instance_id = " + r08Id
                )).isEqualTo(1L);
            }
        }

        // 4.2 3 层实例树中途调用期 AI 失败部分提交路径（FAKE_AI_NO_MATCH）
        openCleanMySqlUnitSession(true);
        ObjectNode before3Abort = UnitStateSeeder.seed(
                mysqlDataSource,
                threeLvState.deepCopy(),
                true,
                UnitCapabilities.REGENERATE
        );
        ObjectNode abort3Body = NF.objectNode();
        abort3Body.put("target_instance_id", "r03");
        abort3Body.put("trigger", "显式重建");
        abort3Body.put("reason", "MySQL三层中途AI失败G2");
        abort3Body.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "叶值" },
                      "reply_json": { "found": true, "value": "20", "quote": "20" }
                    }
                  ]
                }
                """));
        assertThatThrownBy(() -> directService.regenerateFromJson(abort3Body, true))
                .isInstanceOf(UnitException.class)
                .satisfies(ex -> assertThat(((UnitException) ex).errorCode()).isEqualTo(UnitErrorCode.FAKE_AI_NO_MATCH));

        ObjectNode after3Abort = UnitStateExporter.read(mysqlDataSource);
        ObjectNode full3AbortReq = abort3Body.deepCopy();
        full3AbortReq.set("state", threeLvState.deepCopy());
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.REGENERATE,
                full3AbortReq,
                NF.objectNode().put("error", "FAKE_AI_NO_MATCH"),
                before3Abort,
                after3Abort
        )).isEmpty();
        try (Connection conn = mysqlDataSource.getConnection()) {
            UnitRegenerateRuntimeTest.assertZeroBrokenReferencesSqlG2(conn);
            long r08Id = queryLong(conn, "SELECT id FROM run_instance WHERE ident = 'r08'");
            for (String vid : List.of("r03", "r04", "r05", "r06", "r07")) {
                assertThat(queryLong(
                        conn,
                        "SELECT COUNT(*) FROM run_instance WHERE ident = '" + vid
                                + "' AND voided = 1 AND voided_by_instance_id = " + r08Id
                )).isEqualTo(1L);
            }
        }

        // 4.3 4 层实例树在 Mid 第 4 步自然语言 type_check 触发 FAKE_AI_NO_MATCH 部分提交路径
        ObjectNode fourLvState = UnitRegenerateRuntimeTest.buildFourLevelMidNlTypeCheckPropagationState();
        openCleanMySqlUnitSession(true);
        ObjectNode before4Abort = UnitStateSeeder.seed(
                mysqlDataSource,
                fourLvState.deepCopy(),
                true,
                UnitCapabilities.REGENERATE
        );
        ObjectNode abort4Body = NF.objectNode();
        abort4Body.put("target_instance_id", "r04");
        abort4Body.put("trigger", "显式重建");
        abort4Body.put("reason", "MySQL四层Mid类型校验中途失败G2");
        abort4Body.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "叶值" },
                      "reply_json": { "found": true, "value": "20", "quote": "20" }
                    }
                  ]
                }
                """));
        assertThatThrownBy(() -> directService.regenerateFromJson(abort4Body, true))
                .isInstanceOf(UnitException.class)
                .satisfies(ex -> assertThat(((UnitException) ex).errorCode()).isEqualTo(UnitErrorCode.FAKE_AI_NO_MATCH));

        ObjectNode after4Abort = UnitStateExporter.read(mysqlDataSource);
        ObjectNode full4AbortReq = abort4Body.deepCopy();
        full4AbortReq.set("state", fourLvState.deepCopy());
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.REGENERATE,
                full4AbortReq,
                NF.objectNode().put("error", "FAKE_AI_NO_MATCH"),
                before4Abort,
                after4Abort
        )).isEmpty();
        try (Connection conn = mysqlDataSource.getConnection()) {
            UnitRegenerateRuntimeTest.assertZeroBrokenReferencesSqlG2(conn);
            long r07Id = queryLong(conn, "SELECT id FROM run_instance WHERE ident = 'r07'");
            for (String vid : List.of("r04", "r05", "r06")) {
                assertThat(queryLong(
                        conn,
                        "SELECT COUNT(*) FROM run_instance WHERE ident = '" + vid
                                + "' AND voided = 1 AND voided_by_instance_id = " + r07Id
                )).isEqualTo(1L);
            }
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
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
