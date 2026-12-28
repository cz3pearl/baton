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
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.5（子目标 2/3）{@code unit.type_check} H2 全量 50 条验收用例、17 项错误码白名单守卫、
 * 第 0–3 层补充边界反例与零副作用测试（含全部 7 种 R6 内置定义复合实例、0 条 {@code type_checks} 类型、
 * {@code cache_hit = true} 引文定位失败留痕、{@code inst.position().length() > 512} {@code STORAGE_CONFLICT} 整单回滚、
 * 编程式 {@link UnitRuntimeService#typeCheck} 等价性），以及 {@link UnitStateExpectation} 10 项单点篡改反例测试。
 */
class UnitTypeCheckRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String ZERO_CHECK_TYPE_JSON = """
            {
              "identifier": "def/chk_ut/no_checks",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "无校验条目",
              "sentence": "标题{title}。",
              "fields": [
                {
                  "identifier": "title",
                  "name": "标题",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "标题文本"
                }
              ]
            }
            """;

    private static final String PAIR_CHECK_TYPE_JSON = """
            {
              "identifier": "def/chk_ut/pair",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "档位预算对",
              "params": [
                {
                  "identifier": "cap",
                  "name": "上限",
                  "quantity": "必填",
                  "type": "def/core/number"
                }
              ],
              "sentence": "档位{tier}预算{low}至{high}。",
              "fields": [
                {
                  "identifier": "tier",
                  "name": "档位",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "档位名称"
                },
                {
                  "identifier": "low",
                  "name": "下界",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "预算下界"
                },
                {
                  "identifier": "high",
                  "name": "上界",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "预算上界"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{low} 不高于 {high} 且 {high} 不高于 {$cap}"
                },
                {
                  "scope": "本身",
                  "form": "自然语言",
                  "content": "{tier} 与 {low} 档位匹配"
                }
              ]
            }
            """;

    private static final String R6_HOST_TYPE_JSON = """
            {
              "identifier": "def/chk_ut/r6_host",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "内置部件宿主",
              "sentence": "标{tags}，值定{vdef}，复定{cdef}。",
              "fields": [
                {
                  "identifier": "tags",
                  "name": "标签列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "type": "def/core/text",
                  "description": "标签清单"
                },
                {
                  "identifier": "vdef",
                  "name": "值类型定义",
                  "quantity": "必填",
                  "type": "def/core/value_type_def",
                  "description": "动态值定义"
                },
                {
                  "identifier": "cdef",
                  "name": "复合类型定义",
                  "quantity": "必填",
                  "type": "def/core/composite_type_def",
                  "description": "动态复合定义"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{tags} 不为空"
                }
              ]
            }
            """;

    // =========================================================================
    // 1. TC-RUN-CHK 全量 50 条封板用例（27 正例 / 23 反例）规范键序逐字节比对与十项强不变量核验
    // =========================================================================

    @Test
    void tcRunChkAll50CasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitTypeCheckRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-CHK.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-CHK");
        assertThat(group.cases()).hasSize(50);

        CaseRunner runner = CaseRunner.createDefault();
        int okCount = 0;
        int errorCount = 0;
        Set<UnitErrorCode> coveredErrors = new HashSet<>();

        for (CaseGroupFile.CaseItem item : group.cases()) {
            assertThat(item.capability()).isEqualTo(UnitCapabilities.TYPE_CHECK);
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();

            if (item.expect().has("ok")) {
                okCount++;
            } else {
                errorCount++;
                coveredErrors.add(UnitErrorCode.valueOf(item.expect().get("error").textValue()));
            }

            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出 JSON 对象键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(okCount).isEqualTo(27);
        assertThat(errorCount).isEqualTo(23);
        assertThat(coveredErrors)
                .hasSize(17)
                .containsExactlyInAnyOrderElementsOf(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_TYPE_CHECK));
    }

    // =========================================================================
    // 2. 17 项错误码白名单守卫、TypeCheckResult 不变量与第 0–3 层补充边界（含 7 种 R6 内置复合实例）
    // =========================================================================

    @Test
    void errorCodeWhitelistTypeCheckResultInvariantsAndLayer0To3SupplementaryBoundaries() throws Exception {
        // 2.1 UnitErrorCode 精确 17 项白名单守卫，拒绝 5 项字段级专属错误码与 null
        Set<UnitErrorCode> allowed = UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_TYPE_CHECK);
        assertThat(allowed)
                .hasSize(17)
                .containsExactlyInAnyOrder(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        UnitErrorCode.FORMAT_KEY_UNKNOWN,
                        UnitErrorCode.FORMAT_KEY_MISSING,
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        UnitErrorCode.INSTANCE_ID_INVALID,
                        UnitErrorCode.PARAM_BINDING_INVALID,
                        UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                        UnitErrorCode.INSTANCE_NOT_FOUND,
                        UnitErrorCode.INSTANCE_IMMUTABLE,
                        UnitErrorCode.CHECK_NOT_DECLARED,
                        UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                        UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        UnitErrorCode.MODEL_INSTANCE_DISABLED,
                        UnitErrorCode.FAKE_AI_NO_MATCH,
                        UnitErrorCode.AI_INVOCATION_FAILED,
                        UnitErrorCode.AI_OUTPUT_INVALID,
                        UnitErrorCode.STORAGE_CONFLICT
                )
                .doesNotContain(
                        UnitErrorCode.IDENTIFIER_INVALID,
                        UnitErrorCode.FIELD_NOT_DECLARED,
                        UnitErrorCode.FIELD_KIND_MISMATCH,
                        UnitErrorCode.FIELD_NOT_PENDING,
                        UnitErrorCode.DEPENDENCY_NOT_READY,
                        UnitErrorCode.PROBLEM_ID_INVALID,
                        UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                        UnitErrorCode.PROBLEM_NOT_FOUND
                );
        for (UnitErrorCode code : allowed) {
            assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_TYPE_CHECK, code)).isEqualTo(code);
        }
        for (UnitErrorCode forbidden : List.of(
                UnitErrorCode.IDENTIFIER_INVALID,
                UnitErrorCode.FIELD_NOT_DECLARED,
                UnitErrorCode.FIELD_KIND_MISMATCH,
                UnitErrorCode.FIELD_NOT_PENDING,
                UnitErrorCode.DEPENDENCY_NOT_READY,
                UnitErrorCode.PROBLEM_ID_INVALID,
                UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                UnitErrorCode.PROBLEM_NOT_FOUND
        )) {
            assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_TYPE_CHECK, forbidden))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_TYPE_CHECK, null))
                .isInstanceOf(IllegalStateException.class);

        // 2.2 TypeCheckResult.CheckItemResult 构造不变量
        assertThatThrownBy(() -> new TypeCheckResult.CheckItemResult(
                0, "def/a/b@1#类型校验1", "表达式", "通过", "成立", null, null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TypeCheckResult.CheckItemResult(
                1, "def/a/b@1#类型校验1", "表达式", "重试后通过", "成立", "p1", List.of("low"), null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TypeCheckResult.CheckItemResult(
                1, "def/a/b@1#类型校验1", "表达式", "重试后通过", "成立", "p1", null, true
        )).isInstanceOf(IllegalArgumentException.class);

        List<String> mutableRetried = new ArrayList<>(List.of("low"));
        TypeCheckResult.CheckItemResult validItem = new TypeCheckResult.CheckItemResult(
                1, "def/a/b@1#类型校验1", "表达式", "重试后通过", "成立", "p1", mutableRetried, true
        );
        mutableRetried.add("high");
        assertThat(validItem.retriedFields()).containsExactly("low");

        // 2.3 第 0 层顶层非对象与无 state 空对象 {}
        CapabilityRegistry registry = DefaultCapabilities.registry();
        for (JsonNode badTop : List.of(
                NF.nullNode(),
                NF.arrayNode(),
                NF.textNode("bad"),
                NF.numberNode(123),
                NF.booleanNode(true),
                NF.objectNode()
        )) {
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.TYPE_CHECK, badTop);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
            JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(CanonicalJsonPrinter.printJsonNode(states.get("before")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));
            assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                    .verify(badTop, resp, ctx.attachments())).isEmpty();
        }

        // 2.4 预置含全部 7 种 R6 内置定义/部件复合实例 + LIST_ITEM_LEAF 的非空状态，核对第 1–3 层补充边界及 after == before
        ObjectNode richR6State = buildRichR6AndLeafState();

        // 剥离 state 后空对象 {"state": richR6State} -> FORMAT_KEY_MISSING
        ObjectNode stateOnlyReq = NF.objectNode();
        stateOnlyReq.set("state", richR6State.deepCopy());
        assertErrorAndZeroSideEffects(registry, stateOnlyReq, "FORMAT_KEY_MISSING");

        // 直接属性值为 null / {} / [] -> FORMAT_STRUCTURE_INVALID
        for (JsonNode badAttrVal : List.of(NF.nullNode(), NF.objectNode(), NF.arrayNode())) {
            ObjectNode req = NF.objectNode();
            req.set("state", richR6State.deepCopy());
            req.put("instance_id", "r01");
            req.set("params", badAttrVal.deepCopy());
            req.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, req, "FORMAT_STRUCTURE_INVALID");
        }

        // 误传字段级键 field / enter_child / enter_children -> FORMAT_KEY_UNKNOWN
        for (String extraKey : List.of("field", "enter_child", "enter_children")) {
            ObjectNode req = NF.objectNode();
            req.set("state", richR6State.deepCopy());
            req.put("instance_id", "r01");
            req.put(extraKey, "tags");
            req.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, req, "FORMAT_KEY_UNKNOWN");
        }

        // check_index 负数、0、浮点数 1.5、布尔 true、字符串 "1"、超 32 位正整数 2147483648 -> FORMAT_VALUE_INVALID
        for (JsonNode badCheckIdx : List.of(
                NF.numberNode(-1),
                NF.numberNode(0),
                NF.numberNode(1.5),
                NF.booleanNode(true),
                NF.textNode("1"),
                NF.numberNode(2147483648L)
        )) {
            ObjectNode req = NF.objectNode();
            req.set("state", richR6State.deepCopy());
            req.put("instance_id", "r01");
            req.set("check_index", badCheckIdx);
            req.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, req, "FORMAT_VALUE_INVALID");
        }

        // 第 2 层 params 错误优先于 check_index 错误
        ObjectNode paramsBeforeCheckIdxReq = NF.objectNode();
        paramsBeforeCheckIdxReq.set("state", richR6State.deepCopy());
        paramsBeforeCheckIdxReq.put("instance_id", "r01");
        paramsBeforeCheckIdxReq.put("params", "not-an-object");
        paramsBeforeCheckIdxReq.put("check_index", -5);
        paramsBeforeCheckIdxReq.set("fake_ai", emptyFakeAiJson());
        assertErrorAndZeroSideEffects(registry, paramsBeforeCheckIdxReq, "PARAM_BINDING_INVALID");

        // 全部 7 种 R6 内置定义/部件复合实例 (r02..r08) 在第 3 层报 FORMAT_VALUE_INVALID 且 after == before
        for (String r6Id : List.of("r02", "r03", "r04", "r05", "r06", "r07", "r08")) {
            ObjectNode r6Req = NF.objectNode();
            r6Req.set("state", richR6State.deepCopy());
            r6Req.put("instance_id", r6Id);
            r6Req.set("fake_ai", emptyFakeAiJson());
            assertErrorAndZeroSideEffects(registry, r6Req, "FORMAT_VALUE_INVALID");
        }

        // LIST_ITEM_LEAF 叶子节点 (r09) 报 INSTANCE_NOT_FOUND 且 after == before
        ObjectNode leafReq = NF.objectNode();
        leafReq.set("state", richR6State.deepCopy());
        leafReq.put("instance_id", "r09");
        leafReq.set("fake_ai", emptyFakeAiJson());
        assertErrorAndZeroSideEffects(registry, leafReq, "INSTANCE_NOT_FOUND");
    }

    // =========================================================================
    // 3. 0 条 type_checks 类型行为与编程式 UnitRuntimeService.typeCheck 等价性
    // =========================================================================

    @Test
    void zeroTypeChecksTypeBehaviorAndProgrammaticTypeCheckEquivalence() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 3.1 目标静态复合类型声明了 0 条 type_checks
        ObjectNode zeroChecksState = (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/chk_ut/no_checks@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "标题：月度总结。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/chk_ut/no_checks@1",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "title",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "月度总结",
                            "source": { "kind": "原文", "materials": ["src/d1/4~7"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(ZERO_CHECK_TYPE_JSON));

        // 未传 check_index -> 返回 ok，check_results: [], problems: []
        ObjectNode zeroOkReq = NF.objectNode();
        zeroOkReq.set("state", zeroChecksState.deepCopy());
        zeroOkReq.put("instance_id", "r01");
        zeroOkReq.set("fake_ai", emptyFakeAiJson());
        CallContext zeroOkCtx = registry.newCallContext();
        JsonNode zeroOkResp = zeroOkCtx.call(UnitCapabilities.TYPE_CHECK, zeroOkReq);
        assertThat(zeroOkResp.has("ok")).isTrue();
        assertThat(zeroOkResp.path("ok").path("check_results")).isEmpty();
        assertThat(zeroOkResp.path("ok").path("problems")).isEmpty();
        assertThat(zeroOkResp.path("ok").path("instance").path("status").asText()).isEqualTo("处理中");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                .verify(zeroOkReq, zeroOkResp, zeroOkCtx.attachments())).isEmpty();

        // 传入 check_index: 1 -> 报 CHECK_NOT_DECLARED 且 after == before
        ObjectNode zeroOobReq = NF.objectNode();
        zeroOobReq.set("state", zeroChecksState.deepCopy());
        zeroOobReq.put("instance_id", "r01");
        zeroOobReq.put("check_index", 1);
        zeroOobReq.set("fake_ai", emptyFakeAiJson());
        assertErrorAndZeroSideEffects(registry, zeroOobReq, "CHECK_NOT_DECLARED");

        // 3.2 编程式 UnitRuntimeService.typeCheck(...) 缺省参数等价性与前置报错
        ObjectNode pairSeedState = (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/chk_ut/pair@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "A档预算初填300（更正为100）至200。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/chk_ut/pair@1",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "tier",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "A档",
                            "source": { "kind": "原文", "materials": ["src/d1/1~2"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "low",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "300",
                            "source": { "kind": "原文", "materials": ["src/d1/7~9"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "high",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "200",
                            "source": { "kind": "原文", "materials": ["src/d1/19~21"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(PAIR_CHECK_TYPE_JSON));

        String jsonOutputCanonical;
        try (H2SandboxDatabase sbJson = H2SandboxDatabase.open(true)) {
            UnitStateSeeder.seed(sbJson.dataSource(), pairSeedState, true, UnitCapabilities.TYPE_CHECK);
            UnitRuntimeService svcJson = new UnitRuntimeService(sbJson.dataSource());
            ObjectNode body = (ObjectNode) MAPPER.readTree("""
                    {
                      "instance_id": "r01",
                      "params": {
                        "cap": { "kind": "value", "value": "500" }
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          {
                            "call_kind": "抽取",
                            "match": { "field_name": "下界", "is_retry": true },
                            "reply_json": { "found": true, "value": "100", "quote": "100" }
                          },
                          {
                            "call_kind": "抽取",
                            "match": { "field_name": "上界", "is_retry": true },
                            "reply_json": { "found": true, "value": "200", "quote": "200" }
                          },
                          {
                            "call_kind": "类型校验（自然语言）",
                            "reply_json": { "conclusion": "是", "reason": "A档与下界100匹配" }
                          }
                        ]
                      }
                    }
                    """);
            TypeCheckResult resJson = svcJson.typeCheckFromJson(body, true);
            jsonOutputCanonical = CanonicalJsonPrinter.printJsonNode(UnitStateExporter.toTypeCheckResultJson(resJson));
        }

        try (H2SandboxDatabase sbProg = H2SandboxDatabase.open(true)) {
            UnitStateSeeder.seed(sbProg.dataSource(), pairSeedState, true, UnitCapabilities.TYPE_CHECK);
            UnitRuntimeService svcProg = new UnitRuntimeService(sbProg.dataSource());

            assertThatThrownBy(() -> svcProg.typeCheck("BAD_ID", null, null, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.INSTANCE_ID_INVALID));
            assertThatThrownBy(() -> svcProg.typeCheck(
                    "r01", Map.of("cap", NF.objectNode()), null, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.PARAM_BINDING_INVALID));
            assertThatThrownBy(() -> svcProg.typeCheck("r01", null, 0, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));
            assertThatThrownBy(() -> svcProg.typeCheck("r01", null, null, "bad model!", null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));
            assertThatThrownBy(() -> svcProg.typeCheck("r01", null, null, null, "bad prompt!", ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));

            Map<String, JsonNode> rawParams = Map.of(
                    "cap", MAPPER.readTree("{\"kind\":\"value\",\"value\":\"500\"}")
            );
            assertThatThrownBy(() -> svcProg.typeCheck("r01", rawParams, 3, null, null, ctx -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.CHECK_NOT_DECLARED));

            TypeCheckResult resProg = svcProg.typeCheck(
                    "r01",
                    rawParams,
                    null,
                    null,
                    null,
                    ctx -> {
                        assertThat(ctx.modelInstance()).isEqualTo("fake-default");
                        assertThat(ctx.promptVersion()).isEqualTo("v1");
                        if (ctx.callKind() == AiCallKind.EXTRACT) {
                            String fname = ctx.canonicalInput().path("field").path("name").asText();
                            if ("下界".equals(fname)) {
                                return new BackendReply.ReplyText("{\"found\":true,\"value\":\"100\",\"quote\":\"100\"}");
                            }
                            return new BackendReply.ReplyText("{\"found\":true,\"value\":\"200\",\"quote\":\"200\"}");
                        }
                        assertThat(ctx.callKind()).isEqualTo(AiCallKind.TYPE_CHECK_NL);
                        assertThat(ctx.instancePosition()).isEqualTo("inst/s1[r01]");
                        return new BackendReply.ReplyText("{\"conclusion\":\"是\",\"reason\":\"A档与下界100匹配\"}");
                    }
            );
            assertThat(resProg.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.toTypeCheckResultJson(resProg)))
                    .isEqualTo(jsonOutputCanonical);
        }
    }

    // =========================================================================
    // 4. cache_hit == true 引文定位失败留痕与 inst.position().length() > 512 整单原子回滚
    // =========================================================================

    @Test
    void cacheHitTrueQuoteVerificationFailureAndInstancePositionOver512AtomicRollback() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 4.1 cache_hit == true 命中预置 "类型校验（自然语言）" 缓存在当前素材下引文找不到或多处歧义 -> AI_OUTPUT_INVALID 留痕
        for (String docContent : List.of("当前素材不含原引文片段。", "第一处高档配额，第二处高档配额。")) {
            JsonNode req = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [%s],
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/chk_ut/pair@1", "status": "执行中" }
                        ],
                        "material_docs": [
                          { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "%s" }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/chk_ut/pair@1",
                            "status": "处理中",
                            "materials": [{ "position": "src/d1", "source": "上层传下" }],
                            "fields": [
                              {
                                "field": "tier", "quantity": "必填", "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "A档", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                              },
                              {
                                "field": "low", "quantity": "必填", "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "100", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                              },
                              {
                                "field": "high", "quantity": "必填", "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "200", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                              }
                            ]
                          }
                        ],
                        "ai_cache": [
                          {
                            "call_kind": "类型校验（自然语言）",
                            "input": {
                              "sentence": "档位{tier}预算{low}至{high}。",
                              "check_text": "{tier} 与 {low} 档位匹配",
                              "bindings": [
                                { "ref": "tier", "name": "档位", "value": "A档" },
                                { "ref": "low", "name": "下界", "value": "100" }
                              ]
                            },
                            "output": {
                              "conclusion": "否",
                              "involved_fields": ["tier", "low"],
                              "evidence_quotes": ["高档配额"],
                              "reason": "A档不应低于200"
                            }
                          }
                        ]
                      },
                      "instance_id": "r01",
                      "params": {
                        "cap": { "kind": "value", "value": "500" }
                      },
                      "check_index": 2,
                      "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                    }
                    """.formatted(PAIR_CHECK_TYPE_JSON, docContent));

            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.TYPE_CHECK, req);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"AI_OUTPUT_INVALID\"}"));
            JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            JsonNode before = states.get("before");
            JsonNode after = states.get("after");
            assertThat(after.get("ai_cache")).isEqualTo(before.get("ai_cache"));
            assertThat(after.get("ai_call_logs")).hasSize(1);
            JsonNode log = after.get("ai_call_logs").get(0);
            assertThat(log.get("call_kind").textValue()).isEqualTo("类型校验（自然语言）");
            assertThat(log.get("cache_hit").booleanValue()).isTrue();
            assertThat(log.get("status").textValue()).isEqualTo("FAILED");
            assertThat(log.get("error_message").textValue()).isEqualTo("AI_OUTPUT_INVALID");
            assertThat(log.get("instance_position").textValue()).isEqualTo("inst/s1[r01]");
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                    .verify(req, resp, ctx.attachments())).isEmpty();
        }

        // 4.2 深层嵌套复合子实例 inst.position() 恰好 512 字符成功 vs 513 字符前置抛 STORAGE_CONFLICT 整单回滚
        //     （同轮第 1 条表达式矛盾已局部重抽写问题与缓存，第 2 条自然语言类型校验在 513 字符处触发整单回滚）
        ObjectNode req512 = buildDeepPositionTypeCheckRequest(512);
        CallContext ctx512 = registry.newCallContext();
        JsonNode resp512 = ctx512.call(UnitCapabilities.TYPE_CHECK, req512);
        assertThat(resp512.has("ok")).as("512 字符实例位置必须成功: " + resp512).isTrue();
        String pos512 = resp512.path("ok").path("instance").path("position").asText();
        assertThat(pos512).hasSize(512);
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                .verify(req512, resp512, ctx512.attachments())).isEmpty();

        ObjectNode req513 = buildDeepPositionTypeCheckRequest(513);
        CallContext ctx513 = registry.newCallContext();
        JsonNode resp513 = ctx513.call(UnitCapabilities.TYPE_CHECK, req513);
        assertThat(resp513).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
        JsonNode states513 = ctx513.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(CanonicalJsonPrinter.printJsonNode(states513.get("after")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(states513.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                .verify(req513, resp513, ctx513.attachments())).isEmpty();

        // 直调编程式接口验证后端在 513 字符处完全未被调用，且前序表达式写库整单回滚
        try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
            UnitStateSeeder.seed(sb.dataSource(), req513.get("state"), true, UnitCapabilities.TYPE_CHECK);
            ObjectNode before = UnitStateExporter.read(sb.dataSource());
            UnitRuntimeService svc = new UnitRuntimeService(sb.dataSource());
            AtomicInteger nlCalls = new AtomicInteger();
            assertThatThrownBy(() -> svc.typeCheck(
                    req513.get("instance_id").textValue(),
                    null,
                    null,
                    null,
                    null,
                    aiCtx -> {
                        nlCalls.incrementAndGet();
                        return new BackendReply.ReplyText("{\"conclusion\":\"是\",\"reason\":\"通过\"}");
                    }
            ))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.STORAGE_CONFLICT));
            assertThat(nlCalls.get()).isZero();
            assertThat(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.read(sb.dataSource())))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));
        }
    }

    // =========================================================================
    // 5. UnitStateExpectation 10 项独立单点篡改负向证明力测试矩阵
    // =========================================================================

    private record CapturedTypeCheckRun(
            JsonNode input,
            ObjectNode response,
            ObjectNode before,
            ObjectNode after
    ) {
        Optional<RunStateExpectation.Mismatch> verifyBaseline() {
            return UnitStateExpectation.verify(UnitCapabilities.TYPE_CHECK, input, response, before, after);
        }
    }

    private record TamperCase(String label, Supplier<Optional<String>> verifier) {
    }

    @Test
    void unitStateExpectationDetectsAll10SinglePointTypeCheckTamperings() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitTypeCheckRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-CHK.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        Map<String, CaseGroupFile.CaseItem> byId = new java.util.LinkedHashMap<>();
        for (CaseGroupFile.CaseItem c : group.cases()) {
            byId.put(c.id(), c);
        }

        // 基线 A：TC-RUN-CHK-001（check 1 表达式通过，check 2..4 暂缓）
        CapturedTypeCheckRun deferredAndExprPassRun = captureCaseRun(byId.get("TC-RUN-CHK-001"));
        assertThat(deferredAndExprPassRun.verifyBaseline()).isEmpty();

        // 基线 B：TC-RUN-CHK-008（自然语言类型校验通过）
        CapturedTypeCheckRun nlPassRun = captureCaseRun(byId.get("TC-RUN-CHK-008"));
        assertThat(nlPassRun.verifyBaseline()).isEmpty();

        // 基线 C：TC-RUN-CHK-015（check_index: 2，表达式局部重抽通过 status="重试后通过"，retry_resolved=true）
        CapturedTypeCheckRun retryResolvedRun = captureCaseRun(byId.get("TC-RUN-CHK-015"));
        assertThat(retryResolvedRun.verifyBaseline()).isEmpty();

        // 基线 D：TC-RUN-CHK-019（check_index: 2，局部重抽失败 status="未通过（待引导）"，带 retried_fields + retry_resolved=false，新增 p1 与 p2）
        CapturedTypeCheckRun retryFailedRun = captureCaseRun(byId.get("TC-RUN-CHK-019"));
        assertThat(retryFailedRun.verifyBaseline()).isEmpty();

        List<TamperCase> tamperCases = new ArrayList<>();

        // ① 打乱 ok 顶层三键顺序 ["instance", "problems", "check_results"]
        tamperCases.add(new TamperCase("01-ok-top-keys-scrambled", () -> {
            JsonNode origOk = retryResolvedRun.response().get("ok");
            ObjectNode badOk = NF.objectNode();
            badOk.set("instance", origOk.get("instance").deepCopy());
            badOk.set("problems", origOk.get("problems").deepCopy());
            badOk.set("check_results", origOk.get("check_results").deepCopy());
            ObjectNode badResp = NF.objectNode();
            badResp.set("ok", badOk);
            assertThat(JsonResultComparator.equalsStrict(retryResolvedRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryResolvedRun.input(),
                    badResp,
                    retryResolvedRun.before(),
                    retryResolvedRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ② 打乱 ok.check_results[0] 内部键序（将 problem_id 放到 eval_result 之前）
        tamperCases.add(new TamperCase("02-check-result-item-keys-scrambled", () -> {
            ObjectNode badResp = retryResolvedRun.response().deepCopy();
            JsonNode origCr = badResp.path("ok").path("check_results").get(0);
            ObjectNode scrambledCr = NF.objectNode();
            scrambledCr.put("check_index", origCr.get("check_index").intValue());
            scrambledCr.put("at", origCr.get("at").textValue());
            scrambledCr.put("form", origCr.get("form").textValue());
            scrambledCr.put("status", origCr.get("status").textValue());
            scrambledCr.put("problem_id", origCr.get("problem_id").textValue());
            scrambledCr.put("eval_result", origCr.get("eval_result").textValue());
            scrambledCr.set("retried_fields", origCr.get("retried_fields").deepCopy());
            scrambledCr.put("retry_resolved", origCr.get("retry_resolved").booleanValue());
            ((ArrayNode) badResp.path("ok").get("check_results")).set(0, scrambledCr);
            assertThat(JsonResultComparator.equalsStrict(retryResolvedRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryResolvedRun.input(),
                    badResp,
                    retryResolvedRun.before(),
                    retryResolvedRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ③ 在 after.allocated_ids 中伪造新增 1 个标识 "r99"（违反零标识消耗守恒）
        tamperCases.add(new TamperCase("03-forged-new-allocated-id", () -> {
            ObjectNode badAfter = retryResolvedRun.after().deepCopy();
            ((ArrayNode) badAfter.get("allocated_ids")).add("r99");
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryResolvedRun.input(),
                    retryResolvedRun.response(),
                    retryResolvedRun.before(),
                    badAfter
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ④ 将 ok.instance（同步 after.instances）的 status 篡改为 "已完成"（违反不变量 7）
        tamperCases.add(new TamperCase("04-target-instance-newly-completed", () -> {
            ObjectNode badAfter = nlPassRun.after().deepCopy();
            ObjectNode badResp = nlPassRun.response().deepCopy();
            String targetId = badResp.path("ok").path("instance").path("instance_id").asText();
            ((ObjectNode) badResp.path("ok").path("instance")).put("status", "已完成");
            for (JsonNode instNode : badAfter.get("instances")) {
                if (targetId.equals(instNode.path("instance_id").asText())) {
                    ((ObjectNode) instNode).put("status", "已完成");
                }
            }
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    nlPassRun.input(),
                    badResp,
                    nlPassRun.before(),
                    badAfter
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑤ 在 status == "暂缓" 的条目上伪造塞入 "eval_result": "成立"
        tamperCases.add(new TamperCase("05-deferred-item-has-eval-result", () -> {
            ObjectNode badResp = deferredAndExprPassRun.response().deepCopy();
            ObjectNode deferredCr = (ObjectNode) badResp.path("ok").path("check_results").get(1);
            assertThat(deferredCr.path("status").asText()).isEqualTo("暂缓");
            deferredCr.put("eval_result", "成立");
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    deferredAndExprPassRun.input(),
                    badResp,
                    deferredAndExprPassRun.before(),
                    deferredAndExprPassRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑥ 在 form == "自然语言", status == "通过" 的条目上伪造塞入 "eval_result": "成立"
        tamperCases.add(new TamperCase("06-nl-pass-item-has-eval-result", () -> {
            ObjectNode badResp = nlPassRun.response().deepCopy();
            ObjectNode nlCr = (ObjectNode) badResp.path("ok").path("check_results").get(0);
            assertThat(nlCr.path("form").asText()).isEqualTo("自然语言");
            assertThat(nlCr.path("status").asText()).isEqualTo("通过");
            nlCr.put("eval_result", "成立");
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    nlPassRun.input(),
                    badResp,
                    nlPassRun.before(),
                    nlPassRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑦ 在 status == "重试后通过" 的条目上将 "retry_resolved" 篡改为 false
        tamperCases.add(new TamperCase("07-retry-passed-with-retry-resolved-false", () -> {
            ObjectNode badResp = retryResolvedRun.response().deepCopy();
            ObjectNode cr = (ObjectNode) badResp.path("ok").path("check_results").get(0);
            assertThat(cr.path("status").asText()).isEqualTo("重试后通过");
            cr.put("retry_resolved", false);
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryResolvedRun.input(),
                    badResp,
                    retryResolvedRun.before(),
                    retryResolvedRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑧ 在 status == "未通过（待引导）" 带局部重抽记录的条目上仅删去 "retry_resolved" 留下孤立 "retried_fields"
        tamperCases.add(new TamperCase("08-awaiting-guide-isolated-retried-fields", () -> {
            ObjectNode badResp = retryFailedRun.response().deepCopy();
            ObjectNode cr = (ObjectNode) badResp.path("ok").path("check_results").get(0);
            assertThat(cr.path("status").asText()).isEqualTo("未通过（待引导）");
            assertThat(cr.has("retried_fields")).isTrue();
            cr.remove("retry_resolved");
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryFailedRun.input(),
                    badResp,
                    retryFailedRun.before(),
                    retryFailedRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑨ 传入 check_index: 2 时篡改 ok.check_results[0].check_index 为 1
        tamperCases.add(new TamperCase("09-check-index-mismatch-with-input", () -> {
            ObjectNode badResp = retryResolvedRun.response().deepCopy();
            assertThat(retryResolvedRun.input().path("check_index").intValue()).isEqualTo(2);
            ObjectNode cr = (ObjectNode) badResp.path("ok").path("check_results").get(0);
            cr.put("check_index", 1);
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryResolvedRun.input(),
                    badResp,
                    retryResolvedRun.before(),
                    retryResolvedRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑩ 篡改 ok.problems 顺序（交换新增的 [p1, p2] 为 [p2, p1]，违反不变量 9 新增问题切片一致性）
        tamperCases.add(new TamperCase("10-ok-problems-order-tampered", () -> {
            ObjectNode badResp = retryFailedRun.response().deepCopy();
            ArrayNode probs = (ArrayNode) badResp.path("ok").get("problems");
            assertThat(probs).hasSize(2);
            JsonNode p1 = probs.get(0).deepCopy();
            JsonNode p2 = probs.get(1).deepCopy();
            probs.removeAll();
            probs.add(p2);
            probs.add(p1);
            return UnitStateExpectation.verify(
                    UnitCapabilities.TYPE_CHECK,
                    retryFailedRun.input(),
                    badResp,
                    retryFailedRun.before(),
                    retryFailedRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        assertThat(tamperCases).hasSize(10);
        for (TamperCase tc : tamperCases) {
            Optional<String> detected = tc.verifier().get();
            assertThat(detected)
                    .as("单点篡改 [" + tc.label() + "] 必须被 UnitStateExpectation 精准检出")
                    .isPresent();
            assertThat(detected.get()).isNotBlank();
        }
    }

    // =========================================================================
    // 内部测试辅助
    // =========================================================================

    private static CapturedTypeCheckRun captureCaseRun(CaseGroupFile.CaseItem caseItem) {
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.TYPE_CHECK, caseItem.input());
        assertThat(resp.has("ok")).isTrue();
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        return new CapturedTypeCheckRun(
                caseItem.input(),
                (ObjectNode) resp,
                (ObjectNode) states.get("before"),
                (ObjectNode) states.get("after")
        );
    }

    private static void assertErrorAndZeroSideEffects(
            CapabilityRegistry registry,
            ObjectNode req,
            String expectedErrorCode
    ) throws Exception {
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.TYPE_CHECK, req);
        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedErrorCode + "\"}"));
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.TYPE_CHECK)
                .verify(req, resp, ctx.attachments())).isEmpty();
    }

    private static JsonNode emptyFakeAiJson() throws Exception {
        return MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}");
    }

    private static ObjectNode buildRichR6AndLeafState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06", "r07", "r08", "r09"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/chk_ut/r6_host@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "内置部件与叶子节点边界测试文档。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/chk_ut/r6_host@1",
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
                              "source": { "kind": "原文", "materials": ["src/d1/1~2"] },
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
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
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
                        { "field": "readable_name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "扩展项", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "动态扩展条目", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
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
                        { "field": "sentence", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "扩展{ext_code}。", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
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
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_ctx", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "上下文", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "必填", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } }
                      ]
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
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "ext_code", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "扩展编码", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "列表", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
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
                        { "field": "type", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "ref_target", "quantity": "可选", "status": "已确认" },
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
                        },
                        { "field": "description", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "编码说明", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "field_checks", "quantity": "列表", "status": "已确认", "items": [] }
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
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "scope", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "整体", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "form", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "自然语言", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "content", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "整体语义自洽", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r07",
                      "execution_id": "r01",
                      "type": "def/core/list_spec",
                      "parent_instance_id": "r05",
                      "parent_field": "list_spec",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "min_items", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "1", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "max_items", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "5", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r08",
                      "execution_id": "r01",
                      "type": "def/core/argument",
                      "parent_instance_id": "r05",
                      "parent_field": "arguments",
                      "item_seq": 1,
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "param", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_ctx", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } },
                        { "field": "value", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{$p_ctx}", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" } }
                      ]
                    }
                  ]
                }
                """.formatted(R6_HOST_TYPE_JSON));
    }

    /**
     * 构造使末层子实例 {@code inst.position()} 精确等于 {@code targetPositionLength}（512 或 513）的嵌套静态复合链请求：
     * 末层子实例包含第 1 条表达式类型校验（通过）与第 2 条自然语言类型校验（以实例自身位置 {@code inst.position()} 写 {@code ai_call_log}）。
     */
    static ObjectNode buildDeepPositionTypeCheckRequest(int targetPositionLength) throws Exception {
        // 链结构：inst/<stage>[r01]/<f1>[r02]/.../<f8>[r09]
        // 8 段 "/<56>[r0X]" = 8 * (1 + 56 + 5) = 496；根前缀 "inst/" (5) + stage + "[r01]" (5) = 10 + stage.length()
        // 故 stage.length() = targetPositionLength - 506（512 -> 6，513 -> 7，均 <= 64）
        int depth = 8;
        int fieldLen = 56;
        String fieldIdent = "f" + "a".repeat(fieldLen - 1);
        int stageLen = targetPositionLength - (depth * (1 + fieldLen + 5)) - 10;
        assertThat(stageLen).isBetween(1, 64);
        String stage = "s" + "b".repeat(stageLen - 1);

        ObjectNode state = NF.objectNode();
        ArrayNode finalized = state.putArray("finalized");

        // 叶子复合类型 def/deep_tc/leaf@1
        ObjectNode leafType = finalized.addObject();
        leafType.put("identifier", "def/deep_tc/leaf");
        leafType.put("version", 1);
        leafType.put("upgrade_reason", "自身修改");
        leafType.put("name", "深层叶节点");
        leafType.put("sentence", "基数为{base}配额为{derived}。");
        ArrayNode leafFields = leafType.putArray("fields");
        leafFields.addObject()
                .put("identifier", "base")
                .put("name", "基数")
                .put("quantity", "必填")
                .put("type", "def/core/number")
                .put("description", "核对基数");
        leafFields.addObject()
                .put("identifier", "derived")
                .put("name", "配额")
                .put("quantity", "必填")
                .put("type", "def/core/number")
                .put("description", "基于{base}换算的配额");
        ArrayNode leafChecks = leafType.putArray("type_checks");
        leafChecks.addObject()
                .put("scope", "本身")
                .put("form", "表达式")
                .put("content", "{base} 不高于 300");
        leafChecks.addObject()
                .put("scope", "本身")
                .put("form", "自然语言")
                .put("content", "{derived} 符合业务深层配额要求");

        // 自底向上定义 wrap_8 .. wrap_1（wrap_8 引用 leaf@1，wrap_i 引用 wrap_{i+1}@1）
        for (int level = depth; level >= 1; level--) {
            String childType = (level == depth)
                    ? "def/deep_tc/leaf@1"
                    : ("def/deep_tc/wrap_" + (level + 1) + "@1");
            ObjectNode wrap = finalized.addObject();
            wrap.put("identifier", "def/deep_tc/wrap_" + level);
            wrap.put("version", 1);
            wrap.put("upgrade_reason", "自身修改");
            wrap.put("name", "包装层" + level);
            wrap.put("sentence", "下层{" + fieldIdent + "}。");
            wrap.putArray("fields").addObject()
                    .put("identifier", fieldIdent)
                    .put("name", "子节点" + level)
                    .put("quantity", "必填")
                    .put("type", childType);
        }

        ArrayNode allocIds = state.putArray("allocated_ids");
        for (int i = 1; i <= depth + 1; i++) {
            allocIds.add(String.format("r%02d", i));
        }

        state.putArray("executions").addObject()
                .put("execution_id", "r01")
                .put("stage", stage)
                .put("entry_type", "def/deep_tc/wrap_1@1")
                .put("status", "执行中");

        state.putArray("material_docs").addObject()
                .put("execution_id", "r01")
                .put("doc", "src/d1")
                .put("source", "原始数据")
                .put("content", "初值200，配额50。");

        ArrayNode instances = state.putArray("instances");
        for (int level = 1; level <= depth; level++) {
            String curId = String.format("r%02d", level);
            String childId = String.format("r%02d", level + 1);
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", curId);
            inst.put("execution_id", "r01");
            inst.put("type", "def/deep_tc/wrap_" + level + "@1");
            if (level > 1) {
                inst.put("parent_instance_id", String.format("r%02d", level - 1));
                inst.put("parent_field", fieldIdent);
            }
            inst.put("status", "处理中");
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            ObjectNode fSnap = inst.putArray("fields").addObject();
            fSnap.put("field", fieldIdent);
            fSnap.put("quantity", "必填");
            fSnap.put("status", "已确认");
            ObjectNode res = fSnap.putObject("result");
            res.put("value_kind", "下层实例");
            res.put("child_instance_id", childId);
            ObjectNode src = res.putObject("source");
            src.put("kind", "原文");
            src.putArray("materials").add("src/d1");
            res.put("status", "已确认");
        }

        String leafId = String.format("r%02d", depth + 1);
        ObjectNode leafInst = instances.addObject();
        leafInst.put("instance_id", leafId);
        leafInst.put("execution_id", "r01");
        leafInst.put("type", "def/deep_tc/leaf@1");
        leafInst.put("parent_instance_id", String.format("r%02d", depth));
        leafInst.put("parent_field", fieldIdent);
        leafInst.put("status", "处理中");
        leafInst.putArray("materials").addObject()
                .put("position", "src/d1")
                .put("source", "上层传下");
        ArrayNode leafInstFields = leafInst.putArray("fields");
        ObjectNode baseField = leafInstFields.addObject();
        baseField.put("field", "base");
        baseField.put("quantity", "必填");
        baseField.put("status", "已确认");
        ObjectNode baseRes = baseField.putObject("result");
        baseRes.put("value_kind", "字面量");
        baseRes.put("value", "200");
        ObjectNode baseSrc = baseRes.putObject("source");
        baseSrc.put("kind", "原文");
        baseSrc.putArray("materials").add("src/d1/3~5");
        baseRes.put("status", "已确认");

        ObjectNode derivedField = leafInstFields.addObject();
        derivedField.put("field", "derived");
        derivedField.put("quantity", "必填");
        derivedField.put("status", "已确认");
        ObjectNode derivedRes = derivedField.putObject("result");
        derivedRes.put("value_kind", "字面量");
        derivedRes.put("value", "50");
        ObjectNode derivedSrc = derivedRes.putObject("source");
        derivedSrc.put("kind", "原文");
        derivedSrc.putArray("materials").add("src/d1/9~10");
        derivedRes.put("status", "已确认");

        ObjectNode req = NF.objectNode();
        req.set("state", state);
        req.put("instance_id", leafId);
        req.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "类型校验（自然语言）",
                      "reply_json": { "conclusion": "是", "reason": "配额50符合深层配额要求" }
                    }
                  ]
                }
                """));
        return req;
    }
}
