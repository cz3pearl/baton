package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.4（子目标 2/3）{@code unit.list_field} 与 {@code unit.ref_field} H2 全量验收用例、
 * 第 0–3 层补充边界反例与零副作用测试（含顶层非对象/空对象、7 种 R6 内置定义复合实例、LIST_ITEM_LEAF 节点、
 * 阶段 7 动态列表 FIELD_KIND_MISMATCH、编程式入口默认参数及 21 项错误码白名单守卫）、
 * {@code cache_hit = true} 引文失配/歧义及越出 {@code [item_pos]} 子切片反例、
 * 多步中途调用期 AI 错误已落表留痕一致性、{@code "54_static"} 多层递归与子实例内前序单值引用暂缓解锁局部 {@code "重新选择"}
 * 通过/失败双分支测试，以及 {@link UnitStateExpectation} 8 类单点篡改负向证明力测试。
 */
class UnitListAndRefFieldRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SUB_MEMBER_V1_JSON = """
            {
              "identifier": "def/list_ut/member",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "成员",
              "description": "团队成员信息",
              "sentence": "{mname}（工号{code}）。",
              "fields": [
                {
                  "identifier": "mname",
                  "name": "成员姓名",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "成员中文姓名"
                },
                {
                  "identifier": "code",
                  "name": "工号",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "员工工号"
                }
              ]
            }
            """;

    private static final String HOST_TYPES_FINALIZED_JSON = """
            [
              %s,
              {
                "identifier": "def/list_ut/host",
                "version": 1,
                "upgrade_reason": "自身修改",
                "name": "列表与引用宿主",
                "sentence": "标题{title}[，标签：{tags} | ，无标签][，成员：{members} | ，无成员][，组长：{leader} | ，无组长]，值定{vdef}[，动态值列：{dyn_val_list} | ，无动态值列]，复定{cdef}[，动态复列：{dyn_comp_list} | ，无动态复列]。",
                "fields": [
                  {
                    "identifier": "title",
                    "name": "标题",
                    "quantity": "必填",
                    "type": "def/core/text",
                    "description": "档案标题"
                  },
                  {
                    "identifier": "tags",
                    "name": "标签列表",
                    "quantity": "列表",
                    "list_spec": { "min_items": 0 },
                    "type": "def/core/text",
                    "description": "标签清单"
                  },
                  {
                    "identifier": "members",
                    "name": "成员列表",
                    "quantity": "列表",
                    "list_spec": { "min_items": 0 },
                    "type": "def/list_ut/member@1",
                    "description": "成员清单"
                  },
                  {
                    "identifier": "leader",
                    "name": "组长",
                    "quantity": "可选",
                    "ref_target": "members",
                    "description": "从成员列表选择组长"
                  },
                  {
                    "identifier": "vdef",
                    "name": "动态值定义",
                    "quantity": "必填",
                    "type": "def/core/value_type_def",
                    "description": "动态值类型定义"
                  },
                  {
                    "identifier": "dyn_val_list",
                    "name": "动态值列表",
                    "quantity": "列表",
                    "list_spec": { "min_items": 0 },
                    "type": "{vdef}",
                    "description": "使用动态值类型的列表"
                  },
                  {
                    "identifier": "cdef",
                    "name": "动态复合定义",
                    "quantity": "必填",
                    "type": "def/core/composite_type_def",
                    "description": "动态复合类型定义"
                  },
                  {
                    "identifier": "dyn_comp_list",
                    "name": "动态复合列表",
                    "quantity": "列表",
                    "list_spec": { "min_items": 0 },
                    "type": "{cdef}",
                    "description": "使用动态复合类型的列表"
                  }
                ]
              }
            ]
            """.formatted(SUB_MEMBER_V1_JSON);

    // =========================================================================
    // 1. TC-RUN-LIST 全量 93 条验收用例（unit.list_field 54 条 + unit.ref_field 39 条）双重校验
    // =========================================================================

    @Test
    void tcRunListAll93CasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitListAndRefFieldRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-LIST.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-LIST");
        assertThat(group.cases()).hasSize(93);

        CaseRunner runner = CaseRunner.createDefault();
        int listOk = 0;
        int listErr = 0;
        int refOk = 0;
        int refErr = 0;

        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();

            boolean isOk = item.expect().has("ok");
            if (UnitCapabilities.LIST_FIELD.equals(item.capability())) {
                if (isOk) {
                    listOk++;
                } else {
                    listErr++;
                }
            } else {
                assertThat(item.capability()).isEqualTo(UnitCapabilities.REF_FIELD);
                if (isOk) {
                    refOk++;
                } else {
                    refErr++;
                }
            }

            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出 JSON 对象键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(listOk).isEqualTo(28);
        assertThat(listErr).isEqualTo(26);
        assertThat(refOk).isEqualTo(14);
        assertThat(refErr).isEqualTo(25);
    }

    // =========================================================================
    // 2. 第 0–3 层补充边界反例与零副作用测试、编程式入口默认参数及 21 项错误码白名单守卫
    // =========================================================================

    @Test
    void layer0To3BoundaryCounterexamplesProgrammaticDefaultsAndErrorCodeWhitelist() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 2.1 UnitErrorCode 21 项错误码白名单守卫（unit.list_field 21 项 / unit.ref_field 21 项，均不含 CHECK_NOT_DECLARED、5.6、6.2 与 6.3 专属错误码）
        Set<UnitErrorCode> forbiddenForListAndRef = EnumSet.of(
                UnitErrorCode.CHECK_NOT_DECLARED,
                UnitErrorCode.PROBLEM_ID_INVALID,
                UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                UnitErrorCode.PROBLEM_NOT_FOUND,
                UnitErrorCode.EXECUTION_ID_INVALID,
                UnitErrorCode.EXECUTION_NOT_FOUND,
                UnitErrorCode.EXECUTION_STATE_INVALID,
                UnitErrorCode.ROOT_INSTANCE_NOT_FOUND,
                UnitErrorCode.NO_GUIDANCE_PENDING,
                UnitErrorCode.MATERIAL_POSITION_INVALID,
                UnitErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                UnitErrorCode.MATERIAL_DOC_NOT_FOUND
        );
        Set<UnitErrorCode> expected21Codes = EnumSet.allOf(UnitErrorCode.class);
        expected21Codes.removeAll(forbiddenForListAndRef);
        for (String cap : List.of(UnitErrorCode.CAP_LIST_FIELD, UnitErrorCode.CAP_REF_FIELD)) {
            assertThat(UnitErrorCode.allowedForCapability(cap))
                    .hasSize(21)
                    .doesNotContainAnyElementsOf(forbiddenForListAndRef)
                    .containsExactlyInAnyOrderElementsOf(expected21Codes);
            for (UnitErrorCode code : expected21Codes) {
                assertThat(UnitErrorCode.requireAllowed(cap, code)).isEqualTo(code);
            }
            for (UnitErrorCode forbidden : forbiddenForListAndRef) {
                assertThatThrownBy(() -> UnitErrorCode.requireAllowed(cap, forbidden))
                        .isInstanceOf(IllegalStateException.class);
            }
            assertThatThrownBy(() -> UnitErrorCode.requireAllowed(cap, null))
                    .isInstanceOf(IllegalStateException.class);
        }

        // 2.2 第 0 层顶层非对象与无 state 空对象 {}
        for (String cap : List.of(UnitCapabilities.LIST_FIELD, UnitCapabilities.REF_FIELD)) {
            for (JsonNode badTop : List.of(
                    NF.nullNode(),
                    NF.arrayNode(),
                    NF.textNode("bad"),
                    NF.numberNode(123),
                    NF.booleanNode(true),
                    NF.objectNode()
            )) {
                CallContext ctx = registry.newCallContext();
                JsonNode resp = ctx.call(cap, badTop);
                assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
                JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
                assertThat(CanonicalJsonPrinter.printJsonNode(states.get("before")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));
                assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
                assertThat(UnitStateExpectation.forCapability(cap)
                        .verify(badTop, resp, ctx.attachments())).isEmpty();
            }
        }

        // 2.3 预置包含全部 7 种 R6 内置定义/部件复合实例 + LIST_ITEM_LEAF + 阶段 7 动态列表字段的非空数据库状态
        ObjectNode richState = buildRichR6AndDynamicListState();

        // 2.3a 非空数据库状态下剥离 state 后的空对象 {"state": richState} -> 报 FORMAT_KEY_MISSING，且 after == before
        //      以及含 null / {} / [] 属性值 -> 报 FORMAT_STRUCTURE_INVALID，未知键 enter_child / enter_children -> FORMAT_KEY_UNKNOWN
        for (String cap : List.of(UnitCapabilities.LIST_FIELD, UnitCapabilities.REF_FIELD)) {
            ObjectNode onlyStateReq = NF.objectNode();
            onlyStateReq.set("state", richState.deepCopy());
            assertErrorAndZeroSideEffects(registry, cap, onlyStateReq, "FORMAT_KEY_MISSING");

            ObjectNode nullPropReq = NF.objectNode();
            nullPropReq.set("state", richState.deepCopy());
            nullPropReq.put("instance_id", "r01");
            nullPropReq.putNull("field");
            nullPropReq.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, cap, nullPropReq, "FORMAT_STRUCTURE_INVALID");

            ObjectNode emptyParamsReq = NF.objectNode();
            emptyParamsReq.set("state", richState.deepCopy());
            emptyParamsReq.put("instance_id", "r01");
            emptyParamsReq.put("field", "tags");
            emptyParamsReq.putObject("params");
            emptyParamsReq.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, cap, emptyParamsReq, "FORMAT_STRUCTURE_INVALID");
        }

        // unit.list_field 误传单数 enter_child 报 FORMAT_KEY_UNKNOWN；enter_children 非布尔优先于 model_instance 与 fake_ai 报 FORMAT_VALUE_INVALID
        ObjectNode listWrongEnterKey = NF.objectNode();
        listWrongEnterKey.set("state", richState.deepCopy());
        listWrongEnterKey.put("instance_id", "r01");
        listWrongEnterKey.put("field", "members");
        listWrongEnterKey.put("enter_child", true);
        listWrongEnterKey.set("fake_ai", emptyFakeAiJson());
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.LIST_FIELD, listWrongEnterKey, "FORMAT_KEY_UNKNOWN");

        ObjectNode listBadEnterBoolPriority = NF.objectNode();
        listBadEnterBoolPriority.set("state", richState.deepCopy());
        listBadEnterBoolPriority.put("instance_id", "r01");
        listBadEnterBoolPriority.put("field", "members");
        listBadEnterBoolPriority.put("enter_children", "true");
        listBadEnterBoolPriority.put("model_instance", "bad model key!");
        listBadEnterBoolPriority.put("fake_ai", "not-a-script");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.LIST_FIELD, listBadEnterBoolPriority, "FORMAT_VALUE_INVALID");

        // unit.ref_field 误传 enter_children 或 enter_child 均报 FORMAT_KEY_UNKNOWN
        for (String extraKey : List.of("enter_children", "enter_child")) {
            ObjectNode refWrongKey = NF.objectNode();
            refWrongKey.set("state", richState.deepCopy());
            refWrongKey.put("instance_id", "r01");
            refWrongKey.put("field", "leader");
            refWrongKey.put(extraKey, false);
            refWrongKey.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, UnitCapabilities.REF_FIELD, refWrongKey, "FORMAT_KEY_UNKNOWN");
        }

        // 2.3b 全部 7 种 R6 内置定义复合实例对 unit.list_field 与 unit.ref_field 均在第 3 层报 FORMAT_VALUE_INVALID
        List<String> allSevenR6InstanceIds = List.of("r02", "r03", "r04", "r05", "r06", "r07", "r08");
        for (String r6Id : allSevenR6InstanceIds) {
            for (String cap : List.of(UnitCapabilities.LIST_FIELD, UnitCapabilities.REF_FIELD)) {
                ObjectNode r6Req = NF.objectNode();
                r6Req.set("state", richState.deepCopy());
                r6Req.put("instance_id", r6Id);
                r6Req.put("field", "any_field");
                r6Req.set("fake_ai", emptyFakeAiJson());
                assertErrorAndZeroSideEffects(registry, cap, r6Req, "FORMAT_VALUE_INVALID");
            }
        }

        // 2.3c 已落地的 LIST_ITEM_LEAF 标识 (r09) 作为 instance_id 传入均报 INSTANCE_NOT_FOUND
        for (String cap : List.of(UnitCapabilities.LIST_FIELD, UnitCapabilities.REF_FIELD)) {
            ObjectNode leafReq = NF.objectNode();
            leafReq.set("state", richState.deepCopy());
            leafReq.put("instance_id", "r09");
            leafReq.put("field", "tags");
            leafReq.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, cap, leafReq, "INSTANCE_NOT_FOUND");
        }

        // 2.3d 阶段 7 动态值列表 (dyn_val_list) 与动态复合列表 (dyn_comp_list) 在第 3 层报 FIELD_KIND_MISMATCH
        for (String dynListField : List.of("dyn_val_list", "dyn_comp_list")) {
            ObjectNode dynListReq = NF.objectNode();
            dynListReq.set("state", richState.deepCopy());
            dynListReq.put("instance_id", "r01");
            dynListReq.put("field", dynListField);
            dynListReq.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, UnitCapabilities.LIST_FIELD, dynListReq, "FIELD_KIND_MISMATCH");
        }

        // 2.4 编程式入口默认参数（enterChildren==null -> true, modelInstance==null -> fake-default, promptVersion==null -> v1）与词法校验
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            UnitStateSeeder.seed(ds, MAPPER.readTree("""
                    {
                      "finalized": %s,
                      "allocated_ids": ["r01"],
                      "executions": [
                        { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                      ],
                      "material_docs": [
                        { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "成员：林晓峰（A01）；组长定为林晓峰。" }
                      ],
                      "instances": [
                        {
                          "instance_id": "r01",
                          "execution_id": "r01",
                          "type": "def/list_ut/host@1",
                          "status": "处理中",
                          "materials": [{ "position": "src/d1", "source": "上层传下" }]
                        }
                      ]
                    }
                    """.formatted(HOST_TYPES_FINALIZED_JSON)), true, UnitCapabilities.LIST_FIELD);

            UnitRuntimeService svc = new UnitRuntimeService(ds);

            assertThatThrownBy(() -> svc.listField("BAD_ID", "members", null, null, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.INSTANCE_ID_INVALID));
            assertThatThrownBy(() -> svc.refField("r01", "BadField", null, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.IDENTIFIER_INVALID));
            assertThatThrownBy(() -> svc.listField(
                    "r01", "members", Map.of("p", NF.objectNode()), null, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.PARAM_BINDING_INVALID));
            assertThatThrownBy(() -> svc.refField("r01", "leader", null, "bad model!", null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));
            assertThatThrownBy(() -> svc.refField("r01", "leader", null, null, "bad prompt!", ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));

            // enterChildren == null 默认为 true：创建子实例 r02 并按 "54_static" 递归推进子字段 mname 与 code
            ListFieldResult listRes = svc.listField(
                    "r01",
                    "members",
                    null,
                    null,
                    null,
                    null,
                    ctx -> {
                        assertThat(ctx.modelInstance()).isEqualTo("fake-default");
                        assertThat(ctx.promptVersion()).isEqualTo("v1");
                        if (ctx.callKind() == AiCallKind.LIST_ITEMS) {
                            return new BackendReply.ReplyText("{\"items\":[{\"quote\":\"林晓峰（A01）\"}]}");
                        }
                        if (ctx.callKind() == AiCallKind.VERIFY_LIST_COMPLETENESS) {
                            return new BackendReply.ReplyText(
                                    "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"已列全无重复\"}"
                            );
                        }
                        String fname = ctx.canonicalInput().path("field").path("name").asText();
                        if ("成员姓名".equals(fname)) {
                            return new BackendReply.ReplyText("{\"found\":true,\"value\":\"林晓峰\",\"quote\":\"林晓峰\"}");
                        }
                        return new BackendReply.ReplyText("{\"found\":true,\"value\":\"A01\",\"quote\":\"A01\"}");
                    }
            );
            assertThat(listRes.childInstances()).hasSize(1);
            assertThat(listRes.childInstances().get(0).instanceId()).isEqualTo("r02");
            assertThat(listRes.childInstances().get(0).status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(listRes.childInstances().get(0).fields().get(0).result().literalValue()).isEqualTo("林晓峰");
            assertThat(listRes.childInstances().get(0).fields().get(1).result().literalValue()).isEqualTo("A01");

            // 紧接着通过编程式 refField 默认参数选择刚刚落地的成员 r02
            RefFieldResult refRes = svc.refField(
                    "r01",
                    "leader",
                    null,
                    null,
                    null,
                    ctx -> {
                        assertThat(ctx.modelInstance()).isEqualTo("fake-default");
                        assertThat(ctx.promptVersion()).isEqualTo("v1");
                        assertThat(ctx.canonicalInput().path("options").get(0).path("label").asText())
                                .isEqualTo("林晓峰（工号A01）。");
                        return new BackendReply.ReplyText(
                                "{\"found\":true,\"selected\":\"1\",\"quote\":\"组长定为林晓峰\"}"
                        );
                    }
            );
            assertThat(UnitValueCodec.findFieldState(refRes.instance(), "leader").status())
                    .isEqualTo(FieldStatus.CONFIRMED);
            assertThat(UnitValueCodec.findFieldState(refRes.instance(), "leader").result().valueKind())
                    .isEqualTo(ValueKind.REF);
            assertThat(UnitValueCodec.findFieldState(refRes.instance(), "leader").result().refTargetId())
                    .isEqualTo("r02");
        }
    }

    // =========================================================================
    // 3. cache_hit == true 引文唯一定位双路径反例（含越出 [item_pos] 子切片范围）
    // =========================================================================

    @Test
    void cacheHitTrueQuoteMismatchAmbiguousAndOutOfItemSliceThrowAiOutputInvalid() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 3.1 "列项" cache_hit == true 引文找不到 & 引文多处歧义
        for (String docText : List.of("标签：后端网关。", "标签一：核心；标签二：核心。")) {
            JsonNode req = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": %s,
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                        ],
                        "material_docs": [
                          { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "%s" }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/list_ut/host@1",
                            "status": "处理中",
                            "materials": [{ "position": "src/d1", "source": "上层传下" }]
                          }
                        ],
                        "ai_cache": [
                          {
                            "call_kind": "列项",
                            "input": {
                              "materials": ["%s"],
                              "field": { "name": "标签列表", "description": "标签清单" },
                              "element_type": { "name": "文本", "description": "无序，不可枚举" }
                            },
                            "output": { "items": [{ "quote": "核心" }] }
                          }
                        ]
                      },
                      "instance_id": "r01",
                      "field": "tags",
                      "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                    }
                    """.formatted(HOST_TYPES_FINALIZED_JSON, docText, docText));
            assertCacheHitQuoteFailure(registry, UnitCapabilities.LIST_FIELD, req, "列项", 1);
        }

        // 3.2 "列全核验" cache_hit == true 中 explicit_more_quote 在当前素材找不到
        JsonNode compCacheFailReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "标签：网关。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "列全核验",
                        "input": {
                          "materials": ["标签：网关。"],
                          "field": { "name": "标签列表", "description": "标签清单" },
                          "items": [{ "index": 1, "quote": "网关" }]
                        },
                        "output": {
                          "complete": false,
                          "explicit_more_quote": "等其他模块",
                          "has_duplicate": false,
                          "reason": "原文提示还有其他"
                        }
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "tags",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "列项", "reply_json": { "items": [{ "quote": "网关" }] } }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
        assertCacheHitQuoteFailure(registry, UnitCapabilities.LIST_FIELD, compCacheFailReq, "列全核验", 2);

        // 3.3 单值引用 unit.ref_field "选择" cache_hit == true 引文多处歧义
        JsonNode refCacheFailReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "候选林晓峰；组长林晓峰。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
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
                                "source": { "kind": "原文", "materials": ["src/d1/3~5"] },
                                "status": "已确认"
                              }
                            ]
                          }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/list_ut/member@1",
                        "parent_instance_id": "r01",
                        "parent_field": "members",
                        "item_seq": 1,
                        "status": "处理中",
                        "materials": [{ "position": "src/d1/3~5", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "mname", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "林晓峰", "source": { "kind": "原文", "materials": ["src/d1/3~5"] }, "status": "已确认" }
                          },
                          {
                            "field": "code", "quantity": "必填", "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "A01", "source": { "kind": "原文", "materials": ["src/d1/3~5"] }, "status": "已确认" }
                          }
                        ]
                      }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "选择",
                        "input": {
                          "materials": ["候选林晓峰；组长林晓峰。"],
                          "field": { "name": "组长", "description": "从成员列表选择组长" },
                          "options": [{ "key": "1", "label": "林晓峰（工号A01）。" }]
                        },
                        "output": { "found": true, "selected": "1", "quote": "林晓峰" }
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "leader",
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
        assertCacheHitQuoteFailure(registry, UnitCapabilities.REF_FIELD, refCacheFailReq, "选择", 1);

        // 3.4 值列表第 ③ 步逐项 "抽取" 与引用列表第 ③ 步逐项 "选择" 命中 cache_hit == true，
        //     但缓存引文落在宿主全文中 [item_pos] 切片范围之外 -> 严格在 [item_pos] 内判 QUOTE_NOT_FOUND 转 AI_OUTPUT_INVALID
        JsonNode outOfSliceExtractReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "宿主头部说明包含越界词；第一项切片：正规标签甲。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "抽取",
                        "input": {
                          "materials": ["第一项切片：正规标签甲"],
                          "field": {
                            "name": "标签列表",
                            "description": "标签清单",
                            "type": { "base": "def/core/text" }
                          },
                          "params": [],
                          "prior_fields": []
                        },
                        "output": { "found": true, "value": "越界词", "quote": "越界词" }
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "tags",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "列项", "reply_json": { "items": [{ "quote": "第一项切片：正规标签甲" }] } },
                      {
                        "call_kind": "列全核验",
                        "reply_json": { "complete": true, "has_duplicate": false, "reason": "已列全" }
                      }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
        assertCacheHitQuoteFailure(registry, UnitCapabilities.LIST_FIELD, outOfSliceExtractReq, "抽取", 3);

        JsonNode outOfSliceRefSelectReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/slice_ref/host",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "引用切片宿主",
                        "sentence": "池{pool}，选集{picked}。",
                        "fields": [
                          {
                            "identifier": "pool",
                            "name": "候选池",
                            "quantity": "列表",
                            "list_spec": { "min_items": 1 },
                            "type": "def/core/text",
                            "description": "候选池"
                          },
                          {
                            "identifier": "picked",
                            "name": "入选列表",
                            "quantity": "列表",
                            "list_spec": { "min_items": 1 },
                            "ref_target": "pool",
                            "description": "从候选池选择"
                          }
                        ]
                      }
                    ],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/slice_ref/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "全文前导区：越界提示词；候选池：甲；入选：第1号候选。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/slice_ref/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "pool",
                            "quantity": "列表",
                            "status": "已确认",
                            "items": [
                              {
                                "item_seq": 1,
                                "item_id": "r02",
                                "value_kind": "字面量",
                                "value": "甲",
                                "source": { "kind": "原文", "materials": ["src/d1/17~17"] },
                                "status": "已确认"
                              }
                            ]
                          }
                        ]
                      }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "选择",
                        "input": {
                          "materials": ["第1号候选"],
                          "field": { "name": "入选列表", "description": "从候选池选择" },
                          "options": [{ "key": "1", "label": "甲" }]
                        },
                        "output": { "found": true, "selected": "1", "quote": "越界提示词" }
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "picked",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "列项", "reply_json": { "items": [{ "quote": "第1号候选" }] } },
                      {
                        "call_kind": "列全核验",
                        "reply_json": { "complete": true, "has_duplicate": false, "reason": "已列全" }
                      }
                    ]
                  }
                }
                """);
        assertCacheHitQuoteFailure(registry, UnitCapabilities.LIST_FIELD, outOfSliceRefSelectReq, "选择", 3);
    }

    // =========================================================================
    // 4. 多步中途调用期 AI 错误已落表留痕一致性测试
    // =========================================================================

    @Test
    void midwayInvocationAiErrorDuringRelistCommitsPriorLogsCacheAndProblemWithZeroDirtyItems() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        JsonNode req = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "标签：网关、鉴权、审计。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "tags",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "列项",
                        "match": { "is_retry": false },
                        "times": 1,
                        "reply_json": { "items": [{ "quote": "网关" }, { "quote": "鉴权" }] }
                      },
                      {
                        "call_kind": "列全核验",
                        "times": 1,
                        "reply_json": {
                          "complete": false,
                          "missing_items": [{ "description": "遗漏审计标签", "quote": "审计" }],
                          "has_duplicate": false,
                          "reason": "遗漏了审计标签"
                        }
                      },
                      {
                        "call_kind": "列项",
                        "match": { "is_retry": true },
                        "times": 1,
                        "reply_json": {
                          "items": [{ "quote": "网关" }, { "quote": "鉴权" }, { "quote": "审计" }]
                        }
                      },
                      {
                        "call_kind": "列全核验",
                        "times": 1,
                        "throw_error": "模拟第2轮列全核验上游模型网关超时"
                      }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.LIST_FIELD, req);
        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"AI_INVOCATION_FAILED\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LIST_FIELD)
                .verify(req, resp, ctx.attachments())).isEmpty();

        JsonNode after = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(after.get("allocated_ids")).hasSize(1);
        assertThat(after.get("instances")).hasSize(1);
        JsonNode tagsSnap = findFieldSnap(after.get("instances").get(0), "tags");
        assertThat(tagsSnap.path("status").asText()).isEqualTo("待处理");
        assertThat(tagsSnap.path("items")).isEmpty();

        assertThat(after.get("problems")).hasSize(1);
        JsonNode p1 = after.get("problems").get(0);
        assertThat(p1.path("problem_id").asText()).isEqualTo("p1");
        assertThat(p1.path("kind").asText()).isEqualTo("未列全");
        assertThat(p1.path("candidate_sources")).hasSize(2);

        assertThat(after.get("ai_cache")).hasSize(3);
        assertThat(after.get("ai_call_logs")).hasSize(4);
        assertThat(after.get("ai_call_logs").get(3).path("call_kind").asText()).isEqualTo("列全核验");
        assertThat(after.get("ai_call_logs").get(3).path("status").asText()).isEqualTo("FAILED");
        assertThat(after.get("ai_call_logs").get(3).path("error_message").asText())
                .isEqualTo("模拟第2轮列全核验上游模型网关超时");
    }

    // =========================================================================
    // 5. "54_static" 多层递归与子实例内前序单值引用暂缓解锁局部 "重新选择" 通过/失败双分支测试
    // =========================================================================

    @Test
    void mode54StaticRecursionUnlocksDeferredSiblingRefCheckAndCoversLocalReselectPassAndFail() throws Exception {
        String recursiveTypesJson = """
                [
                  {
                    "identifier": "def/reselect_ut/badge",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "徽章",
                    "sentence": "徽章{bname}。",
                    "fields": [
                      {
                        "identifier": "bname",
                        "name": "徽章名",
                        "quantity": "必填",
                        "type": "def/core/text",
                        "description": "徽章名称"
                      }
                    ]
                  },
                  {
                    "identifier": "def/reselect_ut/squad",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "小队",
                    "sentence": "候选池：{pool}，主选：{pick}，禁用名：{forbidden_name}，荣誉：{badges}，扩展定义{ext_def}与扩展值{ext_val}。",
                    "fields": [
                      {
                        "identifier": "pool",
                        "name": "候选池",
                        "quantity": "列表",
                        "list_spec": { "min_items": 1 },
                        "type": "def/core/text",
                        "description": "小队候选人姓名池"
                      },
                      {
                        "identifier": "forbidden_name",
                        "name": "禁用名",
                        "quantity": "必填",
                        "type": "def/core/text",
                        "description": "禁止担任主选人的姓名"
                      },
                      {
                        "identifier": "pick",
                        "name": "主选人",
                        "quantity": "必填",
                        "ref_target": "pool",
                        "description": "从候选池挑选主选人",
                        "field_checks": [
                          {
                            "scope": "本身",
                            "form": "表达式",
                            "content": "{pick} 不等于 {forbidden_name}"
                          }
                        ]
                      },
                      {
                        "identifier": "badges",
                        "name": "荣誉列表",
                        "quantity": "列表",
                        "list_spec": { "min_items": 1 },
                        "type": "def/reselect_ut/badge@1"
                      },
                      {
                        "identifier": "ext_def",
                        "name": "扩展定义",
                        "quantity": "必填",
                        "type": "def/core/value_type_def",
                        "description": "动态值类型定义（54_static 须跳过保持待处理）"
                      },
                      {
                        "identifier": "ext_val",
                        "name": "扩展值",
                        "quantity": "必填",
                        "type": "{ext_def}",
                        "description": "动态值字段（54_static 须跳过保持待处理）"
                      }
                    ]
                  },
                  {
                    "identifier": "def/reselect_ut/root",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "花名册",
                    "sentence": "小队清单：{squads}。",
                    "fields": [
                      {
                        "identifier": "squads",
                        "name": "小队列表",
                        "quantity": "列表",
                        "list_spec": { "min_items": 1 },
                        "type": "def/reselect_ut/squad@1"
                      }
                    ]
                  }
                ]
                """;

        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 分支 A：pick 首轮选 "张飞"（此时 forbidden_name 待处理，校验暂缓）-> forbidden_name 抽取为 "张飞" 解锁复核不成立记 p1
        //         -> 自动对未被下游消费的单值引用 pick 执行 1 次局部 "重新选择" 改选 "赵云" 通过 -> p1 自动解决，且嵌套复合列表 badges 递归完成，定义/动态字段保持待处理
        JsonNode passBranchReq = buildSquadReselectRequest(recursiveTypesJson, """
                { "found": true, "selected": "2", "quote": "备选主选赵云" }
                """);
        CallContext passCtx = registry.newCallContext();
        JsonNode passResp = passCtx.call(UnitCapabilities.LIST_FIELD, passBranchReq);
        assertThat(passResp.has("ok")).as("passResp=" + passResp).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LIST_FIELD)
                .verify(passBranchReq, passResp, passCtx.attachments())).isEmpty();

        JsonNode childSquadPass = passResp.path("ok").path("child_instances").get(0);
        assertThat(childSquadPass.path("status").asText()).isEqualTo("处理中");
        assertThat(findFieldSnap(childSquadPass, "pool").path("items")).hasSize(2);
        String zhaoYunItemId = findFieldSnap(childSquadPass, "pool").path("items").get(1).path("item_id").asText();
        JsonNode pickPass = findFieldSnap(childSquadPass, "pick");
        assertThat(pickPass.path("status").asText()).isEqualTo("已确认");
        assertThat(pickPass.path("result").path("ref_target_id").asText()).isEqualTo(zhaoYunItemId);
        assertThat(findFieldSnap(childSquadPass, "badges").path("status").asText()).isEqualTo("已确认");
        assertThat(findFieldSnap(childSquadPass, "ext_def").path("status").asText()).isEqualTo("待处理");
        assertThat(findFieldSnap(childSquadPass, "ext_val").path("status").asText()).isEqualTo("待处理");

        JsonNode passProbs = passResp.path("ok").path("problems");
        assertThat(passProbs).hasSize(1);
        assertThat(passProbs.get(0).path("problem_id").asText()).isEqualTo("p1");
        assertThat(passProbs.get(0).path("outcome").asText()).isEqualTo("已解决（自动）");
        assertThat(passProbs.get(0).path("steps").get(0).path("action").asText()).isEqualTo("重新选择");

        // 分支 B：局部 "重新选择" 仍选 "张飞" 未通过（不套娃第 3 次调用）-> 生 p2 (cause_problem_id = "p1") 转交用户置 pick 为 "待引导"
        JsonNode failBranchReq = buildSquadReselectRequest(recursiveTypesJson, """
                { "found": true, "selected": "1", "quote": "初选主选张飞" }
                """);
        CallContext failCtx = registry.newCallContext();
        JsonNode failResp = failCtx.call(UnitCapabilities.LIST_FIELD, failBranchReq);
        assertThat(failResp.has("ok")).as("failResp=" + failResp).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.LIST_FIELD)
                .verify(failBranchReq, failResp, failCtx.attachments())).isEmpty();

        JsonNode childSquadFail = failResp.path("ok").path("child_instances").get(0);
        assertThat(findFieldSnap(childSquadFail, "pick").path("status").asText()).isEqualTo("待引导");
        JsonNode failProbs = failResp.path("ok").path("problems");
        assertThat(failProbs).hasSize(2);
        assertThat(failProbs.get(0).path("problem_id").asText()).isEqualTo("p1");
        assertThat(failProbs.get(0).path("steps").get(0).path("action").asText()).isEqualTo("重新选择");
        assertThat(failProbs.get(0).path("steps").get(0).path("result").asText())
                .isEqualTo("自动重试未解决，引出问题 p2");
        assertThat(failProbs.get(1).path("problem_id").asText()).isEqualTo("p2");
        assertThat(failProbs.get(1).path("cause_problem_id").asText()).isEqualTo("p1");
        assertThat(failProbs.get(1).path("hand_to").asText()).isEqualTo("用户");
    }

    // =========================================================================
    // 6. UnitStateExpectation 8 类单点篡改负向证明测试
    // =========================================================================

    private record CapturedUnitRun(
            String capability,
            JsonNode input,
            ObjectNode response,
            ObjectNode before,
            ObjectNode after
    ) {
    }

    private record TamperCase(String label, Supplier<Optional<String>> verifier) {
    }

    @Test
    void unitStateExpectationDetectsAll8SinglePointTamperingsOnListAndRefField() throws Exception {
        // 基线 1：已确认落地的内置值列表（2 项）
        CapturedUnitRun valListRun = captureRun(UnitCapabilities.LIST_FIELD, """
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "标签：网关、鉴权。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "tags",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "列项", "reply_json": { "items": [{ "quote": "网关" }, { "quote": "鉴权" }] } },
                      { "call_kind": "列全核验", "reply_json": { "complete": true, "has_duplicate": false, "reason": "完整" } },
                      { "call_kind": "抽取", "times": 1, "reply_json": { "found": true, "value": "网关", "quote": "网关" } },
                      { "call_kind": "抽取", "times": 1, "reply_json": { "found": true, "value": "鉴权", "quote": "鉴权" } }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        // 基线 2：0 项已确认落地的静态复合列表（带 "child_instances": []）
        CapturedUnitRun zeroCompListRun = captureRun(UnitCapabilities.LIST_FIELD, """
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "暂无成员记录。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "members",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "列项", "reply_json": { "items": [] } },
                      { "call_kind": "列全核验", "reply_json": { "complete": true, "has_duplicate": false, "reason": "确无成员" } }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        // 基线 3：1 项已确认落地的静态复合列表（带 "child_instances": [r02]）
        CapturedUnitRun oneCompListRun = captureRun(UnitCapabilities.LIST_FIELD, """
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "成员：林晓峰（A01）。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "members",
                  "enter_children": false,
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "列项", "reply_json": { "items": [{ "quote": "林晓峰（A01）" }] } },
                      { "call_kind": "列全核验", "reply_json": { "complete": true, "has_duplicate": false, "reason": "完整" } }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        // 基线 4：连续两轮重复未落地受阻的静态复合列表（省略 child_instances，包含 p1 与 p2）
        CapturedUnitRun unlandedBlockedCompRun = captureRun(UnitCapabilities.LIST_FIELD, """
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "林工（A01），又称林晓峰（A01）。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "members",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "列项",
                        "times": 2,
                        "reply_json": { "items": [{ "quote": "林工（A01）" }, { "quote": "林晓峰（A01）" }] }
                      },
                      {
                        "call_kind": "列全核验",
                        "times": 2,
                        "reply_json": {
                          "complete": true,
                          "has_duplicate": true,
                          "duplicate_groups": [[1, 2]],
                          "reason": "两项均为同一成员A01"
                        }
                      }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        // 基线 5：单值引用 unit.ref_field 已确认运行
        CapturedUnitRun refOkRun = captureRun(UnitCapabilities.REF_FIELD, """
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "暂无成员与组长。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/list_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          { "field": "members", "quantity": "列表", "status": "已确认", "items": [] }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "leader",
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        List<TamperCase> tamperCases = List.of(
                // ① 打乱 ok 顶层键序
                new TamperCase("01-scramble-ok-top-keys", () -> {
                    JsonNode origOk = oneCompListRun.response().get("ok");
                    ObjectNode badOk = NF.objectNode();
                    badOk.set("instance", origOk.get("instance").deepCopy());
                    badOk.set("deferred_checks", origOk.get("deferred_checks").deepCopy());
                    badOk.set("child_instances", origOk.get("child_instances").deepCopy());
                    badOk.set("problems", origOk.get("problems").deepCopy());
                    ObjectNode badResp = NF.objectNode();
                    badResp.set("ok", badOk);
                    assertThat(JsonResultComparator.equalsStrict(oneCompListRun.response(), badResp)).isTrue();
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            oneCompListRun.input(),
                            badResp,
                            oneCompListRun.before(),
                            oneCompListRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ② 对已落地值列表伪造塞入 "child_instances": []
                new TamperCase("02-inject-child-instances-on-value-list", () -> {
                    JsonNode origOk = valListRun.response().get("ok");
                    ObjectNode badOk = NF.objectNode();
                    badOk.set("instance", origOk.get("instance").deepCopy());
                    badOk.putArray("child_instances");
                    badOk.set("deferred_checks", origOk.get("deferred_checks").deepCopy());
                    badOk.set("problems", origOk.get("problems").deepCopy());
                    ObjectNode badResp = NF.objectNode();
                    badResp.set("ok", badOk);
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            valListRun.input(),
                            badResp,
                            valListRun.before(),
                            valListRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ③ 对 0 项已落地静态复合列表删去 "child_instances"
                new TamperCase("03-remove-child-instances-on-zero-item-landed-comp-list", () -> {
                    ObjectNode badResp = zeroCompListRun.response().deepCopy();
                    ((ObjectNode) badResp.get("ok")).remove("child_instances");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            zeroCompListRun.input(),
                            badResp,
                            zeroCompListRun.before(),
                            zeroCompListRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ④ 篡改 ok.child_instances[0]（同步改 after.instances[1]）的 item_seq 与列表槽位不一致
                new TamperCase("04-tamper-child-instances-0-item-seq", () -> {
                    ObjectNode badResp = oneCompListRun.response().deepCopy();
                    ObjectNode badAfter = oneCompListRun.after().deepCopy();
                    ((ObjectNode) badResp.path("ok").path("child_instances").get(0)).put("item_seq", 2);
                    ((ObjectNode) badAfter.path("instances").get(1)).put("item_seq", 2);
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            oneCompListRun.input(),
                            badResp,
                            oneCompListRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ⑤ 在未落地受阻列表的 after 状态中伪造残留 allocated_ids（违反 G1 零废标识守恒）
                new TamperCase("05-leak-allocated-ids-on-unlanded-blocked-list-g1", () -> {
                    ObjectNode badAfter = unlandedBlockedCompRun.after().deepCopy();
                    ((ArrayNode) badAfter.get("allocated_ids")).add("r02");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            unlandedBlockedCompRun.input(),
                            unlandedBlockedCompRun.response(),
                            unlandedBlockedCompRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ⑥ 在已落地值列表的 after.allocated_ids 中伪造多消耗 1 个标识
                new TamperCase("06-extra-allocated-id-on-landed-value-list", () -> {
                    ObjectNode badAfter = valListRun.after().deepCopy();
                    ((ArrayNode) badAfter.get("allocated_ids")).add("r99");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            valListRun.input(),
                            valListRun.response(),
                            valListRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ⑦ 在 unit.ref_field 的 after.allocated_ids 中伪造新增标识
                new TamperCase("07-leak-allocated-id-on-ref-field", () -> {
                    ObjectNode badAfter = refOkRun.after().deepCopy();
                    ((ArrayNode) badAfter.get("allocated_ids")).add("r02");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.REF_FIELD,
                            refOkRun.input(),
                            refOkRun.response(),
                            refOkRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                // ⑧ 篡改 ok.problems 漏报或乱序
                new TamperCase("08-tamper-ok-problems-order-or-missing", () -> {
                    ObjectNode badResp = unlandedBlockedCompRun.response().deepCopy();
                    ArrayNode probs = (ArrayNode) badResp.path("ok").get("problems");
                    JsonNode p1 = probs.get(0).deepCopy();
                    JsonNode p2 = probs.get(1).deepCopy();
                    probs.removeAll();
                    probs.add(p2);
                    probs.add(p1);
                    return UnitStateExpectation.verify(
                            UnitCapabilities.LIST_FIELD,
                            unlandedBlockedCompRun.input(),
                            badResp,
                            unlandedBlockedCompRun.before(),
                            unlandedBlockedCompRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                })
        );

        assertThat(tamperCases).hasSize(8);
        for (TamperCase tc : tamperCases) {
            Optional<String> detected = tc.verifier().get();
            assertThat(detected)
                    .as("单点篡改 [" + tc.label() + "] 必须被 UnitStateExpectation 精准检出")
                    .isPresent();
            assertThat(detected.get()).isNotBlank();
        }
    }

    // =========================================================================
    // 私有辅助方法（无 Test 结尾内部类，严格遵守 DEC-20261220-02）
    // =========================================================================

    private static ObjectNode emptyFakeAiJson() throws Exception {
        return (ObjectNode) MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}");
    }

    private static void assertErrorAndZeroSideEffects(
            CapabilityRegistry registry,
            String capability,
            ObjectNode req,
            String expectedError
    ) throws Exception {
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(capability, req);
        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedError + "\"}"));
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
        assertThat(UnitStateExpectation.forCapability(capability)
                .verify(req, resp, ctx.attachments())).isEmpty();
    }

    private static void assertCacheHitQuoteFailure(
            CapabilityRegistry registry,
            String capability,
            JsonNode req,
            String expectedFailedCallKind,
            int expectedTotalLogs
    ) throws Exception {
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(capability, req);
        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"AI_OUTPUT_INVALID\"}"));
        assertThat(UnitStateExpectation.forCapability(capability)
                .verify(req, resp, ctx.attachments())).isEmpty();

        JsonNode before = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
        JsonNode after = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(after.get("allocated_ids")).isEqualTo(before.get("allocated_ids"));
        assertThat(after.get("instances")).isEqualTo(before.get("instances"));
        assertThat(after.get("ai_call_logs")).hasSize(expectedTotalLogs);
        JsonNode lastLog = after.get("ai_call_logs").get(expectedTotalLogs - 1);
        assertThat(lastLog.path("call_kind").asText()).isEqualTo(expectedFailedCallKind);
        assertThat(lastLog.path("cache_hit").asBoolean()).isTrue();
        assertThat(lastLog.path("status").asText()).isEqualTo("FAILED");
        assertThat(lastLog.path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");
    }

    private static ObjectNode buildRichR6AndDynamicListState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": %s,
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06", "r07", "r08", "r09"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/list_ut/host@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "档案标题：平台重构，标签：核心。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/list_ut/host@1",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "tags",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r09",
                              "value_kind": "字面量",
                              "value": "核心",
                              "source": { "kind": "原文", "materials": ["src/d1/14~15"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "vdef",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "定义数据",
                            "child_instance_id": "r02",
                            "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "cdef",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "定义数据",
                            "child_instance_id": "r03",
                            "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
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
                      "parent_field": "vdef",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/core/composite_type_def",
                      "parent_instance_id": "r01",
                      "parent_field": "cdef",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "params",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r04",
                              "value_kind": "下层实例",
                              "child_instance_id": "r04",
                              "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "fields",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r05",
                              "value_kind": "下层实例",
                              "child_instance_id": "r05",
                              "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "type_checks",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r06",
                              "value_kind": "下层实例",
                              "child_instance_id": "r06",
                              "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
                              "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/core/param",
                      "parent_instance_id": "r03",
                      "parent_field": "params",
                      "item_seq": 1,
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r05",
                      "execution_id": "r01",
                      "type": "def/core/field",
                      "parent_instance_id": "r03",
                      "parent_field": "fields",
                      "item_seq": 1,
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "list_spec",
                          "quantity": "可选",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r07",
                            "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "arguments",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r08",
                              "value_kind": "下层实例",
                              "child_instance_id": "r08",
                              "source": { "kind": "定义", "materials": ["src/d1/1~4"] },
                              "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/core/check",
                      "parent_instance_id": "r03",
                      "parent_field": "type_checks",
                      "item_seq": 1,
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r07",
                      "execution_id": "r01",
                      "type": "def/core/list_spec",
                      "parent_instance_id": "r05",
                      "parent_field": "list_spec",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r08",
                      "execution_id": "r01",
                      "type": "def/core/argument",
                      "parent_instance_id": "r05",
                      "parent_field": "arguments",
                      "item_seq": 1,
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    }
                  ]
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
    }

    private static JsonNode buildSquadReselectRequest(String finalizedJson, String reselectReplyJson) throws Exception {
        return MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/reselect_ut/root@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "先锋队：候选张飞、赵云；初选主选张飞，备选主选赵云，但禁用名单为张飞；荣获先锋章。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/reselect_ut/root@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "squads",
                  "enter_children": true,
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "列项",
                        "match": { "field_name": "小队列表" },
                        "reply_json": {
                          "items": [
                            { "quote": "先锋队：候选张飞、赵云；初选主选张飞，备选主选赵云，但禁用名单为张飞；荣获先锋章。" }
                          ]
                        }
                      },
                      {
                        "call_kind": "列全核验",
                        "match": { "field_name": "小队列表" },
                        "reply_json": { "complete": true, "has_duplicate": false, "reason": "小队已列全" }
                      },
                      {
                        "call_kind": "列项",
                        "match": { "field_name": "候选池" },
                        "reply_json": { "items": [{ "quote": "候选张飞" }, { "quote": "、赵云；" }] }
                      },
                      {
                        "call_kind": "列全核验",
                        "match": { "field_name": "候选池" },
                        "reply_json": { "complete": true, "has_duplicate": false, "reason": "候选池已列全" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "候选池" },
                        "times": 1,
                        "reply_json": { "found": true, "value": "张飞", "quote": "张飞" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "候选池" },
                        "times": 1,
                        "reply_json": { "found": true, "value": "赵云", "quote": "赵云" }
                      },
                      {
                        "call_kind": "选择",
                        "match": { "field_name": "主选人", "is_retry": false },
                        "times": 1,
                        "reply_json": { "found": true, "selected": "1", "quote": "初选主选张飞" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "禁用名" },
                        "times": 1,
                        "reply_json": { "found": true, "value": "张飞", "quote": "禁用名单为张飞" }
                      },
                      {
                        "call_kind": "选择",
                        "match": { "field_name": "主选人", "is_retry": true },
                        "times": 1,
                        "reply_json": %s
                      },
                      {
                        "call_kind": "列项",
                        "match": { "field_name": "荣誉列表" },
                        "reply_json": { "items": [{ "quote": "荣获先锋章" }] }
                      },
                      {
                        "call_kind": "列全核验",
                        "match": { "field_name": "荣誉列表" },
                        "reply_json": { "complete": true, "has_duplicate": false, "reason": "荣誉已列全" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "徽章名" },
                        "reply_json": { "found": true, "value": "先锋章", "quote": "先锋章" }
                      }
                    ]
                  }
                }
                """.formatted(finalizedJson, reselectReplyJson));
    }

    private static JsonNode findFieldSnap(JsonNode instSnap, String fieldIdent) {
        for (JsonNode f : instSnap.path("fields")) {
            if (fieldIdent.equals(f.path("field").asText())) {
                return f;
            }
        }
        throw new AssertionError("未在实例快照中找到字段: " + fieldIdent);
    }

    private static CapturedUnitRun captureRun(String capability, String requestJson) throws Exception {
        JsonNode req = MAPPER.readTree(requestJson);
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode resp = ctx.call(capability, req);
        assertThat(resp.has("ok")).as("预期基线运行返回 ok，实际为: " + resp).isTrue();
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        assertThat(UnitStateExpectation.forCapability(capability)
                .verify(req, resp, ctx.attachments())).isEmpty();
        return new CapturedUnitRun(
                capability,
                req,
                (ObjectNode) resp,
                (ObjectNode) states.get("before"),
                (ObjectNode) states.get("after")
        );
    }
}
