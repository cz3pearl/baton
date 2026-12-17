package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.DesignLibrary;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.state.LinkStateExpectation;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 计划第 3.3 步执行计划推导、{@code baton-plan/1} 全层结构与规范键序校验、随执行保存（V9、R5）及状态预置/后状态变异反例单元测试。
 */
public class ExecutionPlanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MINIMAL_ITEM_V1 = """
            {
              "identifier": "def/a/item",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "条目",
              "sentence": "{title}",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
              ]
            }
            """;

    private static final String MINIMAL_ITEM_PLAN = """
            {
              "format": "baton-plan/1",
              "entry_type": "def/a/item@1",
              "static_types": [
                {
                  "type": "def/a/item@1",
                  "identifier": "def/a/item",
                  "version": 1,
                  "name": "条目",
                  "deprecated": false
                }
              ],
              "dynamic_slots": [],
              "type_plans": [
                {
                  "type": "def/a/item@1",
                  "identifier": "def/a/item",
                  "version": 1,
                  "name": "条目",
                  "params": [],
                  "field_order": ["title"],
                  "fields": [
                    {
                      "identifier": "title",
                      "quantity": "必填",
                      "category": "值或引用",
                      "value_kind": "内置值类型",
                      "target": "def/core/text",
                      "fill_mode": "抽取"
                    }
                  ],
                  "checks": [],
                  "recursion_points": [],
                  "dependencies": []
                }
              ]
            }
            """;

    /**
     * 同时覆盖全部 12 类对象的富执行计划快照（含无使用处槽位、带传参使用处、静态重入与动态复合两类递归点、
     * 表达式/自然语言校验、动态类型/引用/传参三类依赖边）。
     */
    private static final String RICH_TWO_TYPE_PLAN = """
            {
              "format": "baton-plan/1",
              "entry_type": "def/demo/plan_entry@1",
              "static_types": [
                {
                  "type": "def/demo/plan_entry@1",
                  "identifier": "def/demo/plan_entry",
                  "version": 1,
                  "name": "示例入口",
                  "deprecated": false
                },
                {
                  "type": "def/demo/plan_step@1",
                  "identifier": "def/demo/plan_step",
                  "version": 1,
                  "name": "示例步骤",
                  "deprecated": false
                }
              ],
              "dynamic_slots": [
                {
                  "defined_at": "def/demo/plan_entry@1#unused_def",
                  "owner_type": "def/demo/plan_entry@1",
                  "field": "unused_def",
                  "definition_kind": "值类型定义",
                  "usages": []
                },
                {
                  "defined_at": "def/demo/plan_step@1#val_def",
                  "owner_type": "def/demo/plan_step@1",
                  "field": "val_def",
                  "definition_kind": "值类型定义",
                  "usages": [
                    {
                      "used_at": "def/demo/plan_step@1#metric",
                      "owner_type": "def/demo/plan_step@1",
                      "field": "metric",
                      "quantity": "必填",
                      "source_path": ["val_def"],
                      "via_reference": false,
                      "arguments": []
                    }
                  ]
                },
                {
                  "defined_at": "def/demo/plan_step@1#sub_def",
                  "owner_type": "def/demo/plan_step@1",
                  "field": "sub_def",
                  "definition_kind": "复合类型定义",
                  "usages": [
                    {
                      "used_at": "def/demo/plan_step@1#sub",
                      "owner_type": "def/demo/plan_step@1",
                      "field": "sub",
                      "quantity": "可选",
                      "source_path": ["sub_def"],
                      "via_reference": false,
                      "arguments": [
                        {
                          "param": "tag",
                          "value": "{$scope_tag}",
                          "value_type": "def/core/text",
                          "value_quantity": "必填"
                        }
                      ]
                    }
                  ]
                }
              ],
              "type_plans": [
                {
                  "type": "def/demo/plan_entry@1",
                  "identifier": "def/demo/plan_entry",
                  "version": 1,
                  "name": "示例入口",
                  "params": [],
                  "field_order": ["title", "unused_def", "step"],
                  "fields": [
                    {
                      "identifier": "title",
                      "quantity": "必填",
                      "category": "值或引用",
                      "value_kind": "内置值类型",
                      "target": "def/core/text",
                      "fill_mode": "抽取"
                    },
                    {
                      "identifier": "unused_def",
                      "quantity": "必填",
                      "category": "定义",
                      "value_kind": "值类型定义",
                      "target": "def/core/value_type_def"
                    },
                    {
                      "identifier": "step",
                      "quantity": "必填",
                      "category": "复合",
                      "value_kind": "静态复合类型",
                      "target": "def/demo/plan_step@1"
                    }
                  ],
                  "checks": [
                    {
                      "at": "def/demo/plan_entry@1#title/字段校验1",
                      "kind": "字段校验",
                      "field": "title",
                      "scope": "本身",
                      "form": "表达式",
                      "judge": "系统",
                      "used_fields": ["title"],
                      "when": {
                        "trigger": "本字段处理完毕后立即判定",
                        "after_field": "title",
                        "condition": "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"
                      }
                    },
                    {
                      "at": "def/demo/plan_entry@1#类型校验1",
                      "kind": "类型校验",
                      "scope": "本身",
                      "form": "自然语言",
                      "judge": "AI",
                      "when": {
                        "trigger": "全部字段处理完后、还原检查之前"
                      }
                    }
                  ],
                  "recursion_points": [
                    {
                      "at": "def/demo/plan_entry@1#step",
                      "field": "step",
                      "kind": "静态类型重入",
                      "target_type": "def/demo/plan_step@1",
                      "compare_with": "该静态类型上一次出现的实例"
                    }
                  ],
                  "dependencies": [
                    {
                      "kind": "传参",
                      "from_kind": "字段",
                      "from_field": "title",
                      "from_path": ["title"],
                      "to_field": "step",
                      "to_param": "scope_tag"
                    }
                  ]
                },
                {
                  "type": "def/demo/plan_step@1",
                  "identifier": "def/demo/plan_step",
                  "version": 1,
                  "name": "示例步骤",
                  "params": [
                    {
                      "identifier": "scope_tag",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "passing_mode": "按值"
                    }
                  ],
                  "field_order": ["tags", "picked_tag", "val_def", "metric", "sub_def", "sub"],
                  "fields": [
                    {
                      "identifier": "tags",
                      "quantity": "列表",
                      "category": "值或引用",
                      "value_kind": "内置值类型",
                      "target": "def/core/text",
                      "fill_mode": "抽取"
                    },
                    {
                      "identifier": "picked_tag",
                      "quantity": "可选",
                      "category": "值或引用",
                      "value_kind": "引用",
                      "target": "tags",
                      "fill_mode": "选择"
                    },
                    {
                      "identifier": "val_def",
                      "quantity": "必填",
                      "category": "定义",
                      "value_kind": "值类型定义",
                      "target": "def/core/value_type_def"
                    },
                    {
                      "identifier": "metric",
                      "quantity": "必填",
                      "category": "值或引用",
                      "value_kind": "动态值类型",
                      "target": "{val_def}",
                      "dynamic_source": "def/demo/plan_step@1#val_def",
                      "fill_mode": "运行时确定"
                    },
                    {
                      "identifier": "sub_def",
                      "quantity": "必填",
                      "category": "定义",
                      "value_kind": "复合类型定义",
                      "target": "def/core/composite_type_def"
                    },
                    {
                      "identifier": "sub",
                      "quantity": "可选",
                      "category": "复合",
                      "value_kind": "动态复合类型",
                      "target": "{sub_def}",
                      "dynamic_source": "def/demo/plan_step@1#sub_def"
                    }
                  ],
                  "checks": [
                    {
                      "at": "def/demo/plan_step@1#类型校验1",
                      "kind": "类型校验",
                      "scope": "本身",
                      "form": "表达式",
                      "judge": "系统",
                      "used_fields": [],
                      "when": {
                        "trigger": "实例开始时立即判定",
                        "condition": "用到的字段均已处理完毕且无待引导、受阻、暂缺"
                      }
                    }
                  ],
                  "recursion_points": [
                    {
                      "at": "def/demo/plan_step@1#sub",
                      "field": "sub",
                      "kind": "动态复合类型",
                      "compare_with": "路径上最近的动态复合类型实例"
                    }
                  ],
                  "dependencies": [
                    {
                      "kind": "引用",
                      "from_kind": "字段",
                      "from_field": "tags",
                      "from_path": ["tags"],
                      "to_field": "picked_tag"
                    },
                    {
                      "kind": "动态类型",
                      "from_kind": "字段",
                      "from_field": "val_def",
                      "from_path": ["val_def"],
                      "to_field": "metric",
                      "defined_at": "def/demo/plan_step@1#val_def"
                    },
                    {
                      "kind": "动态类型",
                      "from_kind": "字段",
                      "from_field": "sub_def",
                      "from_path": ["sub_def"],
                      "to_field": "sub",
                      "defined_at": "def/demo/plan_step@1#sub_def"
                    },
                    {
                      "kind": "传参",
                      "from_kind": "参数",
                      "from_param": "scope_tag",
                      "from_path": ["$scope_tag"],
                      "to_field": "sub",
                      "to_param": "tag"
                    }
                  ]
                }
              ]
            }
            """;

    @Test
    void tcPlanAll52CasesMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = ExecutionPlanTest.class.getResourceAsStream("/lang/TC-PLAN.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-PLAN.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-PLAN");
        assertThat(group.cases()).hasSize(52);

        int prepareCount = 0;
        int getPlanCount = 0;
        CaseRunner runner = CaseRunner.createDefault();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            if (LinkCapabilities.PREPARE_EXECUTION.equals(item.capability())) {
                prepareCount++;
            } else if (LinkCapabilities.GET_PLAN.equals(item.capability())) {
                getPlanCount++;
            }
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 执行失败: " + result.failureReason())
                    .isTrue();
            assertThat(result.actualResponse()).isNotNull();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 响应 JSON 对象各层字段插入顺序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
        assertThat(prepareCount).isEqualTo(33);
        assertThat(getPlanCount).isEqualTo(19);
    }

    @Test
    void crossCapabilityV9PlanSnapshotImmutabilityPassesOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            verifyCrossCapabilityV9Immutability(sandbox.dataSource(), "H2");
        }
    }

    /**
     * 在同一真实数据库实例上跨能力串联核验两条 V9 快照不可变保证（H2 与临时 MySQL 双端共用）：
     * <ol>
     *   <li>{@code prepare_execution -> create_execution -> void_execution -> get_plan}：作废执行后状态变为已结束/已作废并记录
     *       {@code superseded_by}，而原 {@code run_plan} 快照与导出 {@code executions[0].plan} 逐字、逐键序原样保留（{@code DEC-20261217-02}）；</li>
     *   <li>{@code prepare_execution -> deprecate(@1) & 定稿 @2 -> get_plan}：类型库事后标为不再推荐与升版完全不影响已保存计划快照（V9、R5）。</li>
     * </ol>
     */
    public static void verifyCrossCapabilityV9Immutability(DataSource dataSource, String engineLabel) throws Exception {
        // ---------- 串联 1：作废执行原样保留计划快照 ----------
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        DesignLibrary designLib = new DesignLibrary(dataSource);
        LinkRuntimeService linkService = new LinkRuntimeService(dataSource);

        designLib.createDesign("初始设计", "用于V9串联验证");
        designLib.createDraftFromEntry("初始设计", new CompositeTypeDef(
                new StaticTypeRef("def/v9/target", null),
                "目标概念",
                "第一版说明",
                List.of(),
                "{title}。",
                List.of(new FieldDef(
                        Identifier.parse("title"),
                        "标题",
                        Quantity.REQUIRED,
                        null,
                        new BuiltinTypeRef("def/core/text"),
                        null,
                        List.of(),
                        "标题说明",
                        List.of()
                )),
                List.of()
        ));
        designLib.finalizeDesign("初始设计");

        PrepareExecutionResult r01Prepared = linkService.prepareExecution("extract", "def/v9/target@1");
        assertThat(r01Prepared.linked()).isTrue();
        assertThat(r01Prepared.execution().executionId()).isEqualTo("r01");
        assertThat(r01Prepared.execution().status()).isEqualTo(ExecutionStatus.PLANNED);
        String initialPlanText = CanonicalJsonPrinter.printJsonNode(r01Prepared.plan());

        // r02 仅创建执行记录（status = CREATED），尚未生成计划，调用 getPlan 应报 PLAN_NOT_FOUND
        ExecutionRecord r02Created = linkService.createExecution("extract", "def/v9/target@1");
        assertThat(r02Created.executionId()).isEqualTo("r02");
        assertThatThrownBy(() -> linkService.getPlan("r02"))
                .isInstanceOf(LinkException.class)
                .extracting(ex -> ((LinkException) ex).code())
                .isEqualTo(LinkErrorCode.PLAN_NOT_FOUND);

        // 作废 r01 并指向 r02
        ExecutionRecord r01Voided = linkService.voidExecution("r01", "r02");
        assertThat(r01Voided.status()).isEqualTo(ExecutionStatus.ENDED);
        assertThat(r01Voided.outcome()).isEqualTo(ExecutionOutcome.VOIDED);
        assertThat(r01Voided.supersededBy()).isEqualTo("r02");

        // getPlan("r01") 仍完整读回原快照，逐字加键序完全不变
        ExecutionWithPlan r01AfterVoid = linkService.getPlan("r01");
        assertThat(r01AfterVoid.execution().status()).isEqualTo(ExecutionStatus.ENDED);
        assertThat(r01AfterVoid.execution().outcome()).isEqualTo(ExecutionOutcome.VOIDED);
        assertThat(r01AfterVoid.execution().supersededBy()).isEqualTo("r02");
        assertThat(CanonicalJsonPrinter.printJsonNode(r01AfterVoid.plan()))
                .as(engineLabel + ": voidExecution 作废后 getPlan 读回的快照须逐字节原样保留（V9）")
                .isEqualTo(initialPlanText);

        ObjectNode exportedAfterVoid = LinkStateExporter.read(dataSource);
        JsonNode exportedExec0 = exportedAfterVoid.path("executions").get(0);
        JsonNode exportedExec1 = exportedAfterVoid.path("executions").get(1);
        assertThat(exportedExec0.path("status").asText()).isEqualTo("已结束");
        assertThat(exportedExec0.path("outcome").asText()).isEqualTo("已作废");
        assertThat(exportedExec0.path("superseded_by").asText()).isEqualTo("r02");
        assertThat(CanonicalJsonPrinter.printJsonNode(exportedExec0.get("plan"))).isEqualTo(initialPlanText);
        assertThat(exportedExec1.has("plan")).isFalse();

        // ---------- 串联 2：类型库事后标为 deprecated 与定稿 @2 新版本不影响已保存计划快照 ----------
        designLib.deprecate(new StaticTypeRef("def/v9/target", 1));
        // 物理删除已被执行引用的 @1 必须被拒绝（V9）
        assertThatThrownBy(() -> designLib.deleteVersion(new StaticTypeRef("def/v9/target", 1)))
                .isInstanceOf(RuntimeException.class);

        designLib.createDesign("升级二版设计", "增加新字段");
        designLib.createDraftFromLatest("升级二版设计", new StaticTypeRef("def/v9/target", null));
        designLib.saveDraft("升级二版设计", new CompositeTypeDef(
                new StaticTypeRef("def/v9/target", null),
                "目标概念",
                "第二版说明",
                List.of(),
                "{title}，{extra}。",
                List.of(
                        new FieldDef(
                                Identifier.parse("title"),
                                "标题",
                                Quantity.REQUIRED,
                                null,
                                new BuiltinTypeRef("def/core/text"),
                                null,
                                List.of(),
                                "标题说明",
                                List.of()
                        ),
                        new FieldDef(
                                Identifier.parse("extra"),
                                "补充",
                                Quantity.REQUIRED,
                                null,
                                new BuiltinTypeRef("def/core/number"),
                                null,
                                List.of(),
                                "补充数值",
                                List.of()
                        )
                ),
                List.of()
        ));
        designLib.finalizeDesign("升级二版设计");

        // 新建执行 r03（@1 此时 deprecated=true）与 r04（@2 含两个字段）作为对照
        PrepareExecutionResult r03OnDeprecatedV1 = linkService.prepareExecution("extract", "def/v9/target@1");
        assertThat(r03OnDeprecatedV1.plan().path("static_types").get(0).path("deprecated").asBoolean()).isTrue();
        PrepareExecutionResult r04OnV2 = linkService.prepareExecution("extract", "def/v9/target@2");
        assertThat(r04OnV2.plan().path("type_plans").get(0).path("field_order")).hasSize(2);

        // 再次调用 getPlan("r01")：快照仍定格在创建时刻（deprecated=false、version=1、单字段 ["title"]），绝不按当前类型库重算
        ExecutionWithPlan r01AfterLibraryChange = linkService.getPlan("r01");
        assertThat(r01AfterLibraryChange.plan().path("static_types").get(0).path("deprecated").asBoolean()).isFalse();
        assertThat(r01AfterLibraryChange.plan().path("static_types").get(0).path("version").asInt()).isEqualTo(1);
        assertThat(r01AfterLibraryChange.plan().path("type_plans").get(0).path("field_order"))
                .extracting(JsonNode::asText)
                .containsExactly("title");
        assertThat(CanonicalJsonPrinter.printJsonNode(r01AfterLibraryChange.plan()))
                .as(engineLabel + ": 类型库 deprecate 与定稿 @2 后 getPlan('r01') 快照须与初始保存时刻逐字节一致（V9、R5）")
                .isEqualTo(initialPlanText);

        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
    }

    @Test
    void stateSeederSupportsOptionalPlanInStep31And32AndEnforcesStep33PreStateContract() throws Exception {
        // 1. 正例：在 3.1/3.2 全部 5 个能力下，"已就绪"、"执行中"、"已结束" 带合法 plan 与不带 plan 均合法
        String stateWithOptionalPlans = """
                {
                  "finalized": [%s],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪", "plan": %s },
                    { "execution_id": "r02", "stage": "s1", "entry_type": "def/a/item@1", "status": "执行中", "plan": %s },
                    { "execution_id": "r03", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "完成", "plan": %s },
                    { "execution_id": "r04", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪" },
                    { "execution_id": "r05", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "已作废" }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN, MINIMAL_ITEM_PLAN, MINIMAL_ITEM_PLAN);

        for (String cap : List.of(
                LinkCapabilities.ALLOCATE_ID,
                LinkCapabilities.CREATE_EXECUTION,
                LinkCapabilities.GET_EXECUTION,
                LinkCapabilities.VOID_EXECUTION,
                LinkCapabilities.CHECK
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                ObjectNode seeded = LinkStateSeeder.seed(
                        sandbox.dataSource(),
                        MAPPER.readTree(stateWithOptionalPlans),
                        true,
                        cap
                );
                JsonNode execs = seeded.path("executions");
                assertThat(execs).hasSize(5);
                assertThat(execs.get(0).has("plan")).isTrue();
                assertThat(execs.get(1).has("plan")).isTrue();
                assertThat(execs.get(2).has("plan")).isTrue();
                assertThat(execs.get(3).has("plan")).isFalse();
                assertThat(execs.get(4).has("plan")).isFalse();

                long planRowCount = JdbcTransactions.read(sandbox.dataSource(), conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM run_plan");
                         ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getLong(1);
                    }
                });
                assertThat(planRowCount).isEqualTo(3L);
            }
        }

        // 2. 正例：在 3.3 能力下，"已结束" 状态带或不带 plan 均合法（如从 "已创建" 直接作废的执行无 plan）
        String state33EndedWithAndWithoutPlan = """
                {
                  "finalized": [%s],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "完成", "plan": %s },
                    { "execution_id": "r02", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "已作废" }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN);
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            ObjectNode seeded = LinkStateSeeder.seed(
                    sandbox.dataSource(),
                    MAPPER.readTree(state33EndedWithAndWithoutPlan),
                    true,
                    LinkCapabilities.GET_PLAN
            );
            assertThat(seeded.path("executions").get(0).has("plan")).isTrue();
            assertThat(seeded.path("executions").get(1).has("plan")).isFalse();
        }

        // 3. 反例：逐项验证抛出 StateRejectedException 并在能力层转抛 CapabilityInputException
        record BadPreState(String label, String capability, String stateJson) {
        }
        List<BadPreState> badCases = List.of(
                // "已创建" 状态携带合法 plan（覆盖 3.1、3.2、3.3 能力）
                new BadPreState("created-with-valid-plan-3.1", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": %s }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN)),
                new BadPreState("created-with-valid-plan-3.2", LinkCapabilities.CHECK, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": %s }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN)),
                new BadPreState("created-with-valid-plan-prepare", LinkCapabilities.PREPARE_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": %s }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN)),
                new BadPreState("created-with-valid-plan-get-plan", LinkCapabilities.GET_PLAN, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": %s }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN)),

                // 3.3 能力下 "已就绪" 或 "执行中" 缺少 plan
                new BadPreState("prepare-planned-missing-plan", LinkCapabilities.PREPARE_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new BadPreState("prepare-running-missing-plan", LinkCapabilities.PREPARE_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "执行中" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new BadPreState("get-plan-planned-missing-plan", LinkCapabilities.GET_PLAN, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new BadPreState("get-plan-running-missing-plan", LinkCapabilities.GET_PLAN, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "执行中" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),

                // plan.entry_type 与 execution.entry_type 不一致
                new BadPreState("plan-entry-type-mismatch", LinkCapabilities.GET_PLAN, """
                        {
                          "finalized": [
                            %s,
                            {
                              "identifier": "def/a/other",
                              "version": 1,
                              "name": "另一条目",
                              "sentence": "{title}",
                              "fields": [
                                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                              ]
                            }
                          ],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/other@1", "status": "已就绪", "plan": %s }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1, MINIMAL_ITEM_PLAN)),

                // link.get_plan 携带 corrupted_finalized（即使为空数组 []）
                new BadPreState("get-plan-with-empty-corrupted", LinkCapabilities.GET_PLAN,
                        "{\"corrupted_finalized\": []}")
        );

        CapabilityRegistry registry = DefaultCapabilities.registry();
        for (BadPreState bad : badCases) {
            JsonNode stateNode = MAPPER.readTree(bad.stateJson());
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> LinkStateSeeder.seed(
                        sandbox.dataSource(), stateNode, true, bad.capability()))
                        .as("反例 [" + bad.label() + "] 必须抛出 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);
            }
            ObjectNode input = MAPPER.createObjectNode();
            input.set("state", stateNode);
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(bad.capability(), input))
                    .as("反例 [" + bad.label() + "] 经能力调用必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    @Test
    void planValidatorRejectsAllTwelveObjectKeyOrderPermutationsAndNormalizesWhenNonStrict() throws Exception {
        ObjectNode baseline = (ObjectNode) MAPPER.readTree(RICH_TWO_TYPE_PLAN);
        ObjectNode validatedBaseline = ExecutionPlanValidator.validate(baseline, true);
        String canonicalBaselineText = CanonicalJsonPrinter.printJsonNode(baseline);
        assertThat(CanonicalJsonPrinter.printJsonNode(validatedBaseline)).isEqualTo(canonicalBaselineText);

        Map<String, Consumer<ObjectNode>> twelveKeyOrderMutators = new LinkedHashMap<>();
        twelveKeyOrderMutators.put("1-top-plan", root -> swapFirstTwoKeys(root));
        twelveKeyOrderMutators.put("2-static_types[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("static_types").get(0)));
        twelveKeyOrderMutators.put("3-dynamic_slots[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("dynamic_slots").get(0)));
        twelveKeyOrderMutators.put("4-usages[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("dynamic_slots").get(2).path("usages").get(0)));
        twelveKeyOrderMutators.put("5-arguments[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("dynamic_slots").get(2)
                        .path("usages").get(0).path("arguments").get(0)));
        twelveKeyOrderMutators.put("6-type_plans[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(0)));
        twelveKeyOrderMutators.put("7-params[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(1).path("params").get(0)));
        twelveKeyOrderMutators.put("8-fields[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(0).path("fields").get(0)));
        twelveKeyOrderMutators.put("9-checks[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(0).path("checks").get(0)));
        twelveKeyOrderMutators.put("10-when",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(0).path("checks").get(0).path("when")));
        twelveKeyOrderMutators.put("11-recursion_points[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(0).path("recursion_points").get(0)));
        twelveKeyOrderMutators.put("12-dependencies[0]",
                root -> swapFirstTwoKeys((ObjectNode) root.path("type_plans").get(0).path("dependencies").get(0)));

        assertThat(twelveKeyOrderMutators).hasSize(12);

        for (Map.Entry<String, Consumer<ObjectNode>> entry : twelveKeyOrderMutators.entrySet()) {
            ObjectNode mutated = baseline.deepCopy();
            entry.getValue().accept(mutated);
            assertThat(CanonicalJsonPrinter.printJsonNode(mutated)).isNotEqualTo(canonicalBaselineText);

            assertThatThrownBy(() -> ExecutionPlanValidator.validate(mutated, true))
                    .as("12 类对象键序反例 [" + entry.getKey() + "] 严格模式必须拒绝")
                    .isInstanceOf(PlanValidationException.class)
                    .hasMessageContaining("键顺序");

            ObjectNode normalized = ExecutionPlanValidator.validate(mutated, false);
            assertThat(CanonicalJsonPrinter.printJsonNode(normalized))
                    .as("非严格模式归一化后须与规范文本逐字节一致 [" + entry.getKey() + "]")
                    .isEqualTo(canonicalBaselineText);
        }
    }

    @Test
    void planValidatorRejectsOmittedEmptyArraysNullOrForbiddenConditionalKeysBuiltinFormBadWhenAndCrossSectionMismatches()
            throws Exception {
        ObjectNode rich = (ObjectNode) MAPPER.readTree(RICH_TWO_TYPE_PLAN);
        ObjectNode minimal = (ObjectNode) MAPPER.readTree(MINIMAL_ITEM_PLAN);

        Map<String, ObjectNode> invalidPlans = new LinkedHashMap<>();

        // 1. format 非 baton-plan/1
        invalidPlans.put("bad-format", mutate(minimal, r -> r.put("format", "baton-plan/2")));

        // 2. 空数组键被省略
        invalidPlans.put("omit-dynamic_slots", mutate(minimal, r -> r.remove("dynamic_slots")));
        invalidPlans.put("omit-slot-usages",
                mutate(rich, r -> ((ObjectNode) r.path("dynamic_slots").get(0)).remove("usages")));
        invalidPlans.put("omit-usage-arguments",
                mutate(rich, r -> ((ObjectNode) r.path("dynamic_slots").get(1).path("usages").get(0)).remove("arguments")));
        invalidPlans.put("omit-params",
                mutate(minimal, r -> ((ObjectNode) r.path("type_plans").get(0)).remove("params")));
        invalidPlans.put("omit-checks",
                mutate(minimal, r -> ((ObjectNode) r.path("type_plans").get(0)).remove("checks")));
        invalidPlans.put("omit-used_fields",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(1).path("checks").get(0)).remove("used_fields")));
        invalidPlans.put("omit-recursion_points",
                mutate(minimal, r -> ((ObjectNode) r.path("type_plans").get(0)).remove("recursion_points")));
        invalidPlans.put("omit-dependencies",
                mutate(minimal, r -> ((ObjectNode) r.path("type_plans").get(0)).remove("dependencies")));

        // 3. 条件标量键写成 null 或在不该出现的分支出现
        invalidPlans.put("null-fill_mode",
                mutate(minimal, r -> ((ObjectNode) r.path("type_plans").get(0).path("fields").get(0)).putNull("fill_mode")));
        invalidPlans.put("fill_mode-on-composite",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("fields").get(2)).put("fill_mode", "抽取")));
        invalidPlans.put("fill_mode-on-def",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("fields").get(1)).put("fill_mode", "抽取")));
        invalidPlans.put("dyn-val-fill_mode-not-runtime",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(1).path("fields").get(3)).put("fill_mode", "抽取")));
        invalidPlans.put("dynamic_source-on-builtin",
                mutate(minimal, r -> insertBeforeKey(
                        (ObjectNode) r.path("type_plans").get(0).path("fields").get(0),
                        "fill_mode",
                        "dynamic_source",
                        MAPPER.getNodeFactory().textNode("def/a/item@1#title")
                )));
        invalidPlans.put("field-on-type-check",
                mutate(rich, r -> insertBeforeKey(
                        (ObjectNode) r.path("type_plans").get(0).path("checks").get(1),
                        "scope",
                        "field",
                        MAPPER.getNodeFactory().textNode("title")
                )));
        invalidPlans.put("used_fields-on-natural-check",
                mutate(rich, r -> insertBeforeKey(
                        (ObjectNode) r.path("type_plans").get(0).path("checks").get(1),
                        "when",
                        "used_fields",
                        MAPPER.createArrayNode()
                )));
        invalidPlans.put("null-after_field",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("checks").get(0).path("when"))
                        .putNull("after_field")));
        invalidPlans.put("after_field-on-empty-uf-type-check",
                mutate(rich, r -> insertBeforeKey(
                        (ObjectNode) r.path("type_plans").get(1).path("checks").get(0).path("when"),
                        "condition",
                        "after_field",
                        MAPPER.getNodeFactory().textNode("tags")
                )));
        invalidPlans.put("condition-on-natural-check",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("checks").get(1).path("when"))
                        .put("condition", "不应出现")));
        invalidPlans.put("null-target_type",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("recursion_points").get(0))
                        .putNull("target_type")));
        invalidPlans.put("target_type-on-dyn-comp-rp",
                mutate(rich, r -> insertBeforeKey(
                        (ObjectNode) r.path("type_plans").get(1).path("recursion_points").get(0),
                        "compare_with",
                        "target_type",
                        MAPPER.getNodeFactory().textNode("def/demo/plan_step@1")
                )));
        invalidPlans.put("dep-both-from-field-and-param",
                mutate(rich, r -> insertBeforeKey(
                        (ObjectNode) r.path("type_plans").get(0).path("dependencies").get(0),
                        "from_path",
                        "from_param",
                        MAPPER.getNodeFactory().textNode("p")
                )));
        invalidPlans.put("dep-to_param-on-ref",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(1).path("dependencies").get(0))
                        .put("to_param", "scope_tag")));

        // 4. checks[*].form == "内置"、when 文案不匹配、dependencies 同 to_field 错序
        invalidPlans.put("check-form-builtin",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("checks").get(1)).put("form", "内置")));
        invalidPlans.put("check-when-trigger-mismatch",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("checks").get(0).path("when"))
                        .put("trigger", "全部字段处理完后、还原检查之前")));
        invalidPlans.put("check-when-condition-mismatch",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("checks").get(0).path("when"))
                        .put("condition", "随便写的条件")));
        invalidPlans.put("dep-order-arg-before-dyn", mutate(rich, r -> {
            ArrayNode deps = (ArrayNode) r.path("type_plans").get(1).path("dependencies");
            JsonNode dynSub = deps.get(2).deepCopy();
            JsonNode argSub = deps.get(3).deepCopy();
            deps.set(2, argSub);
            deps.set(3, dynSub);
        }));

        // 5. 第 4 段 4 类跨节不自洽反例
        // 5a. type_plans 与 static_types 头部不一致
        invalidPlans.put("cross-head-name-mismatch",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0)).put("name", "被篡改名称")));
        // 5b. 静态复合传参 to_param 不在目标 type_plan.params 中
        invalidPlans.put("cross-to_param-not-in-callee",
                mutate(rich, r -> ((ObjectNode) r.path("type_plans").get(0).path("dependencies").get(0))
                        .put("to_param", "nonexistent_param")));
        // 5c. recursion_points 与 G_comp 可达性不一致（纯静态树多报递归点、含动态复合树漏报递归点）
        invalidPlans.put("cross-rp-over-reported", mutate(minimal, r -> {
            ObjectNode tp = (ObjectNode) r.path("type_plans").get(0);
            ((ArrayNode) tp.get("field_order")).add("self_sub");
            ObjectNode subField = MAPPER.createObjectNode();
            subField.put("identifier", "self_sub");
            subField.put("quantity", "可选");
            subField.put("category", "复合");
            subField.put("value_kind", "静态复合类型");
            subField.put("target", "def/a/item@1");
            ((ArrayNode) tp.get("fields")).add(subField);
            ObjectNode bogusRp = MAPPER.createObjectNode();
            bogusRp.put("at", "def/a/item@1#self_sub");
            bogusRp.put("field", "self_sub");
            bogusRp.put("kind", "静态类型重入");
            bogusRp.put("target_type", "def/a/item@1");
            bogusRp.put("compare_with", "该静态类型上一次出现的实例");
            ((ArrayNode) tp.get("recursion_points")).add(bogusRp);
        }));
        invalidPlans.put("cross-rp-under-reported",
                mutate(rich, r -> ((ArrayNode) r.path("type_plans").get(0).path("recursion_points")).removeAll()));
        // 5d. dynamic_slots 漏列无使用处的定义字段、槽位错序、名字传参与 dependencies 不一致、动态值类型使用处带传参
        invalidPlans.put("cross-slot-missing-unused-def",
                mutate(rich, r -> ((ArrayNode) r.path("dynamic_slots")).remove(0)));
        invalidPlans.put("cross-slot-wrong-order", mutate(rich, r -> {
            ArrayNode slots = (ArrayNode) r.path("dynamic_slots");
            JsonNode s1 = slots.get(1).deepCopy();
            JsonNode s2 = slots.get(2).deepCopy();
            slots.set(1, s2);
            slots.set(2, s1);
        }));
        invalidPlans.put("cross-slot-name-arg-mismatch", mutate(rich, r -> {
            ((ArrayNode) r.path("dynamic_slots").get(2).path("usages").get(0).path("arguments")).removeAll();
        }));
        invalidPlans.put("cross-val-def-usage-with-arg", mutate(rich, r -> {
            ObjectNode arg = MAPPER.createObjectNode();
            arg.put("param", "p");
            arg.put("value", "\"字面量\"");
            arg.put("value_type", "def/core/text");
            arg.put("value_quantity", "必填");
            ((ArrayNode) r.path("dynamic_slots").get(1).path("usages").get(0).path("arguments")).add(arg);
        }));

        for (Map.Entry<String, ObjectNode> tc : invalidPlans.entrySet()) {
            assertThatThrownBy(() -> ExecutionPlanValidator.validate(tc.getValue(), true))
                    .as("快照变异反例 [" + tc.getKey() + "] 必须抛出 PlanValidationException")
                    .isInstanceOf(PlanValidationException.class);
        }
    }

    @Test
    void postStateExpectationCatchesAllStep33AndVoidPlanMutations() throws Exception {
        ObjectNode validPlan = (ObjectNode) MAPPER.readTree(MINIMAL_ITEM_PLAN);

        ObjectNode baseBefore = LinkStateExporter.emptyState();
        ((ArrayNode) baseBefore.path("library").path("finalized")).add(MAPPER.readTree(MINIMAL_ITEM_V1));
        ((ArrayNode) baseBefore.get("allocated_ids")).add("r01").add("r02");

        ObjectNode prePlannedExec = MAPPER.createObjectNode();
        prePlannedExec.put("execution_id", "r01");
        prePlannedExec.put("root_instance_id", "r01");
        prePlannedExec.put("stage", "s1");
        prePlannedExec.put("entry_type", "def/a/item@1");
        prePlannedExec.put("status", "已就绪");
        prePlannedExec.set("plan", validPlan.deepCopy());

        ObjectNode preCreatedExec = MAPPER.createObjectNode();
        preCreatedExec.put("execution_id", "r02");
        preCreatedExec.put("root_instance_id", "r02");
        preCreatedExec.put("stage", "s1");
        preCreatedExec.put("entry_type", "def/a/item@1");
        preCreatedExec.put("status", "已创建");
        ((ArrayNode) baseBefore.get("executions")).add(prePlannedExec).add(preCreatedExec);

        // ---------- 1. link.prepare_execution（linked: true）基线通过与各处单点篡改 ----------
        ObjectNode prepOk = MAPPER.createObjectNode();
        ObjectNode prepOkInner = prepOk.putObject("ok");
        prepOkInner.put("linked", true);
        ObjectNode prepEx = prepOkInner.putObject("execution");
        prepEx.put("execution_id", "r03");
        prepEx.put("root_instance_id", "r03");
        prepEx.put("stage", "s2");
        prepEx.put("entry_type", "def/a/item@1");
        prepEx.put("status", "已就绪");
        prepOkInner.set("plan", validPlan.deepCopy());

        ObjectNode validAfterPrep = baseBefore.deepCopy();
        ((ArrayNode) validAfterPrep.get("allocated_ids")).add("r03");
        ObjectNode afterEx3 = prepEx.deepCopy();
        afterEx3.set("plan", validPlan.deepCopy());
        ((ArrayNode) validAfterPrep.get("executions")).add(afterEx3);

        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), prepOk, baseBefore, validAfterPrep))
                .isEmpty();

        // 1a. ok 顶层键序打乱 (["execution", "linked", "plan"])
        ObjectNode badPrepTopOrder = prepOk.deepCopy();
        swapFirstTwoKeys((ObjectNode) badPrepTopOrder.get("ok"));
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), badPrepTopOrder, baseBefore, validAfterPrep))
                .isPresent();

        // 1b. ok.execution 误带 "plan"
        ObjectNode badPrepExecHasPlan = prepOk.deepCopy();
        ((ObjectNode) badPrepExecHasPlan.path("ok").path("execution")).set("plan", validPlan.deepCopy());
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), badPrepExecHasPlan, baseBefore, validAfterPrep))
                .isPresent();

        // 1c. ok.plan 内部子对象键序打乱
        ObjectNode badPrepPlanOrder = prepOk.deepCopy();
        swapFirstTwoKeys((ObjectNode) badPrepPlanOrder.path("ok").path("plan").path("static_types").get(0));
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), badPrepPlanOrder, baseBefore, validAfterPrep))
                .isPresent();

        // 1d. 复用已存在标识 r01（违反 G3）
        ObjectNode reusedIdPrep = prepOk.deepCopy();
        ((ObjectNode) reusedIdPrep.path("ok").path("execution")).put("execution_id", "r01").put("root_instance_id", "r01");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), reusedIdPrep, baseBefore, validAfterPrep))
                .isPresent();

        // 1e. after.executions[2] 漏写 plan 或篡改 plan
        ObjectNode missingPlanAfterPrep = validAfterPrep.deepCopy();
        ((ObjectNode) missingPlanAfterPrep.path("executions").get(2)).remove("plan");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), prepOk, baseBefore, missingPlanAfterPrep))
                .isPresent();

        // ---------- 2. link.prepare_execution（linked: false） ----------
        ObjectNode prepFailOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": false,
                    "outcome": "执行未开始",
                    "problems": [
                      {
                        "rule": "L1",
                        "kind": "版本不可用",
                        "at": "def/a/missing@1",
                        "target": "def/a/missing@1",
                        "hand_to": "设计",
                        "outcome": "执行未开始"
                      }
                    ]
                  }
                }
                """);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), prepFailOk, baseBefore, baseBefore.deepCopy()))
                .isEmpty();

        // linked: false 但 after 偷配了标识
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), prepFailOk, baseBefore, validAfterPrep))
                .isPresent();

        // linked: false 但 ok 顶层键序打乱
        ObjectNode badPrepFailOrder = prepFailOk.deepCopy();
        swapFirstTwoKeys((ObjectNode) badPrepFailOrder.get("ok"));
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.PREPARE_EXECUTION, MAPPER.createObjectNode(), badPrepFailOrder, baseBefore, baseBefore.deepCopy()))
                .isPresent();

        // ---------- 3. link.get_plan 基线通过与各处篡改 ----------
        ObjectNode getPlanOk = MAPPER.createObjectNode();
        ObjectNode gpInner = getPlanOk.putObject("ok");
        ObjectNode gpEx = prePlannedExec.deepCopy();
        gpEx.remove("plan");
        gpInner.set("execution", gpEx);
        gpInner.set("plan", validPlan.deepCopy());

        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.GET_PLAN, MAPPER.createObjectNode(), getPlanOk, baseBefore, baseBefore.deepCopy()))
                .isEmpty();

        // 3a. ok 顶层键序打乱 (["plan", "execution"])
        ObjectNode badGetPlanTopOrder = getPlanOk.deepCopy();
        swapFirstTwoKeys((ObjectNode) badGetPlanTopOrder.get("ok"));
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.GET_PLAN, MAPPER.createObjectNode(), badGetPlanTopOrder, baseBefore, baseBefore.deepCopy()))
                .isPresent();

        // 3b. ok.plan 与 before.executions[0].plan 不一致（如 deprecated 被重算改成了 true）
        ObjectNode driftedGetPlan = getPlanOk.deepCopy();
        ((ObjectNode) driftedGetPlan.path("ok").path("plan").path("static_types").get(0)).put("deprecated", true);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.GET_PLAN, MAPPER.createObjectNode(), driftedGetPlan, baseBefore, baseBefore.deepCopy()))
                .isPresent();

        // 3c. get_plan 后状态被改动
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.GET_PLAN, MAPPER.createObjectNode(), getPlanOk, baseBefore, validAfterPrep))
                .isPresent();

        // ---------- 4. link.void_execution 作废带 plan 的执行 r01：保留原 plan（V9） ----------
        ObjectNode voidR01Ok = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "execution": {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/a/item@1",
                      "status": "已结束",
                      "outcome": "已作废",
                      "superseded_by": "r02"
                    }
                  }
                }
                """);
        ObjectNode validAfterVoidR01 = baseBefore.deepCopy();
        ObjectNode voidedR01WithPlan = ((ObjectNode) voidR01Ok.path("ok").path("execution")).deepCopy();
        voidedR01WithPlan.set("plan", validPlan.deepCopy());
        ((ArrayNode) validAfterVoidR01.get("executions")).set(0, voidedR01WithPlan);

        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidR01Ok, baseBefore, validAfterVoidR01))
                .isEmpty();

        // 4a. 作废后丢失了原 plan（违反 V9）
        ObjectNode droppedPlanAfterVoid = validAfterVoidR01.deepCopy();
        ((ObjectNode) droppedPlanAfterVoid.path("executions").get(0)).remove("plan");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidR01Ok, baseBefore, droppedPlanAfterVoid))
                .isPresent();

        // 4b. 作废后篡改了原 plan 内容（违反 V9）
        ObjectNode tamperedPlanAfterVoid = validAfterVoidR01.deepCopy();
        ((ObjectNode) tamperedPlanAfterVoid.path("executions").get(0).path("plan").path("static_types").get(0))
                .put("deprecated", true);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidR01Ok, baseBefore, tamperedPlanAfterVoid))
                .isPresent();
    }

    private static ObjectNode mutate(ObjectNode source, Consumer<ObjectNode> mutator) {
        ObjectNode copy = source.deepCopy();
        mutator.accept(copy);
        return copy;
    }

    private static void swapFirstTwoKeys(ObjectNode obj) {
        List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : obj.properties()) {
            entries.add(Map.entry(e.getKey(), e.getValue().deepCopy()));
        }
        assertThat(entries.size()).isGreaterThanOrEqualTo(2);
        obj.removeAll();
        obj.set(entries.get(1).getKey(), entries.get(1).getValue());
        obj.set(entries.get(0).getKey(), entries.get(0).getValue());
        for (int i = 2; i < entries.size(); i++) {
            obj.set(entries.get(i).getKey(), entries.get(i).getValue());
        }
    }

    private static void insertBeforeKey(ObjectNode obj, String beforeKey, String newKey, JsonNode newVal) {
        List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : obj.properties()) {
            entries.add(Map.entry(e.getKey(), e.getValue().deepCopy()));
        }
        obj.removeAll();
        boolean inserted = false;
        for (Map.Entry<String, JsonNode> e : entries) {
            if (!inserted && beforeKey.equals(e.getKey())) {
                obj.set(newKey, newVal);
                inserted = true;
            }
            obj.set(e.getKey(), e.getValue());
        }
        if (!inserted) {
            obj.set(newKey, newVal);
        }
    }
}
