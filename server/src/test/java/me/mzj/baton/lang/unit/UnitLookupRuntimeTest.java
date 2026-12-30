package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCacheFingerprints;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.InferCallContract;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.ReconStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExpectation.Mismatch;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 6.1（子目标 3/4）H2 单元测试集与单点篡改负向反例矩阵（获批方案第五章第 2 节）：
 * <ol>
 *   <li>{@code TC-RUN-LOOKUP} 全量 58 条用例经 {@link CaseRunner#createDefault()} 跑通并用
 *       {@link CanonicalJsonPrinter#printJsonNode} 核对逐字节规范键序一致；</li>
 *   <li>顶层非对象与空对象在空库及非空预置库上的前后状态逐字节守恒；</li>
 *   <li>非根子实例省略 {@code params} 多层自动推导与回退边界、{@code R6} 内置复合实例报
 *       {@code FORMAT_VALUE_INVALID}、相对时间即时校验无法比较在 Step 1 首轮与 Step 3 推断核验后均免重试直交用户、
 *       根实例显式传入 {@code BoundParam}（按引用列表 {@code ref_list}、{@code InstCompVal}、{@code CompListVal}）
 *       时 {@code basis_positions} 直接追溯；</li>
 *   <li>{@link UnitStateExpectation}（{@code unit.lookup}）与 {@link ReconStateExpectation} 单点篡改负向反例矩阵。</li>
 * </ol>
 */
class UnitLookupRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static Map<String, CaseGroupFile.CaseItem> loadTcRunLookupCasesById() throws Exception {
        try (InputStream in = UnitLookupRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-LOOKUP.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            assertThat(group.group()).isEqualTo("TC-RUN-LOOKUP");
            Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
            for (CaseGroupFile.CaseItem item : group.cases()) {
                byId.put(item.id(), item);
            }
            return byId;
        }
    }

    // =========================================================================
    // 1. TC-RUN-LOOKUP 全量 58 条用例（28 正例 / 30 反例）逐字节规范键序与后状态不变量核对
    // =========================================================================

    @Test
    void tcRunLookupAll58CasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitLookupRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-LOOKUP.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-LOOKUP");
        assertThat(group.cases()).hasSize(58);

        CaseRunner runner = CaseRunner.createDefault();
        int okCount = 0;
        int errorCount = 0;
        Map<String, Integer> byCap = new HashMap<>();

        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);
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

        assertThat(okCount).isEqualTo(28);
        assertThat(errorCount).isEqualTo(30);
        assertThat(byCap)
                .containsEntry(AiCapabilities.CALL, 9)
                .containsEntry(AiCapabilities.CALL_SEQUENCE, 3)
                .containsEntry(UnitCapabilities.LOOKUP, 41)
                .containsEntry(RunCapabilities.EXECUTE, 4)
                .containsEntry(RunCapabilities.RESUME, 1);
    }

    // =========================================================================
    // 2. 顶层非对象与空对象在空库及非空预置库上的前后状态逐字节守恒
    // =========================================================================

    @Test
    void topLevelNonObjectInputsAndEmptyObjectPreserveNonEmptyDatabaseStateByteForByte() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        List<JsonNode> nonObjectInputs = List.of(
                NF.nullNode(),
                NF.arrayNode(),
                NF.textNode("str"),
                NF.numberNode(123),
                NF.booleanNode(true)
        );

        for (JsonNode badInput : nonObjectInputs) {
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.LOOKUP, badInput);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
            JsonNode attached = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(attached).isNotNull();
            assertThat(CanonicalJsonPrinter.printJsonNode(attached.get("before")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));
            assertThat(CanonicalJsonPrinter.printJsonNode(attached.get("after")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(attached.get("before")));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                    .verify(badInput, resp, ctx.attachments())).isEmpty();
        }

        CallContext emptyObjCtx = registry.newCallContext();
        JsonNode emptyObjResp = emptyObjCtx.call(UnitCapabilities.LOOKUP, NF.objectNode());
        assertThat(emptyObjResp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(NF.objectNode(), emptyObjResp, emptyObjCtx.attachments())).isEmpty();

        ObjectNode onlyEmptyState = NF.objectNode();
        onlyEmptyState.set("state", NF.objectNode());
        CallContext stateOnlyCtx = registry.newCallContext();
        JsonNode stateOnlyResp = stateOnlyCtx.call(UnitCapabilities.LOOKUP, onlyEmptyState);
        assertThat(stateOnlyResp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_KEY_MISSING\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(onlyEmptyState, stateOnlyResp, stateOnlyCtx.attachments())).isEmpty();

        // 在已预置非空业务表（实例、素材、问题）与非空 AI 表（ai_cache、ai_call_log）的沙盒库上核对逐字节零副作用
        CaseGroupFile.CaseItem case016 = loadTcRunLookupCasesById().get("TC-RUN-LOOKUP-016");
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            ObjectNode req016 = (ObjectNode) case016.input().deepCopy();
            JsonNode state016 = req016.remove("state");
            UnitStateSeeder.seed(ds, state016, true, UnitCapabilities.LOOKUP);

            UnitRuntimeService service = new UnitRuntimeService(ds);
            LookupResult seededLookup = service.lookupFromJson(req016, true);
            assertThat(seededLookup.resolution()).isEqualTo("原文（回查）");

            ObjectNode richBefore = UnitStateExporter.read(ds);
            assertThat(richBefore.path("instances")).isNotEmpty();
            assertThat(richBefore.path("problems")).isNotEmpty();
            assertThat(richBefore.path("ai_cache")).isNotEmpty();
            assertThat(richBefore.path("ai_call_logs")).isNotEmpty();
            String beforeText = CanonicalJsonPrinter.printJsonNode(richBefore);

            for (JsonNode bad : List.of(
                    NF.nullNode(),
                    NF.arrayNode(),
                    NF.textNode("str"),
                    NF.numberNode(123),
                    NF.booleanNode(true),
                    NF.objectNode()
            )) {
                assertThatThrownBy(() -> service.lookupFromJson(bad, false))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.FORMAT_STRUCTURE_INVALID));
                ObjectNode after = UnitStateExporter.read(ds);
                assertThat(CanonicalJsonPrinter.printJsonNode(after)).isEqualTo(beforeText);
            }
        }
    }

    // =========================================================================
    // 3. 非根子实例省略 params 多层自动推导与回退边界
    // =========================================================================

    @Test
    void nonRootChildAutoDerivesMultiLayerParamsAndEnforcesFallbackBoundaries() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        Map<String, CaseGroupFile.CaseItem> casesById = loadTcRunLookupCasesById();

        // 3.1 四层活跃实例树（portfolio -> project -> milestone -> task）省略 params 自动跨 3 跳推导成功
        ObjectNode multiLayerInput = (ObjectNode) casesById.get("TC-RUN-LOOKUP-017").input().deepCopy();
        assertThat(multiLayerInput.has("params")).isFalse();
        CallContext okCtx = registry.newCallContext();
        JsonNode okResp = okCtx.call(UnitCapabilities.LOOKUP, multiLayerInput);
        assertThat(okResp.path("ok").path("resolution").asText()).isEqualTo("原文（回查）");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(multiLayerInput, okResp, okCtx.attachments())).isEmpty();

        // 3.2 上层传参依赖未就绪（milestone[r05]#due 仍为 "待处理"）时，有参子类型 task[r06] 省略 params 回退报 PARAM_BINDING_INVALID
        ObjectNode unreadyParamInput = (ObjectNode) casesById.get("TC-RUN-LOOKUP-017").input().deepCopy();
        ArrayNode insts = (ArrayNode) unreadyParamInput.path("state").path("instances");
        for (JsonNode instNode : insts) {
            if ("r05".equals(instNode.path("instance_id").asText())) {
                for (JsonNode fNode : instNode.path("fields")) {
                    if ("due".equals(fNode.path("field").asText())) {
                        ObjectNode fObj = (ObjectNode) fNode;
                        fObj.put("status", "待处理");
                        fObj.remove("result");
                    }
                }
            }
        }
        CallContext fallbackErrCtx = registry.newCallContext();
        JsonNode fallbackErrResp = fallbackErrCtx.call(UnitCapabilities.LOOKUP, unreadyParamInput);
        assertThat(fallbackErrResp).isEqualTo(MAPPER.readTree("{\"error\":\"PARAM_BINDING_INVALID\"}"));
        JsonNode errAtt = fallbackErrCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(CanonicalJsonPrinter.printJsonNode(errAtt.get("after")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(errAtt.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(unreadyParamInput, fallbackErrResp, fallbackErrCtx.attachments())).isEmpty();

        // 3.3 无参子类型（person@1，r04）省略 params 时正常绑定空映射 {} 并完成查找链
        ObjectNode paramlessChildInput = (ObjectNode) unreadyParamInput.deepCopy();
        for (JsonNode instNode : paramlessChildInput.path("state").path("instances")) {
            String iid = instNode.path("instance_id").asText();
            if ("r03".equals(iid) || "r04".equals(iid)) {
                ((ObjectNode) instNode).put("status", "处理中");
            }
            if ("r04".equals(iid)) {
                for (JsonNode fNode : instNode.path("fields")) {
                    if ("is_member".equals(fNode.path("field").asText())) {
                        ObjectNode fObj = (ObjectNode) fNode;
                        fObj.put("status", "待处理");
                        fObj.remove("result");
                    }
                }
            }
        }
        paramlessChildInput.put("instance_id", "r04");
        paramlessChildInput.put("field", "is_member");
        paramlessChildInput.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "选择",
                      "reply_json": { "found": true, "selected": "是", "quote": "沈括是会员" }
                    }
                  ]
                }
                """));
        CallContext paramlessCtx = registry.newCallContext();
        JsonNode paramlessResp = paramlessCtx.call(UnitCapabilities.LOOKUP, paramlessChildInput);
        assertThat(paramlessResp.path("ok").path("resolution").asText()).isEqualTo("原文");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(paramlessChildInput, paramlessResp, paramlessCtx.attachments())).isEmpty();
    }

    // =========================================================================
    // 4. R6 内置复合实例（如 def/core/list_spec）调用 unit.lookup 报 FORMAT_VALUE_INVALID
    // =========================================================================

    @Test
    void r6BuiltinCompositeInstanceRejectsLookupWithFormatValueInvalidAndZeroMutation() throws Exception {
        JsonNode req = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/test_lookup/holder",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "定义宿主",
                        "sentence": "规格为{spec_def}。",
                        "fields": [
                          {
                            "identifier": "spec_def",
                            "name": "列表定义",
                            "quantity": "必填",
                            "type": "def/core/value_type_def",
                            "description": "动态值类型定义槽"
                          }
                        ]
                      }
                    ],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      {
                        "execution_id": "r01",
                        "stage": "s1",
                        "entry_type": "def/test_lookup/holder@1",
                        "status": "执行中"
                      }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "基础类型为数值。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/test_lookup/holder@1",
                        "status": "处理中",
                        "voided": false,
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "spec_def",
                            "quantity": "必填",
                            "status": "已确认",
                            "result": {
                              "value_kind": "定义数据",
                              "child_instance_id": "r02",
                              "source": { "kind": "定义", "materials": ["src/d1"] },
                              "status": "已确认"
                            }
                          }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/core/value_type_def",
                        "parent_instance_id": "r01",
                        "parent_field": "spec_def",
                        "status": "处理中",
                        "voided": false,
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          { "field": "readable_name", "status": "已确认" },
                          { "field": "description", "status": "已确认" },
                          { "field": "base", "status": "待处理" },
                          { "field": "options", "status": "已确认", "items": [] },
                          { "field": "options_ordered", "status": "待处理" },
                          { "field": "min_value", "status": "已确认" },
                          { "field": "max_value", "status": "已确认" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r02",
                  "field": "options_ordered",
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """);

        CapabilityRegistry registry = DefaultCapabilities.registry();
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.LOOKUP, req);
        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_VALUE_INVALID\"}"));
        JsonNode att = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(CanonicalJsonPrinter.printJsonNode(att.get("after")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(att.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(req, resp, ctx.attachments())).isEmpty();
    }

    // =========================================================================
    // 5. 相对时间即时校验无法比较在 Step 1 首轮与 Step 3 推断核验后均免重试直交用户
    // =========================================================================

    @Test
    void incomparableRelativeTimeImmediateCheckSkipsRetryAndHandsDirectlyToUserInStep1AndStep3() throws Exception {
        String relTypeJson = """
                {
                  "identifier": "def/test_lookup/rel_sched",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "相对提醒排期",
                  "sentence": "日程{title}，提醒为{remind}。",
                  "fields": [
                    {
                      "identifier": "title",
                      "name": "日程名",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "description": "日程标题"
                    },
                    {
                      "identifier": "remind",
                      "name": "提醒时刻",
                      "quantity": "必填",
                      "type": "def/core/relative_time",
                      "description": "相对启动事件的提醒时间",
                      "field_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{remind} 不高于 \\"启动\\" 后 30 天"
                        }
                      ]
                    }
                  ]
                }
                """;

        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 5.1 Step 1 首轮抽取到 `"启动" 后 1 月`（与 `"启动" 后 30 天` 先后随公历月份而变 -> 求值得 "不清楚"），免重试直交用户
        JsonNode step1Req = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/test_lookup/rel_sched@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "专项启动会：启动后一个月提醒。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/test_lookup/rel_sched@1",
                        "status": "处理中",
                        "voided": false,
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "title",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "专项启动会",
                              "source": { "kind": "原文", "materials": ["src/d1/1~5"] },
                              "status": "已确认"
                            }
                          },
                          { "field": "remind", "status": "待处理" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "remind",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "times": 1,
                        "reply_json": {
                          "found": true,
                          "value": "\\"启动\\" 后 1 月",
                          "quote": "启动后一个月提醒"
                        }
                      }
                    ]
                  }
                }
                """.formatted(relTypeJson));

        CallContext ctx1 = registry.newCallContext();
        JsonNode resp1 = ctx1.call(UnitCapabilities.LOOKUP, step1Req);
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(step1Req, resp1, ctx1.attachments())).isEmpty();
        assertThat(resp1.path("ok").path("resolution").asText()).isEqualTo("待引导");
        assertThat(resp1.path("ok").path("problems")).hasSize(1);
        JsonNode p1Step1 = resp1.path("ok").path("problems").get(0);
        assertThat(p1Step1.path("kind").asText()).isEqualTo("不清楚");
        assertThat(p1Step1.path("judgment").path("result").asText()).isEqualTo("不清楚");
        assertThat(p1Step1.path("steps").get(0).path("result").asText())
                .isEqualTo("相对时间先后无法确定，不自动重试，直接请用户确认");
        assertThat(ctx1.attachments().get(UnitCapabilities.STATE_ATTACHMENT).path("after").path("ai_call_logs"))
                .hasSize(1);

        // 5.2 Step 3 推断与推断核验通过后命中相对时间无法比较：记录 p2 不清楚（起因 p1），按相对时间文案免重试直交用户
        JsonNode step3Req = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/test_lookup/rel_sched@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "专项启动会：启动后按月例行跟进。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/test_lookup/rel_sched@1",
                        "status": "处理中",
                        "voided": false,
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "title",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "专项启动会",
                              "source": { "kind": "原文", "materials": ["src/d1/1~5"] },
                              "status": "已确认"
                            }
                          },
                          { "field": "remind", "status": "待处理" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "remind",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "times": 1,
                        "reply_json": { "found": false, "result": "没有" }
                      },
                      {
                        "call_kind": "推断",
                        "times": 1,
                        "reply_json": {
                          "found": true,
                          "value": "\\"启动\\" 后 1 月",
                          "basis_fields": ["日程名"],
                          "evidence_quotes": ["启动后按月例行跟进"],
                          "reasoning": "按月例行跟进对应启动后1月"
                        }
                      },
                      {
                        "call_kind": "推断核验",
                        "times": 1,
                        "reply_json": {
                          "conclusion": "是",
                          "reason": "原文明确写出启动后按月例行跟进"
                        }
                      }
                    ]
                  }
                }
                """.formatted(relTypeJson));

        CallContext ctx3 = registry.newCallContext();
        JsonNode resp3 = ctx3.call(UnitCapabilities.LOOKUP, step3Req);
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(step3Req, resp3, ctx3.attachments())).isEmpty();
        assertThat(resp3.path("ok").path("resolution").asText()).isEqualTo("待引导");
        assertThat(resp3.path("ok").path("problems")).hasSize(2);
        JsonNode p1Step3 = resp3.path("ok").path("problems").get(0);
        JsonNode p2Step3 = resp3.path("ok").path("problems").get(1);
        assertThat(p1Step3.path("kind").asText()).isEqualTo("缺失");
        assertThat(p1Step3.path("steps").get(0).path("result").asText())
                .isEqualTo("推断值未通过类型或字段校验，引出问题 p2");
        assertThat(p2Step3.path("kind").asText()).isEqualTo("不清楚");
        assertThat(p2Step3.path("cause_problem_id").asText()).isEqualTo("p1");
        assertThat(p2Step3.path("steps").get(0).path("result").asText())
                .isEqualTo("相对时间先后无法确定，不自动重试，直接请用户确认");
        assertThat(ctx3.attachments().get(UnitCapabilities.STATE_ATTACHMENT).path("after").path("ai_call_logs"))
                .hasSize(3);
    }

    // =========================================================================
    // 6. 根实例显式传入 BoundParam（ref_list、InstCompVal、CompListVal）时 basis_positions 直接追溯
    // =========================================================================

    @Test
    void rootInstanceExplicitBoundParamsTraceBasisPositionsForRefListInstCompValAndCompListVal() throws Exception {
        // 同一执行同一时刻至多 1 个活跃根实例（r01），被引用活跃列表项与完结复合子实例挂在活跃根实例下构造
        JsonNode cleanReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/test_lookup/card",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "信息卡",
                        "sentence": "卡片{label}。",
                        "fields": [
                          {
                            "identifier": "label",
                            "name": "卡名",
                            "quantity": "必填",
                            "type": "def/core/text",
                            "description": "卡片标签"
                          }
                        ]
                      },
                      {
                        "identifier": "def/test_lookup/bag",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "上下文包",
                        "sentence": "主卡{main_card}[，附卡{sub_cards} | ，无附卡][，标签{tags} | ，无标签]。",
                        "fields": [
                          {
                            "identifier": "main_card",
                            "name": "主卡",
                            "quantity": "必填",
                            "type": "def/test_lookup/card@1",
                            "description": "主信息卡"
                          },
                          {
                            "identifier": "sub_cards",
                            "name": "附卡",
                            "quantity": "列表",
                            "list_spec": { "min_items": 0 },
                            "type": "def/test_lookup/card@1",
                            "description": "附加信息卡列表"
                          },
                          {
                            "identifier": "tags",
                            "name": "标签",
                            "quantity": "列表",
                            "list_spec": { "min_items": 0 },
                            "type": "def/core/text",
                            "description": "候选标签列表"
                          }
                        ]
                      },
                      {
                        "identifier": "def/test_lookup/root_summary",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "汇总单",
                        "params": [
                          {
                            "identifier": "cand_tags",
                            "name": "候选标签",
                            "quantity": "列表",
                            "type": "def/core/text"
                          },
                          {
                            "identifier": "primary_card",
                            "name": "主卡片",
                            "quantity": "必填",
                            "type": "def/test_lookup/card@1"
                          },
                          {
                            "identifier": "extra_cards",
                            "name": "附加卡片",
                            "quantity": "列表",
                            "type": "def/test_lookup/card@1"
                          }
                        ],
                        "sentence": "上下文{ctx_bag}，[选定标签{picked_tag}， | 未选标签，]汇总结论为{conclusion}。",
                        "fields": [
                          {
                            "identifier": "ctx_bag",
                            "name": "上下文",
                            "quantity": "必填",
                            "type": "def/test_lookup/bag@1",
                            "description": "本执行内已确认完结的上下文容器"
                          },
                          {
                            "identifier": "picked_tag",
                            "name": "选定标签",
                            "quantity": "可选",
                            "ref_target": "$cand_tags",
                            "description": "可选引用候选标签"
                          },
                          {
                            "identifier": "conclusion",
                            "name": "结论",
                            "quantity": "必填",
                            "type": "def/core/text",
                            "description": "汇总结论文本"
                          }
                        ],
                        "type_checks": [
                          {
                            "scope": "本身",
                            "form": "自然语言",
                            "content": "{$primary_card} 与 {$extra_cards} 均支持该结论"
                          }
                        ]
                      }
                    ],
                    "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06"],
                    "executions": [
                      {
                        "execution_id": "r01",
                        "stage": "sum_s1",
                        "entry_type": "def/test_lookup/root_summary@1",
                        "status": "执行中"
                      }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "主卡甲，附卡乙，标签核心与优先；综合各项参数可得出准予立项。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/test_lookup/root_summary@1",
                        "status": "处理中",
                        "voided": false,
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "ctx_bag",
                            "status": "已确认",
                            "result": {
                              "value_kind": "下层实例",
                              "child_instance_id": "r02",
                              "source": { "kind": "原文", "materials": ["src/d1/1~15"] },
                              "status": "已确认"
                            }
                          },
                          { "field": "picked_tag", "status": "已确认" },
                          { "field": "conclusion", "status": "待处理" }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/test_lookup/bag@1",
                        "parent_instance_id": "r01",
                        "parent_field": "ctx_bag",
                        "status": "已完成",
                        "voided": false,
                        "materials": [{ "position": "src/d1/1~15", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "main_card",
                            "status": "已确认",
                            "result": {
                              "value_kind": "下层实例",
                              "child_instance_id": "r03",
                              "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                              "status": "已确认"
                            }
                          },
                          {
                            "field": "sub_cards",
                            "status": "已确认",
                            "items": [
                              {
                                "item_id": "r04",
                                "value_kind": "下层实例",
                                "child_instance_id": "r04",
                                "source": { "kind": "原文", "materials": ["src/d1/5~7"] },
                                "status": "已确认"
                              }
                            ]
                          },
                          {
                            "field": "tags",
                            "status": "已确认",
                            "items": [
                              {
                                "item_id": "r05",
                                "value_kind": "字面量",
                                "value": "核心",
                                "source": { "kind": "原文", "materials": ["src/d1/11~12"] },
                                "status": "已确认"
                              },
                              {
                                "item_id": "r06",
                                "value_kind": "字面量",
                                "value": "优先",
                                "source": { "kind": "原文", "materials": ["src/d1/14~15"] },
                                "status": "已确认"
                              }
                            ]
                          }
                        ]
                      },
                      {
                        "instance_id": "r03",
                        "execution_id": "r01",
                        "type": "def/test_lookup/card@1",
                        "parent_instance_id": "r02",
                        "parent_field": "main_card",
                        "status": "已完成",
                        "voided": false,
                        "materials": [{ "position": "src/d1/1~3", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "label",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "甲",
                              "source": { "kind": "原文", "materials": ["src/d1/3~3"] },
                              "status": "已确认"
                            }
                          }
                        ]
                      },
                      {
                        "instance_id": "r04",
                        "execution_id": "r01",
                        "type": "def/test_lookup/card@1",
                        "parent_instance_id": "r02",
                        "parent_field": "sub_cards",
                        "item_seq": 1,
                        "status": "已完成",
                        "voided": false,
                        "materials": [{ "position": "src/d1/5~7", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "label",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "乙",
                              "source": { "kind": "原文", "materials": ["src/d1/7~7"] },
                              "status": "已确认"
                            }
                          }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "conclusion",
                  "params": {
                    "cand_tags": {
                      "kind": "ref_list",
                      "item_ids": ["r05", "r06"]
                    },
                    "primary_card": {
                      "kind": "value",
                      "instance_id": "r03"
                    },
                    "extra_cards": {
                      "kind": "value",
                      "items": [
                        { "instance_id": "r04" },
                        { "fields": { "label": { "value": "内联补充卡" } } }
                      ]
                    }
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "times": 1,
                        "reply_json": { "found": false, "result": "没有" }
                      },
                      {
                        "call_kind": "推断",
                        "times": 1,
                        "reply_json": {
                          "found": true,
                          "value": "准予立项",
                          "basis_fields": ["候选标签", "主卡片", "附加卡片"],
                          "evidence_quotes": ["综合各项参数可得出准予立项"],
                          "reasoning": "结合候选标签、主卡片与附加卡片参数共同推出准予立项"
                        }
                      },
                      {
                        "call_kind": "推断核验",
                        "times": 1,
                        "reply_json": {
                          "conclusion": "是",
                          "reason": "三项入口依据参数与原文结论一致"
                        }
                      }
                    ]
                  }
                }
                """);
        CapabilityRegistry registry = DefaultCapabilities.registry();
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.LOOKUP, cleanReq);
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LOOKUP)
                .verify(cleanReq, resp, ctx.attachments())).isEmpty();

        assertThat(resp.path("ok").path("resolution").asText()).isEqualTo("推断");
        JsonNode basisPositions = findFieldNode(resp.path("ok").path("instance"), "conclusion")
                .path("result")
                .path("source")
                .path("basis_positions");
        assertThat(basisPositions).isEqualTo(MAPPER.readTree("""
                [
                  "inst/sum_s1[r01]/ctx_bag[r02]/tags[r05]",
                  "inst/sum_s1[r01]/ctx_bag[r02]/tags[r06]",
                  "inst/sum_s1[r01]/ctx_bag[r02]/main_card[r03]",
                  "inst/sum_s1[r01]/ctx_bag[r02]/sub_cards[r04]"
                ]
                """));
    }

    // =========================================================================
    // 7. UnitStateExpectation(CAP_LOOKUP) 单点篡改负向反例矩阵（逐项断言返回非空 Mismatch）
    // =========================================================================

    @Test
    void unitStateExpectationLookupSinglePointTamperCounterexampleMatrix() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        Map<String, CaseGroupFile.CaseItem> casesById = loadTcRunLookupCasesById();

        // 采集三条真实通过基线：016（原文（回查））、019（待引导）、027（推断）
        CallContext ctx016 = registry.newCallContext();
        JsonNode in016 = casesById.get("TC-RUN-LOOKUP-016").input();
        JsonNode res016 = ctx016.call(UnitCapabilities.LOOKUP, in016);
        JsonNode before016 = ctx016.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
        JsonNode after016 = ctx016.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(UnitStateExpectation.verify(UnitErrorCode.CAP_LOOKUP, in016, res016, before016, after016)).isEmpty();

        CallContext ctx019 = registry.newCallContext();
        JsonNode in019 = casesById.get("TC-RUN-LOOKUP-019").input();
        JsonNode res019 = ctx019.call(UnitCapabilities.LOOKUP, in019);
        JsonNode before019 = ctx019.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
        JsonNode after019 = ctx019.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(UnitStateExpectation.verify(UnitErrorCode.CAP_LOOKUP, in019, res019, before019, after019)).isEmpty();

        CallContext ctx027 = registry.newCallContext();
        JsonNode in027 = casesById.get("TC-RUN-LOOKUP-027").input();
        JsonNode res027 = ctx027.call(UnitCapabilities.LOOKUP, in027);
        JsonNode before027 = ctx027.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
        JsonNode after027 = ctx027.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(UnitStateExpectation.verify(UnitErrorCode.CAP_LOOKUP, in027, res027, before027, after027)).isEmpty();

        // 反例 1：篡改 ok 4 键顺序（将 resolution 移到末尾）
        ObjectNode badKeyOrderRes = NF.objectNode();
        ObjectNode reorderedOk = NF.objectNode();
        reorderedOk.set("instance", res016.path("ok").path("instance").deepCopy());
        reorderedOk.set("deferred_checks", res016.path("ok").path("deferred_checks").deepCopy());
        reorderedOk.set("problems", res016.path("ok").path("problems").deepCopy());
        reorderedOk.put("resolution", "原文（回查）");
        badKeyOrderRes.set("ok", reorderedOk);
        Optional<Mismatch> m1 = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in016, badKeyOrderRes, before016, after016
        );
        assertThat(m1).isPresent();
        assertThat(m1.get().summary()).contains("ok 顶层固定键序");

        // 反例 2：篡改 ok.resolution 为未知值
        ObjectNode badResolutionRes = (ObjectNode) res016.deepCopy();
        ((ObjectNode) badResolutionRes.get("ok")).put("resolution", "猜测");
        Optional<Mismatch> m2 = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in016, badResolutionRes, before016, after016
        );
        assertThat(m2).isPresent();
        assertThat(m2.get().summary()).contains("ok.resolution");

        // 反例 3：resolution="原文（回查）" 但目标字段 result.source.kind 不符（篡改为 "原文"）
        ObjectNode badSrcKindRes = (ObjectNode) res016.deepCopy();
        ObjectNode badSrcKindAfter = (ObjectNode) after016.deepCopy();
        ((ObjectNode) findFieldNode(badSrcKindRes.path("ok").path("instance"), "is_member")
                .path("result").path("source")).put("kind", "原文");
        ((ObjectNode) findFieldNode(findInstanceNode(badSrcKindAfter, "r02"), "is_member")
                .path("result").path("source")).put("kind", "原文");
        Optional<Mismatch> m3 = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in016, badSrcKindRes, before016, badSrcKindAfter
        );
        assertThat(m3).isPresent();
        assertThat(m3.get().summary()).contains("result.source.kind");

        // 反例 4a：resolution="待引导" 但目标字段残留 result
        String targetInst019 = in019.path("instance_id").asText();
        String targetField019 = in019.path("field").asText();
        ObjectNode residualResultRes = (ObjectNode) res019.deepCopy();
        ObjectNode residualResultAfter = (ObjectNode) after019.deepCopy();
        JsonNode residualResultNode = MAPPER.readTree("""
                {
                  "value_kind": "字面量",
                  "value": "残留值",
                  "source": { "kind": "原文", "materials": ["src/d1/1~4"] },
                  "status": "待引导"
                }
                """);
        putFieldResultInCanonicalOrder(
                (ObjectNode) findFieldNode(residualResultRes.path("ok").path("instance"), targetField019),
                residualResultNode.deepCopy()
        );
        putFieldResultInCanonicalOrder(
                (ObjectNode) findFieldNode(findInstanceNode(residualResultAfter, targetInst019), targetField019),
                residualResultNode.deepCopy()
        );
        Optional<Mismatch> m4a = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in019, residualResultRes, before019, residualResultAfter
        );
        assertThat(m4a).isPresent();
        assertThat(m4a.get().summary()).contains("不含 result");

        // 反例 4b：resolution="待引导" 但残留非空 ok.deferred_checks
        ObjectNode nonEmptyDeferredRes = (ObjectNode) res019.deepCopy();
        ((ArrayNode) nonEmptyDeferredRes.path("ok").path("deferred_checks")).add(MAPPER.readTree("""
                {
                  "at": "def/sample/param/task@1#assignee/字段校验1",
                  "scope": "本身",
                  "form": "表达式",
                  "reason": "依赖字段尚未确认完结"
                }
                """));
        Optional<Mismatch> m4b = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in019, nonEmptyDeferredRes, before019, after019
        );
        assertThat(m4b).isPresent();
        assertThat(m4b.get().summary()).contains("deferred_checks");

        // 反例 5：非目标实例被改动（篡改父实例 r01 的既有素材来源）
        ObjectNode nonTargetMutatedAfter = (ObjectNode) after016.deepCopy();
        ((ObjectNode) findInstanceNode(nonTargetMutatedAfter, "r01").path("materials").get(0))
                .put("source", "回查并入");
        Optional<Mismatch> m5 = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in016, res016, before016, nonTargetMutatedAfter
        );
        assertThat(m5).isPresent();
        assertThat(m5.get().summary()).contains("非目标实例");

        // 反例 6：目标实例新增非 "回查并入" 素材（将新增素材 source 篡改为 "用户补充"）
        ObjectNode badMatSourceRes = (ObjectNode) res016.deepCopy();
        ObjectNode badMatSourceAfter = (ObjectNode) after016.deepCopy();
        ArrayNode okMats = (ArrayNode) badMatSourceRes.path("ok").path("instance").path("materials");
        ((ObjectNode) okMats.get(okMats.size() - 1)).put("source", "用户补充");
        ArrayNode afterMats = (ArrayNode) findInstanceNode(badMatSourceAfter, "r02").path("materials");
        ((ObjectNode) afterMats.get(afterMats.size() - 1)).put("source", "用户补充");
        Optional<Mismatch> m6 = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in016, badMatSourceRes, before016, badMatSourceAfter
        );
        assertThat(m6).isPresent();
        assertThat(m6.get().summary()).contains("回查并入");

        // 反例 7：误消耗 allocated_ids（after.allocated_ids 多分配了 r99）
        ObjectNode extraAllocAfter = (ObjectNode) after027.deepCopy();
        ((ArrayNode) extraAllocAfter.get("allocated_ids")).add("r99");
        Optional<Mismatch> m7 = UnitStateExpectation.verify(
                UnitErrorCode.CAP_LOOKUP, in027, res027, before027, extraAllocAfter
        );
        assertThat(m7).isPresent();
        assertThat(m7.get().summary()).contains("allocated_ids");
    }

    // =========================================================================
    // 8. ReconStateExpectation 单点篡改负向反例（"派发不足" 误阻塞活跃字段、"还原检查" 后发生 "推断" 未复核）
    // =========================================================================

    @Test
    void reconStateExpectationDetectsUnderDispatchedBlockingFieldAndStaleReconstructAfterInfer() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        Map<String, CaseGroupFile.CaseItem> casesById = loadTcRunLookupCasesById();

        // 8.1 基于 TC-RUN-LOOKUP-034（暂停在 "执行中"，全树无 "待处理" 字段，活跃实例均已完成终态还原检查）获取合法基线
        CallContext ctx034 = registry.newCallContext();
        JsonNode in034 = casesById.get("TC-RUN-LOOKUP-034").input();
        JsonNode res034 = ctx034.call(RunCapabilities.EXECUTE, in034);
        JsonNode before034 = ctx034.attachments().get(RunCapabilities.STATE_ATTACHMENT).get("before");
        JsonNode after034 = ctx034.attachments().get(RunCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(ReconStateExpectation.verify(RunCapabilities.EXECUTE, in034, res034, before034, after034)).isEmpty();

        // 同时验证 TC-RUN-LOOKUP-031（含 "派发不足" 问题 p3，已交给设计）基线通过
        CallContext ctx031 = registry.newCallContext();
        JsonNode in031 = casesById.get("TC-RUN-LOOKUP-031").input();
        JsonNode res031 = ctx031.call(RunCapabilities.EXECUTE, in031);
        JsonNode before031 = ctx031.attachments().get(RunCapabilities.STATE_ATTACHMENT).get("before");
        JsonNode after031 = ctx031.attachments().get(RunCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(ReconStateExpectation.verify(RunCapabilities.EXECUTE, in031, res031, before031, after031)).isEmpty();

        String underDispatchedPid = null;
        for (JsonNode p : after031.path("problems")) {
            if ("派发不足".equals(p.path("kind").asText()) && "已交给设计".equals(p.path("outcome").asText())) {
                underDispatchedPid = p.path("problem_id").asText();
                break;
            }
        }
        assertThat(underDispatchedPid).isNotNull();

        // 反例 A：篡改活跃字段 blocked_by_problem 指向已交给设计的 "派发不足" 问题 -> 不变量 5 检出违规
        ObjectNode blockedByUnderDispatchedAfter = (ObjectNode) after031.deepCopy();
        ObjectNode r03After = (ObjectNode) findInstanceNode(blockedByUnderDispatchedAfter, "r03");
        ObjectNode ageField = (ObjectNode) findFieldNode(r03After, "age");
        setFieldBlockedByProblemInCanonicalOrder(ageField, underDispatchedPid);
        Optional<Mismatch> mInv5 = ReconStateExpectation.verify(
                RunCapabilities.EXECUTE, in031, res031, before031, blockedByUnderDispatchedAfter
        );
        assertThat(mInv5).isPresent();
        assertThat(mInv5.get().summary()).contains("不变量 5 违反").contains("派发不足");

        // 反例 B1：在已完成终态 "还原检查" 的活跃 "处理中" 实例（034 的 r01）日志末尾追加一条耦合合法的 SUCCESS "推断" 日志
        //         而不重跑终态 "还原检查" -> GENERATION_CALL_KINDS 含 "推断"，不变量 10 检出尚未完成终态还原检查
        String rootPos034 = findInstanceNode(after034, "r01").path("position").asText();
        ObjectNode staleAfterInfer = (ObjectNode) after034.deepCopy();
        appendCoupledSuccessInferCacheAndLog(
                staleAfterInfer,
                "r01",
                rootPos034 + "/team_name"
        );
        Optional<Mismatch> mInv10 = ReconStateExpectation.verify(
                RunCapabilities.EXECUTE, in034, res034, before034, staleAfterInfer
        );
        assertThat(mInv10).isPresent();
        assertThat(mInv10.get().summary()).contains("不变量 10 违反").contains("尚未完成终态还原检查");

        // 反例 B2：新变为 "已完成" 的实例仅有 SUCCESS "推断" 日志而缺少对应 "还原检查" 日志 -> 不变量 7 检出违规
        String rootPos031 = findInstanceNode(after031, "r01").path("position").asText();
        ObjectNode missingReconOnCompletedAfter = (ObjectNode) after031.deepCopy();
        java.util.Set<String> removedFps = new java.util.HashSet<>();
        ArrayNode filteredLogs = NF.arrayNode();
        for (JsonNode lg : missingReconOnCompletedAfter.path("ai_call_logs")) {
            if ("还原检查".equals(lg.path("call_kind").asText())
                    && rootPos031.equals(lg.path("instance_position").asText())) {
                removedFps.add(lg.path("fingerprint").asText());
                continue;
            }
            filteredLogs.add(lg);
        }
        ArrayNode filteredCache = NF.arrayNode();
        for (JsonNode c : missingReconOnCompletedAfter.path("ai_cache")) {
            if (!removedFps.contains(c.path("fingerprint").asText())) {
                filteredCache.add(c);
            }
        }
        missingReconOnCompletedAfter.set("ai_cache", filteredCache);
        missingReconOnCompletedAfter.set("ai_call_logs", filteredLogs);
        appendCoupledSuccessInferCacheAndLog(
                missingReconOnCompletedAfter,
                "r01",
                rootPos031 + "/team_name"
        );
        Optional<Mismatch> mInv7 = ReconStateExpectation.verify(
                RunCapabilities.EXECUTE, in031, res031, before031, missingReconOnCompletedAfter
        );
        assertThat(mInv7).isPresent();
        assertThat(mInv7.get().summary()).contains("不变量 7 违反").contains("还原检查");
    }

    // =========================================================================
    // JSON 快照定位与规范键序构造辅助
    // =========================================================================

    private static JsonNode findInstanceNode(JsonNode stateNode, String instanceId) {
        for (JsonNode inst : stateNode.path("instances")) {
            if (instanceId.equals(inst.path("instance_id").asText())) {
                return inst;
            }
        }
        throw new AssertionError("未找到实例节点: " + instanceId);
    }

    private static JsonNode findFieldNode(JsonNode instNode, String fieldIdent) {
        for (JsonNode f : instNode.path("fields")) {
            if (fieldIdent.equals(f.path("field").asText())) {
                return f;
            }
        }
        throw new AssertionError("未找到字段节点: " + fieldIdent);
    }

    private static void putFieldResultInCanonicalOrder(ObjectNode fieldObj, JsonNode resultNode) {
        String field = fieldObj.get("field").textValue();
        String quantity = fieldObj.get("quantity").textValue();
        String status = fieldObj.get("status").textValue();
        fieldObj.removeAll();
        fieldObj.put("field", field);
        fieldObj.put("quantity", quantity);
        fieldObj.put("status", status);
        fieldObj.set("result", resultNode);
    }

    private static void setFieldBlockedByProblemInCanonicalOrder(ObjectNode fieldObj, String problemId) {
        String field = fieldObj.get("field").textValue();
        String quantity = fieldObj.get("quantity").textValue();
        fieldObj.removeAll();
        fieldObj.put("field", field);
        fieldObj.put("quantity", quantity);
        fieldObj.put("status", "受阻");
        fieldObj.put("blocked_by_problem", problemId);
    }

    private static void appendCoupledSuccessInferCacheAndLog(
            ObjectNode afterState,
            String executionId,
            String fieldInstancePosition
    ) throws Exception {
        var inferContract = InferCallContract.INSTANCE;

        JsonNode rawInferIn = MAPPER.readTree("""
                {
                  "materials": ["补充推断探针素材：星澜团队由核心研发组承担。"],
                  "field": {
                    "name": "团队名称",
                    "description": "团队的名字",
                    "type": { "base": "def/core/text" }
                  },
                  "params": [],
                  "prior_fields": []
                }
                """);
        JsonNode canonIn = inferContract.validateAndCanonicalizeInput(rawInferIn);
        JsonNode strippedIn = inferContract.stripInstanceIdsForFingerprint(canonIn);
        String fp = AiCacheFingerprints.computeFingerprint(
                AiCallKind.INFER,
                "v1",
                "fake-default",
                strippedIn
        );
        String rawReply = "{\"found\":true,\"value\":\"星澜\",\"basis_fields\":[],"
                + "\"evidence_quotes\":[\"星澜团队\"],\"reasoning\":\"由探针素材直接推出团队简称\"}";
        JsonNode canonOut = inferContract.validateAndCanonicalizeOutput(rawReply, canonIn);
        String promptText = PromptTemplateLoader.formatDeterministicTracePrompt(
                AiCallKind.INFER,
                "v1",
                CanonicalJsonPrinter.printCompactJsonNode(canonIn)
        );

        ArrayNode cacheArr = (ArrayNode) afterState.get("ai_cache");
        ObjectNode cacheItem = NF.objectNode();
        cacheItem.put("fingerprint", fp);
        cacheItem.put("call_kind", AiCallKind.INFER.label());
        cacheItem.put("prompt_version", "v1");
        cacheItem.put("model_instance", "fake-default");
        cacheItem.set("canonical_input", strippedIn);
        cacheItem.set("output", canonOut);
        cacheArr.add(cacheItem);

        ArrayNode logsArr = (ArrayNode) afterState.get("ai_call_logs");
        ObjectNode logItem = NF.objectNode();
        logItem.put("instance_key", "fake-default");
        logItem.put("provider_type", "FAKE");
        logItem.put("model_id", "fake-script-v1");
        logItem.put("call_kind", AiCallKind.INFER.label());
        logItem.put("prompt_version", "v1");
        logItem.put("fingerprint", fp);
        logItem.put("cache_hit", false);
        logItem.put("execution_id", executionId);
        logItem.put("instance_position", fieldInstancePosition);
        logItem.put("status", "SUCCESS");
        logItem.put("prompt", promptText);
        logItem.put("reply", CanonicalJsonPrinter.printCompactJsonNode(canonOut));
        logsArr.add(logItem);
    }
}
