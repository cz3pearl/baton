package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.DependencyTreeResolver;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.run.BoundParam.ValData;
import me.mzj.baton.lang.run.ExecutionScheduleContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.PlanSnapshotIndex;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.2（子目标 3/4）H2 全量验收用例与第 B 级运行态、句子渲染器、白名单守卫及单点反例矩阵单元测试。
 */
class UnitValueFieldRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SCHEDULE_V1_JSON = """
            {
              "identifier": "def/test/schedule",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "日程记录",
              "sentence": "会议为{event_name}，人数为{headcount}[，备注为{remark} | ，无备注]。",
              "fields": [
                {
                  "identifier": "event_name",
                  "name": "会议名称",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "会议正式名称"
                },
                {
                  "identifier": "headcount",
                  "name": "参会人数",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "参会总人数",
                  "field_checks": [
                    { "scope": "本身", "form": "表达式", "content": "{headcount} 不低于 1" },
                    { "scope": "本身", "form": "自然语言", "content": "{headcount} 与 {event_name} 规模匹配" }
                  ]
                },
                {
                  "identifier": "remark",
                  "name": "备注说明",
                  "quantity": "可选",
                  "type": "def/core/text",
                  "description": "补充说明"
                }
              ]
            }
            """;

    // =========================================================================
    // 1. TC-RUN-VAL 全量 60 条验收用例（30 正例 / 30 反例）+ 规范键序逐字节核对 + 后状态十项强不变量
    // =========================================================================

    @Test
    void tcRunValAll60CasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitValueFieldRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-VAL.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-VAL");
        assertThat(group.cases()).hasSize(60);

        CaseRunner runner = CaseRunner.createDefault();
        int okCount = 0;
        int errorCount = 0;

        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            if (item.expect().has("ok")) {
                okCount++;
            } else {
                errorCount++;
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出 JSON 对象键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(okCount).isEqualTo(30);
        assertThat(errorCount).isEqualTo(30);
    }

    // =========================================================================
    // 2. 顶层非对象与空对象 {} 在空库及预置非空 9 切片库上的 FORMAT_STRUCTURE_INVALID 守恒测试
    // =========================================================================

    @Test
    void topLevelNonObjectInputsAndEmptyObjectPreserveDatabaseStateByteForByte() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        List<JsonNode> nonObjectInputs = List.of(
                NF.nullNode(),
                NF.arrayNode(),
                NF.textNode("not-an-object"),
                NF.numberNode(123),
                NF.booleanNode(true)
        );

        // 2.1 经 UnitCapabilities 验证顶层非对象与 {}、{"state":{}}
        for (JsonNode badInput : nonObjectInputs) {
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.VALUE_FIELD, badInput);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
            JsonNode attached = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(attached).isNotNull();
            assertThat(CanonicalJsonPrinter.printJsonNode(attached.get("before")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));
            assertThat(CanonicalJsonPrinter.printJsonNode(attached.get("after")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(attached.get("before")));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.VALUE_FIELD)
                    .verify(badInput, resp, ctx.attachments())).isEmpty();
        }

        CallContext emptyObjCtx = registry.newCallContext();
        JsonNode emptyObjResp = emptyObjCtx.call(UnitCapabilities.VALUE_FIELD, NF.objectNode());
        assertThat(emptyObjResp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.VALUE_FIELD)
                .verify(NF.objectNode(), emptyObjResp, emptyObjCtx.attachments())).isEmpty();

        ObjectNode onlyEmptyState = NF.objectNode();
        onlyEmptyState.set("state", NF.objectNode());
        CallContext stateOnlyCtx = registry.newCallContext();
        JsonNode stateOnlyResp = stateOnlyCtx.call(UnitCapabilities.VALUE_FIELD, onlyEmptyState);
        assertThat(stateOnlyResp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_KEY_MISSING\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.VALUE_FIELD)
                .verify(onlyEmptyState, stateOnlyResp, stateOnlyCtx.attachments())).isEmpty();

        // 2.2 在已预置非空 9 切片的 H2 数据库上直接调用 UnitRuntimeService.valueFieldFromJson，核对字节级零副作用
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            UnitStateSeeder.seed(ds, buildRichValidLevelBState(), true, UnitCapabilities.VALUE_FIELD);
            ObjectNode before = UnitStateExporter.read(ds);
            String beforeText = CanonicalJsonPrinter.printJsonNode(before);

            UnitRuntimeService service = new UnitRuntimeService(ds);
            for (JsonNode bad : List.of(
                    NF.nullNode(),
                    NF.arrayNode(),
                    NF.textNode("str"),
                    NF.numberNode(123),
                    NF.booleanNode(true),
                    NF.objectNode()
            )) {
                assertThatThrownBy(() -> service.valueFieldFromJson(bad, false))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.FORMAT_STRUCTURE_INVALID));
                ObjectNode after = UnitStateExporter.read(ds);
                assertThat(CanonicalJsonPrinter.printJsonNode(after)).isEqualTo(beforeText);
            }
        }
    }

    // =========================================================================
    // 3. 省略 plan 即时推导执行计划正向测试 + InstanceSentenceRenderer 全覆盖单测
    // =========================================================================

    @Test
    void derivesExecutionPlanOnTheFlyWhenStoredPlanOmittedAndExecutesValueFieldCleanly() throws Exception {
        JsonNode req = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      {
                        "execution_id": "r01",
                        "stage": "s1",
                        "entry_type": "def/test/schedule@1",
                        "status": "执行中"
                      }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "架构评审会参会总人数为12人，会议规模合理。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/test/schedule@1",
                        "status": "处理中",
                        "voided": false,
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "event_name",
                            "quantity": "必填",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "架构评审会",
                              "source": { "kind": "原文", "materials": ["src/d1/1~5"] },
                              "status": "已确认"
                            }
                          },
                          { "field": "headcount", "quantity": "必填", "status": "待处理" },
                          { "field": "remark", "quantity": "可选", "status": "待处理" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "headcount",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "参会人数" },
                        "reply_json": { "found": true, "value": "12", "quote": "总人数为12人" }
                      },
                      {
                        "call_kind": "字段校验（自然语言）",
                        "match": { "field_name": "参会人数" },
                        "reply_json": {
                          "conclusion": "是",
                          "evidence_quotes": ["会议规模合理"],
                          "reason": "12人规模与架构评审会匹配"
                        }
                      }
                    ]
                  }
                }
                """.formatted(SCHEDULE_V1_JSON));

        CapabilityRegistry registry = DefaultCapabilities.registry();
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.VALUE_FIELD, req);
        assertThat(resp.has("ok")).isTrue();
        assertThat(resp.path("ok").path("instance").path("status").asText()).isEqualTo("处理中");
        JsonNode headcountField = resp.path("ok").path("instance").path("fields").get(1);
        assertThat(headcountField.path("status").asText()).isEqualTo("已确认");
        assertThat(headcountField.path("result").path("value").asText()).isEqualTo("12");
        assertThat(resp.path("ok").path("deferred_checks")).isEmpty();
        assertThat(resp.path("ok").path("problems")).isEmpty();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.VALUE_FIELD)
                .verify(req, resp, ctx.attachments())).isEmpty();
    }

    @Test
    void instanceSentenceRendererCoversStaticCompositesSevenR6BuiltinsReferencesAndInlineComposites()
            throws Exception {
        // 3.1 句末单点号剥离规则：剥离 8 种句末点号中的 1 个，保留配对 ） 与 ”
        for (String punct : List.of("。", "！", "？", "；", ".", "!", "?", ";")) {
            assertThat(InstanceSentenceRenderer.stripOneTrailingSentencePunct("子句内容" + punct))
                    .isEqualTo("子句内容");
        }
        assertThat(InstanceSentenceRenderer.stripOneTrailingSentencePunct("说明（重要）"))
                .isEqualTo("说明（重要）");
        assertThat(InstanceSentenceRenderer.stripOneTrailingSentencePunct("代号“天枢”"))
                .isEqualTo("代号“天枢”");
        assertThat(InstanceSentenceRenderer.stripOneTrailingSentencePunct("双点号。。"))
                .isEqualTo("双点号。");

        // 3.2 在沙盒库中预置静态复合树（含可选片段、子复合、引用复合项/字面量项）及全部 7 个 R6 内置复合实例与动态值类型定义
        JsonNode state = MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/render/member",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "成员",
                      "sentence": "成员{mname}（角色{role}）。",
                      "fields": [
                        { "identifier": "mname", "name": "姓名", "quantity": "必填", "type": "def/core/text", "description": "成员姓名" },
                        { "identifier": "role", "name": "角色", "quantity": "必填", "type": "def/core/text", "description": "成员角色" }
                      ]
                    },
                    {
                      "identifier": "def/render/host",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "项目组",
                      "sentence": "项目{title}，成员有{members}，组长是{leader}，主联络{picked}[，标签：{tags} | ，无标签]，自定义类型（{custom_vtd}），衍生类型（{derived_vtd}），动态复合（{custom_ctd}）。",
                      "fields": [
                        { "identifier": "title", "name": "项目名", "quantity": "必填", "type": "def/core/text", "description": "项目名" },
                        { "identifier": "members", "name": "成员表", "quantity": "列表", "type": "def/render/member@1", "list_spec": { "min_items": 1 } },
                        { "identifier": "leader", "name": "组长", "quantity": "必填", "type": "def/render/member@1" },
                        { "identifier": "picked", "name": "主联络", "quantity": "必填", "ref_target": "members", "description": "从成员表选择" },
                        { "identifier": "tags", "name": "标签", "quantity": "列表", "type": "def/core/text", "description": "标签列表", "list_spec": { "min_items": 0 } },
                        { "identifier": "custom_vtd", "name": "自定义值定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "自定义值定义说明" },
                        { "identifier": "derived_vtd", "name": "衍生值定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "衍生值定义说明" },
                        { "identifier": "custom_ctd", "name": "自定义复合定义", "quantity": "必填", "type": "def/core/composite_type_def", "description": "自定义复合定义说明" }
                      ]
                    }
                  ],
                  "allocated_ids": [
                    "r01", "r02", "r03", "r04", "r05", "r06", "r07",
                    "r08", "r09", "r10", "r11", "r12", "r13", "r14"
                  ],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/render/host@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "天枢项目组长林晓峰架构师，评分等级高、中、低，范围1至100。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/render/host@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "title", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "天枢", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        {
                          "field": "members", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r02", "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~12"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "leader", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/5~12"] }, "status": "已确认" }
                        },
                        {
                          "field": "picked", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "引用", "ref_target_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/5~12"] }, "status": "已确认" }
                        },
                        { "field": "tags", "quantity": "列表", "status": "已确认", "items": [] },
                        {
                          "field": "custom_vtd", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "定义数据", "child_instance_id": "r04", "source": { "kind": "定义", "materials": ["src/d1/14~22"] }, "status": "已确认" }
                        },
                        {
                          "field": "derived_vtd", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "定义数据", "child_instance_id": "r06", "source": { "kind": "定义", "materials": ["src/d1/24~30"] }, "status": "已确认" }
                        },
                        {
                          "field": "custom_ctd", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "定义数据", "child_instance_id": "r08", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02", "execution_id": "r01", "type": "def/render/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~12", "source": "上层传下" }],
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "林晓峰", "source": { "kind": "原文", "materials": ["src/d1/7~9"] }, "status": "已确认" } },
                        { "field": "role", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "架构师", "source": { "kind": "原文", "materials": ["src/d1/10~12"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r03", "execution_id": "r01", "type": "def/render/member@1",
                      "parent_instance_id": "r01", "parent_field": "leader",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/5~12", "source": "上层传下" }],
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "林晓峰", "source": { "kind": "原文", "materials": ["src/d1/7~9"] }, "status": "已确认" } },
                        { "field": "role", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "总负责人", "source": { "kind": "原文", "materials": ["src/d1/5~6"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r04", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "custom_vtd",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/14~22", "source": "上层传下" }],
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/14~17"] }, "status": "已确认" } },
                        {
                          "field": "options", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r05", "value_kind": "字面量", "value": "高", "source": { "kind": "定义", "materials": ["src/d1/18~18"] }, "status": "已确认" },
                            { "item_seq": 2, "item_id": "r07", "value_kind": "字面量", "value": "中", "source": { "kind": "定义", "materials": ["src/d1/20~20"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "是", "source": { "kind": "定义", "materials": ["src/d1/14~17"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r06", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "derived_vtd",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/24~30", "source": "上层传下" }],
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{custom_vtd}", "source": { "kind": "定义", "materials": ["src/d1/24~30"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/24~30"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r08", "execution_id": "r01", "type": "def/core/composite_type_def",
                      "parent_instance_id": "r01", "parent_field": "custom_ctd",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~10", "source": "上层传下" }],
                      "fields": [
                        { "field": "readable_name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "扩展项", "source": { "kind": "定义", "materials": ["src/d1/1~6"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "动态扩展条目", "source": { "kind": "定义", "materials": ["src/d1/1~6"] }, "status": "已确认" } },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "params", "quantity": "列表", "status": "已确认", "items": [
                          { "item_seq": 1, "item_id": "r09", "value_kind": "下层实例", "child_instance_id": "r09", "source": { "kind": "定义", "materials": ["src/d1/1~6"] }, "status": "已确认" }
                        ] },
                        { "field": "sentence", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "扩展{ext_code}。", "source": { "kind": "定义", "materials": ["src/d1/1~6"] }, "status": "已确认" } },
                        { "field": "fields", "quantity": "列表", "status": "已确认", "items": [
                          { "item_seq": 1, "item_id": "r10", "value_kind": "下层实例", "child_instance_id": "r10", "source": { "kind": "定义", "materials": ["src/d1/1~6"] }, "status": "已确认" }
                        ] },
                        { "field": "type_checks", "quantity": "列表", "status": "已确认", "items": [
                          { "item_seq": 1, "item_id": "r13", "value_kind": "下层实例", "child_instance_id": "r13", "source": { "kind": "定义", "materials": ["src/d1/1~6"] }, "status": "已确认" }
                        ] }
                      ]
                    },
                    {
                      "instance_id": "r09", "execution_id": "r01", "type": "def/core/param",
                      "parent_instance_id": "r08", "parent_field": "params", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~6", "source": "上层传下" }],
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_ctx", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "上下文", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "必填", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r10", "execution_id": "r01", "type": "def/core/field",
                      "parent_instance_id": "r08", "parent_field": "fields", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~6", "source": "上层传下" }],
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "ext_code", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "扩展编码", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "列表", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "list_spec", "quantity": "可选", "status": "已确认", "result": { "value_kind": "下层实例", "child_instance_id": "r11", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "ref_target", "quantity": "可选", "status": "已确认" },
                        { "field": "arguments", "quantity": "列表", "status": "已确认", "items": [
                          { "item_seq": 1, "item_id": "r12", "value_kind": "下层实例", "child_instance_id": "r12", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" }
                        ] },
                        { "field": "description", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "编码说明", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "field_checks", "quantity": "列表", "status": "已确认", "items": [] }
                      ]
                    },
                    {
                      "instance_id": "r11", "execution_id": "r01", "type": "def/core/list_spec",
                      "parent_instance_id": "r10", "parent_field": "list_spec",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~6", "source": "上层传下" }],
                      "fields": [
                        { "field": "min_items", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "1", "source": { "kind": "定义", "materials": ["src/d1/1~1"] }, "status": "已确认" } },
                        { "field": "max_items", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "5", "source": { "kind": "定义", "materials": ["src/d1/1~1"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r12", "execution_id": "r01", "type": "def/core/argument",
                      "parent_instance_id": "r10", "parent_field": "arguments", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~6", "source": "上层传下" }],
                      "fields": [
                        { "field": "param", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_ctx", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "value", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{$p_ctx}", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r13", "execution_id": "r01", "type": "def/core/check",
                      "parent_instance_id": "r08", "parent_field": "type_checks", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1/1~6", "source": "上层传下" }],
                      "fields": [
                        { "field": "scope", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "整体", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "form", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "自然语言", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } },
                        { "field": "content", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "整体语义自洽", "source": { "kind": "定义", "materials": ["src/d1/1~3"] }, "status": "已确认" } }
                      ]
                    }
                  ]
                }
                """);

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            UnitStateSeeder.seed(ds, state, true, UnitCapabilities.VALUE_FIELD);

            JdbcTransactions.read(ds, conn -> {
                ExecutionMetadataRow meta = LinkRuntimeService.queryExecutionMetadataByIdent(conn, "r01").orElseThrow();
                LinkCheckResult linkRes = DependencyTreeResolver.resolveAndCheck(
                        me.mzj.baton.lang.db.JdbcTypeCatalog.onConnection(conn).withoutDrafts(),
                        LinkRuntimeService.parseVersionedStaticEntryType(meta.record().entryType())
                );
                PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(ExecutionPlanBuilder.build(linkRes));
                ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                        conn,
                        LinkRuntimeService.findExecutionRowIdByIdent(conn, "r01"),
                        meta.record(),
                        planIndex,
                        new SrcRuntimeService(ds),
                        new InstRuntimeService(ds),
                        new ProbRuntimeService(ds)
                );

                // 静态复合根实例（含嵌入子实例去单句末点号但保留右括号、引用复合列表项、空列表可选片段、value_type_def 递归、composite_type_def）
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r01"))
                        .isEqualTo("项目天枢，成员有成员林晓峰（角色架构师），组长是成员林晓峰（角色总负责人），主联络成员林晓峰（角色架构师），无标签，自定义类型（高、中（有序）），衍生类型（高、中（有序）），动态复合（动态扩展条目）。");

                // 7 个 R6 内置定义复合类型逐一核对
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r04"))
                        .isEqualTo("高、中（有序）");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r06"))
                        .isEqualTo("高、中（有序）");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r08"))
                        .isEqualTo("动态扩展条目");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r09"))
                        .isNotBlank().contains("上下文").contains("p_ctx");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r10"))
                        .isNotBlank().contains("扩展编码").contains("ext_code");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r11"))
                        .isNotBlank().contains("1").contains("5");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r12"))
                        .isNotBlank().contains("p_ctx");
                assertThat(InstanceSentenceRenderer.renderCompositeInstance(ctx, "r13"))
                        .isNotBlank().contains("整体语义自洽");

                // 内联复合参数值 InlineCompVal 顶层渲染（保留句末标点）
                Map<String, ValData> inlineFields = new LinkedHashMap<>();
                inlineFields.put("mname", new ValData.LiteralVal("def/core/text", "陈雨桐"));
                inlineFields.put("role", new ValData.LiteralVal("def/core/text", "评审委员"));
                ValData.InlineCompVal inlineMember = new ValData.InlineCompVal("def/render/member@1", inlineFields);
                assertThat(InstanceSentenceRenderer.renderInlineComposite(ctx, inlineMember))
                        .isEqualTo("成员陈雨桐（角色评审委员）。");
                return null;
            });
        }
    }

    // =========================================================================
    // 4. UnitStateSeeder 单点违规反例矩阵与原子回滚零残留核对
    // =========================================================================

    private record BadStateCase(String label, Supplier<JsonNode> stateSupplier) {
    }

    @Test
    void unitStateSeederRejectsSinglePointInvalidStatesAndRollsBackAtomically() throws Exception {
        ObjectNode baseState = buildRichValidLevelBState();

        List<BadStateCase> badCases = List.of(
                new BadStateCase("01-state-is-null", NF::nullNode),
                new BadStateCase("02-state-is-array", NF::arrayNode),
                new BadStateCase("03-11th-unknown-key-unassigned", () -> {
                    ObjectNode s = baseState.deepCopy();
                    s.putArray("unassigned");
                    return s;
                }),
                new BadStateCase("04-created-execution-has-instance", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ((ObjectNode) s.path("executions").get(0)).put("status", "已创建");
                    return s;
                }),
                new BadStateCase("05-planned-execution-has-instance", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ((ObjectNode) s.path("executions").get(0)).put("status", "已就绪");
                    return s;
                }),
                new BadStateCase("06-ai-cache-select-selected-out-of-options", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ArrayNode caches = (ArrayNode) s.get("ai_cache");
                    caches.add(parseJson("""
                            {
                              "call_kind": "选择",
                              "input": {
                                "materials": ["评审等级为甲"],
                                "field": { "name": "等级", "description": "等级说明" },
                                "options": ["甲", "乙"]
                              },
                              "output": { "found": true, "selected": "丙", "quote": "甲" }
                            }
                            """));
                    return s;
                }),
                new BadStateCase("07-ai-cache-nl-scope-current-mismatch", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ArrayNode caches = (ArrayNode) s.get("ai_cache");
                    caches.add(parseJson("""
                            {
                              "call_kind": "字段校验（自然语言）",
                              "input": {
                                "field": { "name": "备注", "description": "说明" },
                                "scope": "整体",
                                "check_text": "整体一致",
                                "current": { "value": "甲", "quote": "甲" },
                                "bindings": []
                              },
                              "output": { "conclusion": "是", "evidence_quotes": [], "reason": "一致" }
                            }
                            """));
                    return s;
                }),
                new BadStateCase("08-ai-call-logs-dangling-execution-id", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ArrayNode logs = (ArrayNode) s.get("ai_call_logs");
                    ObjectNode badLog = ((ObjectNode) logs.get(0)).deepCopy();
                    badLog.put("execution_id", "r99");
                    logs.add(badLog);
                    return s;
                }),
                new BadStateCase("09-ai-call-logs-stage-mismatch", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ArrayNode logs = (ArrayNode) s.get("ai_call_logs");
                    ObjectNode badLog = ((ObjectNode) logs.get(0)).deepCopy();
                    badLog.put("instance_position", "inst/s9[r01]/event_name");
                    logs.add(badLog);
                    return s;
                }),
                new BadStateCase("10-model-id-exceeds-128-column-width", () -> {
                    ObjectNode s = baseState.deepCopy();
                    ((ObjectNode) s.path("model_instances").get(0)).put("model_id", "m".repeat(129));
                    return s;
                })
        );

        CapabilityRegistry registry = DefaultCapabilities.registry();
        for (BadStateCase item : badCases) {
            JsonNode badState = item.stateSupplier().get();
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                assertThatThrownBy(() -> UnitStateSeeder.seed(ds, badState, true, UnitCapabilities.VALUE_FIELD))
                        .as("反例 [" + item.label() + "] 必须抛 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);

                // 验证整库原子回滚：等于 emptyState() 且 14 个内置类型完整保留
                ObjectNode afterRollback = UnitStateExporter.read(ds);
                assertThat(CanonicalJsonPrinter.printJsonNode(afterRollback))
                        .as("反例 [" + item.label() + "] 回滚后运行态必须与 emptyState 完全一致")
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));

                long builtinCount = JdbcTransactions.read(ds, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT COUNT(*) FROM type_version WHERE status = 'BUILTIN'");
                         ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        return rs.getLong(1);
                    }
                });
                int expectedBuiltinTotal = BuiltinTypes.packageDef().valueTypes().size()
                        + BuiltinTypes.packageDef().types().size();
                assertThat(builtinCount).isEqualTo(expectedBuiltinTotal);
            }

            // 经验证台 UnitCapabilities 调用必须统一转抛 CapabilityInputException
            ObjectNode req = NF.objectNode();
            req.set("state", badState);
            req.put("instance_id", "r01");
            req.put("field", "remark");
            req.set("fake_ai", parseJson("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}"));
            assertThatThrownBy(() -> registry.newCallContext().call(UnitCapabilities.VALUE_FIELD, req))
                    .as("反例 [" + item.label() + "] 经 unit.value_field 必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class)
                    .hasCauseInstanceOf(StateRejectedException.class);
        }
    }

    // =========================================================================
    // 5. UnitStateExpectation 16 组单点篡改反例矩阵
    // =========================================================================

    private record CapturedUnitRun(
            JsonNode input,
            JsonNode response,
            ObjectNode before,
            ObjectNode after
    ) {
        Optional<RunStateExpectation.Mismatch> verifyBaseline() {
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, input, response, before, after);
        }
    }

    private record TamperCheck(String label, Supplier<Optional<String>> verifier) {
    }

    @Test
    void unitStateExpectationDetectsAll16SinglePointPostStateAndKeyOrderTamperings() throws Exception {
        // 基线 1：首轮校验不通过记 p1 -> 重试通过且带 1 条 deferred_checks，且存在已完成兄弟实例 r02
        CapturedUnitRun okRun = captureUnitRun("""
                {
                  "state": %s,
                  "instance_id": "r01",
                  "field": "headcount",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "参会人数", "is_retry": false },
                        "reply_json": { "found": true, "value": "12人", "quote": "12人" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "参会人数", "is_retry": true },
                        "reply_json": { "found": true, "value": "12", "quote": "12" }
                      }
                    ]
                  }
                }
                """.formatted(buildRichValidLevelBState().toString()));
        assertThat(okRun.verifyBaseline()).isEmpty();
        assertThat(okRun.response().path("ok").path("deferred_checks")).hasSize(1);
        assertThat(okRun.response().path("ok").path("problems")).hasSize(1);

        // 基线 2：前置报错 FIELD_NOT_PENDING（after == before）
        CapturedUnitRun precheckErrRun = captureUnitRun("""
                {
                  "state": %s,
                  "instance_id": "r01",
                  "field": "remark",
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """.formatted(buildRichValidLevelBState().toString()));
        assertThat(precheckErrRun.verifyBaseline()).isEmpty();
        assertThat(precheckErrRun.response()).isEqualTo(parseJson("{\"error\":\"FIELD_NOT_PENDING\"}"));

        List<TamperCheck> checks = new ArrayList<>();

        checks.add(new TamperCheck("01-tamper-library", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ((ArrayNode) after.path("library").path("designs"))
                    .addObject().put("name", "幽灵设计").put("status", "进行中");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("02-tamper-model-instances", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ((ObjectNode) after.path("model_instances").get(0)).put("enabled", false);
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("03-tamper-executions", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ((ObjectNode) after.path("executions").get(0)).put("status", "已结束");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("04-tamper-material-docs", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ((ObjectNode) after.path("material_docs").get(0)).put("content", "被篡改的素材");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("05-tamper-allocated-ids-duplicate", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ((ArrayNode) after.get("allocated_ids")).add("r01");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("06-tamper-existing-problem-immutable-attr", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ((ObjectNode) after.path("problems").get(0)).put("position", "inst/s1[r01]/event_name");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("07-non-ai-error-residual-call-log", () -> {
            ObjectNode after = precheckErrRun.after().deepCopy();
            ((ArrayNode) after.get("ai_call_logs"))
                    .add(okRun.after().path("ai_call_logs").get(1).deepCopy());
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, precheckErrRun.input(), precheckErrRun.response(), precheckErrRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("08-cache-miss-success-missing-ai-cache", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ArrayNode caches = (ArrayNode) after.get("ai_cache");
            caches.remove(caches.size() - 1);
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("09-orphan-ai-cache-without-success-log", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ArrayNode caches = (ArrayNode) after.get("ai_cache");
            ObjectNode orphan = caches.get(0).deepCopy();
            orphan.put("fingerprint", "f".repeat(64));
            caches.add(orphan);
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("10-tamper-completed-sibling-g4", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ObjectNode completedSibling = (ObjectNode) after.path("instances").get(1);
            ((ObjectNode) completedSibling.path("fields").get(0).path("result")).put("value", "篡改已完成实例");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), okRun.response(), okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("11-newly-completed-target-instance-invariant-7", () -> {
            ObjectNode after = okRun.after().deepCopy();
            ObjectNode resp = okRun.response().deepCopy();
            ((ObjectNode) after.path("instances").get(0)).put("status", "已完成");
            ((ObjectNode) resp.path("ok").path("instance")).put("status", "已完成");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), resp, okRun.before(), after)
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("12-ok-instance-mismatch-with-after", () -> {
            ObjectNode resp = okRun.response().deepCopy();
            ((ObjectNode) resp.path("ok").path("instance").path("fields").get(1).path("result"))
                    .put("value", "999");
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), resp, okRun.before(), okRun.after())
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("13-ok-problems-mismatch-with-new-slice", () -> {
            ObjectNode resp = okRun.response().deepCopy();
            ((ArrayNode) resp.path("ok").get("problems")).removeAll();
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), resp, okRun.before(), okRun.after())
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("14-ok-top-keys-scrambled", () -> {
            JsonNode origOk = okRun.response().get("ok");
            ObjectNode badOk = NF.objectNode();
            badOk.set("problems", origOk.get("problems").deepCopy());
            badOk.set("instance", origOk.get("instance").deepCopy());
            badOk.set("deferred_checks", origOk.get("deferred_checks").deepCopy());
            ObjectNode badResp = NF.objectNode();
            badResp.set("ok", badOk);
            assertThat(JsonResultComparator.equalsStrict(okRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), badResp, okRun.before(), okRun.after())
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("15-deferred-checks-item-keys-scrambled", () -> {
            ObjectNode badResp = okRun.response().deepCopy();
            JsonNode origDc = badResp.path("ok").path("deferred_checks").get(0);
            ObjectNode scrambledDc = NF.objectNode();
            scrambledDc.put("form", origDc.get("form").asText());
            scrambledDc.put("at", origDc.get("at").asText());
            scrambledDc.put("scope", origDc.get("scope").asText());
            scrambledDc.put("reason", origDc.get("reason").asText());
            ((ArrayNode) badResp.path("ok").get("deferred_checks")).set(0, scrambledDc);
            assertThat(JsonResultComparator.equalsStrict(okRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(UnitCapabilities.VALUE_FIELD, okRun.input(), badResp, okRun.before(), okRun.after())
                    .map(RunStateExpectation.Mismatch::summary);
        }));

        checks.add(new TamperCheck("16-missing-unit-state-attachment", () ->
                UnitStateExpectation.forCapability(UnitCapabilities.VALUE_FIELD)
                        .verify(okRun.input(), okRun.response(), Map.of())
                        .map(PostStateVerifier.PostStateMismatch::summary)
        ));

        assertThat(checks).hasSize(16);
        for (TamperCheck check : checks) {
            Optional<String> detected = check.verifier().get();
            assertThat(detected)
                    .as("单点篡改 [" + check.label() + "] 必须被 UnitStateExpectation 精准拦截")
                    .isPresent();
            assertThat(detected.get()).isNotBlank();
        }
    }

    // =========================================================================
    // 6. UnitErrorCode 能力级错误码白名单守卫单测（unit.value_field 20 项 / unit.composite_field 21 项）
    // =========================================================================

    @Test
    void unitErrorCodeWhitelistContainsExact20CodesAndRejectsUnlistedOrNull() {
        assertThat(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_VALUE_FIELD))
                .hasSize(20)
                .doesNotContain(
                        UnitErrorCode.DEPENDENCY_NOT_READY,
                        UnitErrorCode.CHECK_NOT_DECLARED,
                        UnitErrorCode.PROBLEM_ID_INVALID,
                        UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                        UnitErrorCode.PROBLEM_NOT_FOUND
                )
                .containsExactlyInAnyOrder(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        UnitErrorCode.FORMAT_KEY_UNKNOWN,
                        UnitErrorCode.FORMAT_KEY_MISSING,
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        UnitErrorCode.INSTANCE_ID_INVALID,
                        UnitErrorCode.IDENTIFIER_INVALID,
                        UnitErrorCode.PARAM_BINDING_INVALID,
                        UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                        UnitErrorCode.INSTANCE_NOT_FOUND,
                        UnitErrorCode.INSTANCE_IMMUTABLE,
                        UnitErrorCode.FIELD_NOT_DECLARED,
                        UnitErrorCode.FIELD_KIND_MISMATCH,
                        UnitErrorCode.FIELD_NOT_PENDING,
                        UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                        UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        UnitErrorCode.MODEL_INSTANCE_DISABLED,
                        UnitErrorCode.FAKE_AI_NO_MATCH,
                        UnitErrorCode.AI_INVOCATION_FAILED,
                        UnitErrorCode.AI_OUTPUT_INVALID,
                        UnitErrorCode.STORAGE_CONFLICT
                );
        assertThat(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_COMPOSITE_FIELD))
                .hasSize(21)
                .doesNotContain(
                        UnitErrorCode.CHECK_NOT_DECLARED,
                        UnitErrorCode.PROBLEM_ID_INVALID,
                        UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                        UnitErrorCode.PROBLEM_NOT_FOUND
                )
                .contains(UnitErrorCode.DEPENDENCY_NOT_READY)
                .containsAll(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_VALUE_FIELD));
        assertThat(UnitErrorCode.INVOCATION_AI_ERRORS)
                .containsExactlyInAnyOrder(
                        UnitErrorCode.FAKE_AI_NO_MATCH,
                        UnitErrorCode.AI_INVOCATION_FAILED,
                        UnitErrorCode.AI_OUTPUT_INVALID
                );

        for (UnitErrorCode code : UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_VALUE_FIELD)) {
            assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_VALUE_FIELD, code)).isEqualTo(code);
        }
        for (UnitErrorCode forbidden : List.of(
                UnitErrorCode.DEPENDENCY_NOT_READY,
                UnitErrorCode.CHECK_NOT_DECLARED,
                UnitErrorCode.PROBLEM_ID_INVALID,
                UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                UnitErrorCode.PROBLEM_NOT_FOUND
        )) {
            assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_VALUE_FIELD, forbidden))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_VALUE_FIELD, null))
                .isInstanceOf(IllegalStateException.class);

        for (UnitErrorCode code : UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_COMPOSITE_FIELD)) {
            assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_COMPOSITE_FIELD, code)).isEqualTo(code);
        }
        for (UnitErrorCode forbidden : List.of(
                UnitErrorCode.CHECK_NOT_DECLARED,
                UnitErrorCode.PROBLEM_ID_INVALID,
                UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                UnitErrorCode.PROBLEM_NOT_FOUND
        )) {
            assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_COMPOSITE_FIELD, forbidden))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_COMPOSITE_FIELD, null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> UnitErrorCode.allowedForCapability("unit.unknown"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UnitException.invocationAiAbort(UnitErrorCode.STORAGE_CONFLICT, "不允许"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // =========================================================================
    // 内部测试辅助
    // =========================================================================

    private static CapturedUnitRun captureUnitRun(String requestJson) throws Exception {
        JsonNode req = MAPPER.readTree(requestJson);
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.VALUE_FIELD, req);
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        return new CapturedUnitRun(
                req,
                resp,
                (ObjectNode) states.get("before"),
                (ObjectNode) states.get("after")
        );
    }

    private static ObjectNode buildRichValidLevelBState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "designs": [
                    { "name": "草稿设计A", "status": "进行中" }
                  ],
                  "allocated_ids": ["r01", "r02"],
                  "executions": [
                    {
                      "execution_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/test/schedule@1",
                      "status": "执行中"
                    },
                    {
                      "execution_id": "r02",
                      "stage": "s1",
                      "entry_type": "def/test/schedule@1",
                      "status": "执行中"
                    }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "架构评审会参会总人数为12人，全员准时签到。"
                    },
                    {
                      "execution_id": "r02",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "历史复盘会参会总人数为8人。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/test/schedule@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "event_name", "quantity": "必填", "status": "待处理" },
                        { "field": "headcount", "quantity": "必填", "status": "待处理" },
                        {
                          "field": "remark",
                          "quantity": "可选",
                          "status": "待引导"
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r02",
                      "type": "def/test/schedule@1",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "event_name", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "历史复盘会", "source": { "kind": "原文", "materials": ["src/d1/1~5"] }, "status": "已确认" }
                        },
                        {
                          "field": "headcount", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "8", "source": { "kind": "原文", "materials": ["src/d1/12~12"] }, "status": "已确认" }
                        },
                        { "field": "remark", "quantity": "可选", "status": "已确认" }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "不清楚",
                      "position": "inst/s1[r01]/remark",
                      "found_at": { "kind": "核验", "name": "类型检查" },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "类型不符",
                        "evidence": ["src/d1/1~5"],
                        "reason": "既有备注存在双引号需用户确认"
                      },
                      "steps": [
                        { "step_no": 1, "action": "交给用户", "result": "转交用户引导" }
                      ],
                      "hand_to": "用户"
                    }
                  ],
                  "model_instances": [
                    {
                      "instance_key": "inst-solo",
                      "name": "测试单模型",
                      "provider_key": "prov-solo",
                      "provider_type": "openai",
                      "provider_enabled": true,
                      "model_id": "gpt-4o-mini",
                      "enabled": true,
                      "is_default": true
                    }
                  ],
                  "ai_cache": [
                    {
                      "call_kind": "抽取",
                      "input": {
                        "materials": ["历史复盘会参会总人数为8人。"],
                        "field": {
                          "name": "会议名称",
                          "description": "会议正式名称",
                          "type": { "base": "def/core/text" }
                        },
                        "params": [],
                        "prior_fields": []
                      },
                      "output": {
                        "found": true,
                        "value": "历史复盘会",
                        "quote": "历史复盘会"
                      }
                    }
                  ],
                  "ai_call_logs": [
                    {
                      "instance_key": "fake-default",
                      "provider_type": "fake-ai",
                      "model_id": "fake-script",
                      "call_kind": "抽取",
                      "prompt_version": "v1",
                      "fingerprint": "%s",
                      "cache_hit": false,
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/event_name",
                      "status": "SUCCESS",
                      "prompt": "[baton-prompt/v1] 抽取\\n{}",
                      "reply": "{\\"found\\":true,\\"value\\":\\"历史复盘会\\",\\"quote\\":\\"历史复盘会\\"}"
                    }
                  ]
                }
                """.formatted(
                SCHEDULE_V1_JSON,
                computeExtractFingerprint(
                        "历史复盘会参会总人数为8人。",
                        "会议名称",
                        "会议正式名称",
                        "def/core/text"
                )
        ));
    }

    private static String computeExtractFingerprint(
            String material,
            String fieldName,
            String fieldDesc,
            String baseType
    ) throws Exception {
        JsonNode raw = MAPPER.readTree("""
                {
                  "materials": ["%s"],
                  "field": {
                    "name": "%s",
                    "description": "%s",
                    "type": { "base": "%s" }
                  },
                  "params": [],
                  "prior_fields": []
                }
                """.formatted(material, fieldName, fieldDesc, baseType));
        JsonNode canon = me.mzj.baton.lang.ai.ExtractCallContract.INSTANCE.validateAndCanonicalizeInput(raw);
        JsonNode stripped = me.mzj.baton.lang.ai.ExtractCallContract.INSTANCE.stripInstanceIdsForFingerprint(canon);
        return me.mzj.baton.lang.ai.AiCacheFingerprints.computeFingerprint(
                me.mzj.baton.lang.ai.AiCallKind.EXTRACT,
                "v1",
                "fake-default",
                stripped
        );
    }

    private static JsonNode parseJson(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception ex) {
            throw new IllegalStateException("解析测试 JSON 失败", ex);
        }
    }
}
