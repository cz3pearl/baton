package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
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
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.6（子目标 2/3）{@code unit.regenerate} H2 全量 49 条验收用例、18 项错误码白名单守卫、
 * 第 0–3 层边界反例与完整 10 键非空库字节级零副作用（含全部 7 种 R6 内置定义复合实例、预置日志缺失抛
 * {@link StateRejectedException} / {@link CapabilityInputException}、编程式默认参数）、
 * 历史作废痕迹不可篡改（{@code R2}）、中途 AI 失败 {@code G2} 守恒、{@code STORAGE_CONFLICT} 整单原子回滚，
 * 以及 {@link UnitStateExpectation} 单点篡改负向证明力测试矩阵。
 */
class UnitRegenerateRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String R6_REGEN_HOST_TYPE_JSON = """
            {
              "identifier": "def/regen_ut/r6_host",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "重新生成边界宿主",
              "params": [
                {
                  "identifier": "cap",
                  "name": "上限",
                  "quantity": "可选",
                  "type": "def/core/number"
                }
              ],
              "sentence": "标{tags}，值定{vdef}，复定{cdef}[，额{amount} | ，无额]。",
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
                },
                {
                  "identifier": "amount",
                  "name": "配额",
                  "quantity": "可选",
                  "type": "def/core/number",
                  "description": "可选配额"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{tags} 不为空 且 ({$cap} 为空 或 {$cap} 不低于 0)"
                }
              ]
            }
            """;

    private static final String R2_LEAF_TYPE_JSON = """
            {
              "identifier": "def/regen_ut/r2_leaf",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "底层叶项",
              "sentence": "叶值{code}。",
              "fields": [
                {
                  "identifier": "code",
                  "name": "叶编码",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "底层叶编码"
                }
              ]
            }
            """;

    private static final String R2_BOX_TYPE_JSON = """
            {
              "identifier": "def/regen_ut/r2_box",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "中层单元",
              "sentence": "中值{val}含{sub_leaf}。",
              "fields": [
                {
                  "identifier": "val",
                  "name": "单元数值",
                  "quantity": "必填",
                  "type": "def/core/number",
                  "description": "中层数值"
                },
                {
                  "identifier": "sub_leaf",
                  "name": "子叶项",
                  "quantity": "必填",
                  "type": "def/regen_ut/r2_leaf@1",
                  "description": "下挂叶实例"
                }
              ]
            }
            """;

    private static final String R2_DOWNSTREAM_TYPE_JSON = """
            {
              "identifier": "def/regen_ut/r2_down",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "下游消费项",
              "params": [
                {
                  "identifier": "boxes_in",
                  "name": "上游单元列表",
                  "quantity": "列表",
                  "type": "def/regen_ut/r2_box@1"
                }
              ],
              "sentence": "下游名{dname}。",
              "fields": [
                {
                  "identifier": "dname",
                  "name": "下游名称",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "受上游列表约束的下游名称"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{$boxes_in} 不为空"
                }
              ]
            }
            """;

    private static final String R2_ROOT_TYPE_JSON = """
            {
              "identifier": "def/regen_ut/r2_root",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "传播根宿主",
              "sentence": "主列表{boxes}，下游复合{down_comp}，下游引用{down_refs}。",
              "fields": [
                {
                  "identifier": "boxes",
                  "name": "主单元列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "type": "def/regen_ut/r2_box@1",
                  "description": "主复合子单元列表"
                },
                {
                  "identifier": "down_comp",
                  "name": "下游复合",
                  "quantity": "必填",
                  "type": "def/regen_ut/r2_down@1",
                  "arguments": [
                    { "param": "boxes_in", "value": "{boxes}" }
                  ],
                  "description": "传参依赖boxes的下游复合子实例"
                },
                {
                  "identifier": "down_refs",
                  "name": "下游引用列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "ref_target": "boxes",
                  "description": "引用依赖boxes的下游引用列表"
                }
              ]
            }
            """;

    // =========================================================================
    // 1. TC-RUN-REGEN 全量 49 条封板用例（23 正例 / 26 反例）逐字节键序核对与不变量核验
    // =========================================================================

    @Test
    void tcRunRegenAll49CasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group = loadTcRunRegenGroup();
        assertThat(group.group()).isEqualTo("TC-RUN-REGEN");
        assertThat(group.cases()).hasSize(49);

        CaseRunner runner = CaseRunner.createDefault();
        int okCount = 0;
        int errorCount = 0;
        Set<UnitErrorCode> coveredErrors = new HashSet<>();

        for (CaseGroupFile.CaseItem item : group.cases()) {
            assertThat(item.capability()).isEqualTo(UnitCapabilities.REGENERATE);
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

        assertThat(okCount).isEqualTo(23);
        assertThat(errorCount).isEqualTo(26);
        assertThat(coveredErrors)
                .hasSize(18)
                .containsExactlyInAnyOrderElementsOf(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_REGENERATE));
    }

    // =========================================================================
    // 2. 18 项错误码白名单守卫、第 0–3 层边界反例与完整 10 键非空库零副作用、预置日志缺失与编程式默认参数
    // =========================================================================

    @Test
    void errorCodeWhitelistLayer0To3BoundariesOnFull10KeyStateMissingPresetLogsAndProgrammaticDefaults()
            throws Exception {
        // 2.1 UnitErrorCode.CAP_REGENERATE 精确 18 项白名单守卫，拒绝 7 项非本能力错误码与 null
        Set<UnitErrorCode> allowed = UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_REGENERATE);
        assertThat(allowed)
                .hasSize(18)
                .containsExactlyInAnyOrder(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        UnitErrorCode.FORMAT_KEY_UNKNOWN,
                        UnitErrorCode.FORMAT_KEY_MISSING,
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        UnitErrorCode.INSTANCE_ID_INVALID,
                        UnitErrorCode.PROBLEM_ID_INVALID,
                        UnitErrorCode.PARAM_BINDING_INVALID,
                        UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                        UnitErrorCode.INSTANCE_NOT_FOUND,
                        UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                        UnitErrorCode.PROBLEM_NOT_FOUND,
                        UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                        UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        UnitErrorCode.MODEL_INSTANCE_DISABLED,
                        UnitErrorCode.FAKE_AI_NO_MATCH,
                        UnitErrorCode.AI_INVOCATION_FAILED,
                        UnitErrorCode.AI_OUTPUT_INVALID,
                        UnitErrorCode.STORAGE_CONFLICT
                )
                .doesNotContain(
                        UnitErrorCode.INSTANCE_IMMUTABLE,
                        UnitErrorCode.IDENTIFIER_INVALID,
                        UnitErrorCode.FIELD_NOT_DECLARED,
                        UnitErrorCode.FIELD_KIND_MISMATCH,
                        UnitErrorCode.FIELD_NOT_PENDING,
                        UnitErrorCode.DEPENDENCY_NOT_READY,
                        UnitErrorCode.CHECK_NOT_DECLARED
                );
        for (UnitErrorCode code : allowed) {
            assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REGENERATE, code)).isEqualTo(code);
        }
        for (UnitErrorCode forbidden : List.of(
                UnitErrorCode.INSTANCE_IMMUTABLE,
                UnitErrorCode.IDENTIFIER_INVALID,
                UnitErrorCode.FIELD_NOT_DECLARED,
                UnitErrorCode.FIELD_KIND_MISMATCH,
                UnitErrorCode.FIELD_NOT_PENDING,
                UnitErrorCode.DEPENDENCY_NOT_READY,
                UnitErrorCode.CHECK_NOT_DECLARED
        )) {
            assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REGENERATE, forbidden))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REGENERATE, null))
                .isInstanceOf(IllegalStateException.class);

        // 2.2 RegenerateResult 紧凑构造器不变量与防御性不可变拷贝
        assertThatThrownBy(() -> new RegenerateResult(false, null, List.of(), List.of(), -1, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegenerateResult(true, null, List.of(), List.of(), 0, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegenerateResult(true, "   ", List.of(), List.of(), 0, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegenerateResult(false, "r02", List.of(), List.of(), 0, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegenerateResult(
                false, null, List.of("r01"), List.of(), 0, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegenerateResult(
                false,
                null,
                List.of(),
                List.of(new RegenerateResult.RegeneratedFieldEntry("r01", "f", "inst/s[r01]/f", "起点换绑", "已确认")),
                0,
                List.of(),
                List.of()
        )).isInstanceOf(IllegalArgumentException.class);

        List<String> mutableVoided = new ArrayList<>(List.of("r01"));
        RegenerateResult immutableRes = new RegenerateResult(
                true, "r02", mutableVoided, List.of(), 0, List.of(), List.of()
        );
        mutableVoided.add("r99");
        assertThat(immutableRes.voidedIds()).containsExactly("r01");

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
            JsonNode resp = ctx.call(UnitCapabilities.REGENERATE, badTop);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
            JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(CanonicalJsonPrinter.printJsonNode(states.get("before")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));
            assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                    .verify(badTop, resp, ctx.attachments())).isEmpty();
        }

        // 2.4 预置完整 10 键非空第 B 级状态（含全部 7 种 R6 内置定义复合实例 + LIST_ITEM_LEAF + 已作废实例 + 无素材实例）
        ObjectNode full10KeyState = buildFull10KeyNonEmptyR6State();
        assertThat(full10KeyState.size()).isEqualTo(10);
        for (String k : List.of(
                "finalized", "designs", "allocated_ids", "executions", "material_docs",
                "instances", "problems", "model_instances", "ai_cache", "ai_call_logs"
        )) {
            assertThat(full10KeyState.has(k)).as("必须包含非空键 " + k).isTrue();
            assertThat(full10KeyState.get(k).isEmpty()).as("切片 " + k + " 必须非空").isFalse();
        }

        // 仅含 state 的请求 {"state": full10KeyState} -> 剥离后缺必填键报 FORMAT_KEY_MISSING
        ObjectNode stateOnlyReq = NF.objectNode();
        stateOnlyReq.set("state", full10KeyState.deepCopy());
        assertErrorAndZeroSideEffects(registry, stateOnlyReq, "FORMAT_KEY_MISSING");

        // 第 1 层 ① 优先于 ② 与 ③：直接属性值为 null / {} / []（即使同时带未知键与缺必填键）-> FORMAT_STRUCTURE_INVALID
        for (JsonNode badAttrVal : List.of(NF.nullNode(), NF.objectNode(), NF.arrayNode())) {
            ObjectNode req = NF.objectNode();
            req.set("state", full10KeyState.deepCopy());
            req.put("target_instance_id", "r01");
            req.set("root_params", badAttrVal.deepCopy());
            req.put("unknown_extra", "x");
            assertErrorAndZeroSideEffects(registry, req, "FORMAT_STRUCTURE_INVALID");
        }

        // 第 1 层 ② 优先于 ③：带未知键（如误传 instance_id / check_index）且缺必填键 -> FORMAT_KEY_UNKNOWN
        for (String extraKey : List.of("instance_id", "check_index", "field")) {
            ObjectNode req = NF.objectNode();
            req.set("state", full10KeyState.deepCopy());
            req.put(extraKey, "r01");
            assertErrorAndZeroSideEffects(registry, req, "FORMAT_KEY_UNKNOWN");
        }

        // 第 1 层 ③ 优先于第 2 层：缺任一必填键且已给键词法错误 -> FORMAT_KEY_MISSING
        ObjectNode missingFakeAiReq = NF.objectNode();
        missingFakeAiReq.set("state", full10KeyState.deepCopy());
        missingFakeAiReq.put("target_instance_id", "BAD_ID");
        missingFakeAiReq.put("trigger", "非法触发");
        assertErrorAndZeroSideEffects(registry, missingFakeAiReq, "FORMAT_KEY_MISSING");

        // 第 2 层 ①->⑦ 同层左起优先级抢占：
        // ① target_instance_id 优先于 trigger
        ObjectNode badIdReq = baseRegenReq(full10KeyState, "BAD_ID", "非法触发");
        assertErrorAndZeroSideEffects(registry, badIdReq, "INSTANCE_ID_INVALID");

        // ② trigger 优先于 reason / previous_problem_id
        ObjectNode badTriggerReq = baseRegenReq(full10KeyState, "r01", "自动重建");
        badTriggerReq.put("reason", "含\"引号\"非法原因");
        badTriggerReq.put("previous_problem_id", "bad_p");
        assertErrorAndZeroSideEffects(registry, badTriggerReq, "FORMAT_VALUE_INVALID");

        // ③ reason（"类型校验矛盾" 禁传 reason，或 "显式重建" 下含双引号/换行/空白/非字符串）优先于 previous_problem_id
        ObjectNode contradictionWithReasonReq = baseRegenReq(full10KeyState, "r01", "类型校验矛盾");
        contradictionWithReasonReq.put("reason", "合法无引号文本");
        contradictionWithReasonReq.put("previous_problem_id", "bad_p");
        assertErrorAndZeroSideEffects(registry, contradictionWithReasonReq, "FORMAT_VALUE_INVALID");

        for (JsonNode badReason : List.of(
                NF.textNode("   "),
                NF.textNode("含\"双引号\"原因"),
                NF.textNode("第一行\n第二行"),
                NF.numberNode(42)
        )) {
            ObjectNode req = baseRegenReq(full10KeyState, "r01", "显式重建");
            req.set("reason", badReason);
            req.put("previous_problem_id", "bad_p");
            assertErrorAndZeroSideEffects(registry, req, "FORMAT_VALUE_INVALID");
        }

        // ④ previous_problem_id（p0 / p01 / 超 32 位正整数 / 非字符串）优先于 root_params
        for (JsonNode badPid : List.of(
                NF.textNode("p0"),
                NF.textNode("p01"),
                NF.textNode("p2147483648"),
                NF.booleanNode(false)
        )) {
            ObjectNode req = baseRegenReq(full10KeyState, "r01", "显式重建");
            req.set("previous_problem_id", badPid);
            req.put("root_params", "not-an-object");
            assertErrorAndZeroSideEffects(registry, req, "PROBLEM_ID_INVALID");
        }

        // ⑤ root_params 优先于 model_instance / prompt_version / fake_ai
        ObjectNode badRootParamsReq = baseRegenReq(full10KeyState, "r01", "显式重建");
        badRootParamsReq.put("root_params", "not-an-object");
        badRootParamsReq.put("model_instance", "bad model!");
        badRootParamsReq.put("fake_ai", "not-a-script");
        assertErrorAndZeroSideEffects(registry, badRootParamsReq, "PARAM_BINDING_INVALID");

        // ⑥ model_instance 与 prompt_version 优先于 fake_ai
        ObjectNode badModelLexReq = baseRegenReq(full10KeyState, "r01", "显式重建");
        badModelLexReq.put("model_instance", "bad model!");
        badModelLexReq.put("fake_ai", "not-a-script");
        assertErrorAndZeroSideEffects(registry, badModelLexReq, "FORMAT_VALUE_INVALID");

        ObjectNode badPromptLexReq = baseRegenReq(full10KeyState, "r01", "显式重建");
        badPromptLexReq.put("prompt_version", "../v1");
        badPromptLexReq.put("fake_ai", "not-a-script");
        assertErrorAndZeroSideEffects(registry, badPromptLexReq, "FORMAT_VALUE_INVALID");

        // ⑦ fake_ai 非法 -> FAKE_AI_SCRIPT_INVALID
        ObjectNode badScriptReq = baseRegenReq(full10KeyState, "r99", "显式重建");
        badScriptReq.put("fake_ai", "not-a-script");
        assertErrorAndZeroSideEffects(registry, badScriptReq, "FAKE_AI_SCRIPT_INVALID");

        // 第 3 层 ①->⑧ 跨项抢占与全部 7 种 R6 内置定义复合实例：
        // ① 不存在实例 / >32 字符超长实例标识 / LIST_ITEM_LEAF 叶子项（r09）均报 INSTANCE_NOT_FOUND
        for (String notFoundId : List.of("r99", "r" + "0".repeat(32), "r09")) {
            ObjectNode req = baseRegenReq(full10KeyState, notFoundId, "显式重建");
            req.put("previous_problem_id", "p99");
            req.put("model_instance", "no-such-model");
            req.put("reason", "超".repeat(256));
            assertErrorAndZeroSideEffects(registry, req, "INSTANCE_NOT_FOUND");
        }

        // ② 已作废复合实例（r10）优先于 R6、root_params、PROBLEM_NOT_FOUND、空素材、模型不存在与 reason 超长
        ObjectNode voidedPreemptReq = baseRegenReq(full10KeyState, "r10", "显式重建");
        voidedPreemptReq.set("root_params", MAPPER.readTree("{\"undeclared\":{\"kind\":\"value\",\"value\":\"1\"}}"));
        voidedPreemptReq.put("previous_problem_id", "p99");
        voidedPreemptReq.put("model_instance", "no-such-model");
        voidedPreemptReq.put("reason", "超".repeat(256));
        assertErrorAndZeroSideEffects(registry, voidedPreemptReq, "INSTANCE_ALREADY_VOIDED");

        // ③ 全部 7 种 R6 内置定义复合实例（r02..r08）目标一律报 FORMAT_VALUE_INVALID（且优先于第 3 层后续项）
        for (String r6Id : List.of("r02", "r03", "r04", "r05", "r06", "r07", "r08")) {
            ObjectNode r6Req = baseRegenReq(full10KeyState, r6Id, "显式重建");
            r6Req.put("previous_problem_id", "p99");
            r6Req.put("model_instance", "no-such-model");
            assertErrorAndZeroSideEffects(registry, r6Req, "FORMAT_VALUE_INVALID");
        }

        // ④ 第 3 层 root_params 绑定语义错误（PARAM_BINDING_INVALID）优先于 PROBLEM_NOT_FOUND 与空素材（r11）
        ObjectNode paramPreemptProbReq = baseRegenReq(full10KeyState, "r11", "显式重建");
        paramPreemptProbReq.set(
                "root_params",
                MAPPER.readTree("{\"cap\":{\"kind\":\"value\",\"value\":\"not_a_number\"}}")
        );
        paramPreemptProbReq.put("previous_problem_id", "p99");
        paramPreemptProbReq.put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, paramPreemptProbReq, "PARAM_BINDING_INVALID");

        // ⑤ PROBLEM_NOT_FOUND 与问题位置/种类不匹配 FORMAT_VALUE_INVALID 优先于 INSTANCE_MATERIAL_EMPTY（r11 无素材）
        JsonNode emptyCapParams = MAPPER.readTree("{\"cap\":{\"kind\":\"value\",\"empty\":true}}");
        ObjectNode probNotFoundPreemptEmptyMatReq = baseRegenReq(full10KeyState, "r11", "显式重建");
        probNotFoundPreemptEmptyMatReq.set("root_params", emptyCapParams.deepCopy());
        probNotFoundPreemptEmptyMatReq.put("previous_problem_id", "p99");
        probNotFoundPreemptEmptyMatReq.put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, probNotFoundPreemptEmptyMatReq, "PROBLEM_NOT_FOUND");

        // r01 传入非本实例顶层字段位置的问题 p1（p1 位置在子实例 r02 下）-> FORMAT_VALUE_INVALID
        ObjectNode probPosMismatchReq = baseRegenReq(full10KeyState, "r01", "显式重建");
        probPosMismatchReq.set("root_params", emptyCapParams.deepCopy());
        probPosMismatchReq.put("previous_problem_id", "p1");
        probPosMismatchReq.put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, probPosMismatchReq, "FORMAT_VALUE_INVALID");

        // ⑥ INSTANCE_MATERIAL_EMPTY（r11）优先于 MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / STORAGE_CONFLICT
        ObjectNode emptyMatPreemptModelReq = baseRegenReq(full10KeyState, "r11", "显式重建");
        emptyMatPreemptModelReq.set("root_params", emptyCapParams.deepCopy());
        emptyMatPreemptModelReq.put("model_instance", "no-such-model");
        emptyMatPreemptModelReq.put("reason", "超".repeat(256));
        assertErrorAndZeroSideEffects(registry, emptyMatPreemptModelReq, "INSTANCE_MATERIAL_EMPTY");

        // ⑦ MODEL_INSTANCE_NOT_FOUND 与 MODEL_INSTANCE_DISABLED 优先于 reason > 255 STORAGE_CONFLICT
        ObjectNode modelNotFoundPreemptReasonReq = baseRegenReq(full10KeyState, "r01", "显式重建");
        modelNotFoundPreemptReasonReq.set("root_params", emptyCapParams.deepCopy());
        modelNotFoundPreemptReasonReq.put("model_instance", "no-such-model");
        modelNotFoundPreemptReasonReq.put("reason", "超".repeat(256));
        assertErrorAndZeroSideEffects(registry, modelNotFoundPreemptReasonReq, "MODEL_INSTANCE_NOT_FOUND");

        ObjectNode modelDisabledPreemptReasonReq = baseRegenReq(full10KeyState, "r01", "显式重建");
        modelDisabledPreemptReasonReq.set("root_params", emptyCapParams.deepCopy());
        modelDisabledPreemptReasonReq.put("model_instance", "mi-disabled");
        modelDisabledPreemptReasonReq.put("reason", "超".repeat(256));
        assertErrorAndZeroSideEffects(registry, modelDisabledPreemptReasonReq, "MODEL_INSTANCE_DISABLED");

        // ⑧ reason 256 字符报 STORAGE_CONFLICT 且 after == before
        ObjectNode reason256Req = baseRegenReq(full10KeyState, "r01", "显式重建");
        reason256Req.set("root_params", emptyCapParams.deepCopy());
        reason256Req.put("model_instance", "mi-enabled");
        reason256Req.put("reason", "超".repeat(256));
        assertErrorAndZeroSideEffects(registry, reason256Req, "STORAGE_CONFLICT");

        // 2.5 预置缺失匹配自然语言矛盾日志或缺失匹配非空 omitted "还原检查" 日志时抛 StateRejectedException（验证台转 CapabilityInputException）且回滚零残留
        Map<String, CaseGroupFile.CaseItem> casesById = indexTcRunRegenById();

        // (a) 缺失匹配自然语言类型校验矛盾日志（基于 TC-RUN-REGEN-008 删去 "类型校验（自然语言）" 缓存与日志）
        ObjectNode missingNlLogReq = casesById.get("TC-RUN-REGEN-008").input().deepCopy();
        removeAiEntriesByCallKind((ObjectNode) missingNlLogReq.get("state"), "类型校验（自然语言）");
        assertMissingPresetLogRejectedAndRolledBack(registry, missingNlLogReq);

        // "显式重建" 下传入实例级自然语言矛盾问题同样需要反查日志，缺失同样抛 StateRejectedException
        ObjectNode missingNlLogExplicitReq = missingNlLogReq.deepCopy();
        missingNlLogExplicitReq.put("trigger", "显式重建");
        assertMissingPresetLogRejectedAndRolledBack(registry, missingNlLogExplicitReq);

        // (b) 缺失匹配非空 omitted "还原检查" 日志（① 完全删去 "还原检查" 日志；② 仅存 omitted 为 [] 的 "还原检查" 日志）
        ObjectNode missingReconLogReq = casesById.get("TC-RUN-REGEN-014").input().deepCopy();
        removeAiEntriesByCallKind((ObjectNode) missingReconLogReq.get("state"), "还原检查");
        assertMissingPresetLogRejectedAndRolledBack(registry, missingReconLogReq);

        ObjectNode emptyOmittedReconLogReq = casesById.get("TC-RUN-REGEN-014").input().deepCopy();
        ObjectNode emptyOmiState = (ObjectNode) emptyOmittedReconLogReq.get("state");
        removeAiEntriesByCallKind(emptyOmiState, "还原检查");
        ((ArrayNode) emptyOmiState.get("ai_call_logs")).add(MAPPER.readTree("""
                {
                  "instance_key": "fake-default",
                  "provider_type": "fake-ai",
                  "model_id": "fake-script",
                  "call_kind": "还原检查",
                  "prompt_version": "v1",
                  "fingerprint": "0000000000000000000000000000000000000000000000000000000000000000",
                  "cache_hit": false,
                  "execution_id": "r01",
                  "instance_position": "inst/db[r01]",
                  "status": "SUCCESS",
                  "prompt": "[baton-prompt/v1] 还原检查\\n{}",
                  "reply": "{\\"covered\\":[],\\"omitted\\":[],\\"unassigned\\":[]}"
                }
                """));
        assertMissingPresetLogRejectedAndRolledBack(registry, emptyOmittedReconLogReq);

        // 2.6 编程式 UnitRuntimeService.regenerate(...) 默认参数（modelInstance=null -> "fake-default", promptVersion=null -> "v1"）与等价性
        CaseGroupFile.CaseItem baseCase007 = casesById.get("TC-RUN-REGEN-007");
        String expectedCanonicalJson;
        try (H2SandboxDatabase sbJson = H2SandboxDatabase.open(true)) {
            UnitStateSeeder.seed(sbJson.dataSource(), baseCase007.input().get("state"), true, UnitCapabilities.REGENERATE);
            ObjectNode body007 = baseCase007.input().deepCopy();
            body007.remove("state");
            RegenerateResult jsonRes = new UnitRuntimeService(sbJson.dataSource()).regenerateFromJson(body007, true);
            expectedCanonicalJson = CanonicalJsonPrinter.printJsonNode(UnitStateExporter.toRegenerateResultJson(jsonRes));
        }

        try (H2SandboxDatabase sbProg = H2SandboxDatabase.open(true)) {
            UnitStateSeeder.seed(sbProg.dataSource(), baseCase007.input().get("state"), true, UnitCapabilities.REGENERATE);
            UnitRuntimeService svcProg = new UnitRuntimeService(sbProg.dataSource());

            assertThatThrownBy(() -> svcProg.regenerate("BAD_ID", "显式重建", null, null, null, null, null, c -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.INSTANCE_ID_INVALID));
            assertThatThrownBy(() -> svcProg.regenerate("r01", "未知触发", null, null, null, null, null, c -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));
            assertThatThrownBy(() -> svcProg.regenerate("r01", "类型校验矛盾", "带原因", null, null, null, null, c -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.FORMAT_VALUE_INVALID));
            assertThatThrownBy(() -> svcProg.regenerate("r01", "显式重建", null, "p0", null, null, null, c -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.PROBLEM_ID_INVALID));
            assertThatThrownBy(() -> svcProg.regenerate(
                    "r01", "显式重建", null, null, Map.of("p", NF.objectNode()), null, null, c -> null))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.PARAM_BINDING_INVALID));

            AtomicInteger backendCalls = new AtomicInteger();
            RegenerateResult progRes = svcProg.regenerate(
                    "r01",
                    "类型校验矛盾",
                    null,
                    "p1",
                    null,
                    null,
                    null,
                    aiCtx -> {
                        backendCalls.incrementAndGet();
                        assertThat(aiCtx.modelInstance()).isEqualTo("fake-default");
                        assertThat(aiCtx.promptVersion()).isEqualTo("v1");
                        if (aiCtx.callKind() == AiCallKind.EXTRACT) {
                            String fname = aiCtx.canonicalInput().path("field").path("name").asText();
                            return switch (fname) {
                                case "配额" -> new BackendReply.ReplyText("{\"found\":true,\"value\":\"50\",\"quote\":\"50\"}");
                                case "总顶" -> new BackendReply.ReplyText("{\"found\":true,\"value\":\"60\",\"quote\":\"60\"}");
                                case "子名称" -> new BackendReply.ReplyText("{\"found\":true,\"value\":\"基建\",\"quote\":\"基建\"}");
                                case "耗资" -> new BackendReply.ReplyText("{\"found\":true,\"value\":\"45\",\"quote\":\"45\"}");
                                default -> throw new AssertionError("未预期的抽取字段: " + fname);
                            };
                        }
                        if (aiCtx.callKind() == AiCallKind.TYPE_CHECK_NL) {
                            return new BackendReply.ReplyText("{\"conclusion\":\"是\",\"reason\":\"研发部配额50合规\"}");
                        }
                        throw new AssertionError("未预期的 AI 调用种类: " + aiCtx.callKind());
                    }
            );
            assertThat(backendCalls.get()).isGreaterThan(0);
            assertThat(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.toRegenerateResultJson(progRes)))
                    .isEqualTo(expectedCanonicalJson);
        }
    }

    // =========================================================================
    // 3. 作废痕迹不可篡改（R2）、中途 AI 失败 G2 守恒与 STORAGE_CONFLICT 整单回滚专项验证
    // =========================================================================

    @Test
    void historicalVoidedTraceImmutabilityR2MidFlightAiFailureG2ConservationAndStorageConflictRollback()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 3.1 R2 作废痕迹不可篡改：旧目标子实例 r03 名下已存在历史作废子实例 r02（void_reason="历史首版作废", voided_by="r04"）
        //     与当前活跃子实例 r04，同时父实例下游字段名下也存在历史作废子实例 r05 与当前活跃子实例 r06 + 值列表叶子项 r07。
        ObjectNode r2AndG2BaseState = buildR2AndDownstreamPropagationState();
        ObjectNode r2OkReq = NF.objectNode();
        r2OkReq.set("state", r2AndG2BaseState.deepCopy());
        r2OkReq.put("target_instance_id", "r03");
        r2OkReq.put("trigger", "显式重建");
        r2OkReq.put("reason", "更新主单元数据");
        r2OkReq.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "单元数值" },
                      "reply_json": { "found": true, "value": "88", "quote": "88" }
                    },
                    {
                      "call_kind": "定位出处",
                      "match": { "field_name": "子叶项" },
                      "reply_json": { "found": true, "quote": "叶新码B2" }
                    },
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "叶编码" },
                      "reply_json": { "found": true, "value": "B2", "quote": "B2" }
                    },
                    {
                      "call_kind": "定位出处",
                      "match": { "field_name": "下游复合" },
                      "reply_json": { "found": true, "quote": "下游节点新甲" }
                    },
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "下游名称" },
                      "reply_json": { "found": true, "value": "新甲", "quote": "新甲" }
                    },
                    {
                      "call_kind": "列项",
                      "match": { "field_name": "下游引用列表" },
                      "reply_json": { "items": [{ "quote": "标签T1" }] }
                    },
                    {
                      "call_kind": "列全核验",
                      "match": { "field_name": "下游引用列表" },
                      "reply_json": { "complete": true, "has_duplicate": false, "reason": "已列全且无重复" }
                    },
                    {
                      "call_kind": "选择",
                      "match": { "field_name": "下游引用列表" },
                      "reply_json": { "found": true, "selected": "1", "quote": "标签T1" }
                    }
                  ]
                }
                """));

        CallContext r2Ctx = registry.newCallContext();
        JsonNode r2Resp = r2Ctx.call(UnitCapabilities.REGENERATE, r2OkReq);
        assertThat(r2Resp.has("ok")).as("R2 正向重建必须成功: " + r2Resp).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(r2OkReq, r2Resp, r2Ctx.attachments())).isEmpty();

        JsonNode r2Ok = r2Resp.get("ok");
        String newTargetId = r2Ok.get("new_target_instance_id").textValue();
        assertThat(newTargetId).isEqualTo("r08");
        // 仅原本 voided == false 的节点（按 run_instance.id ASC 为 r07, r03, r04, r06）被新置作废，历史已作废的 r02 与 r05 绝不进入 voided_ids
        List<String> voidedIdsList = new ArrayList<>();
        r2Ok.get("voided_ids").forEach(n -> voidedIdsList.add(n.textValue()));
        assertThat(voidedIdsList)
                .containsExactly("r07", "r03", "r04", "r06")
                .doesNotContain("r02", "r05");

        JsonNode r2States = r2Ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        Map<String, JsonNode> beforeById = indexInstancesById(r2States.get("before").get("instances"));
        Map<String, JsonNode> afterById = indexInstancesById(r2States.get("after").get("instances"));

        // 历史已作废后代 r02 与 r05 的原 void_reason / voided_by 及整条实例快照一字不改
        assertThat(CanonicalJsonPrinter.printJsonNode(afterById.get("r02")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(beforeById.get("r02")));
        assertThat(afterById.get("r02").get("void_reason").textValue()).isEqualTo("历史叶节点首版作废");
        assertThat(afterById.get("r02").get("voided_by").textValue()).isEqualTo("r04");

        assertThat(CanonicalJsonPrinter.printJsonNode(afterById.get("r05")))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(beforeById.get("r05")));
        assertThat(afterById.get("r05").get("void_reason").textValue()).isEqualTo("历史下游节点旧版作废");
        assertThat(afterById.get("r05").get("voided_by").textValue()).isEqualTo("r06");

        // 本次新置作废的复合实例 r03、r04（旧目标子树）与 r06（下游传播作废）统一指向 newTargetId ("r08")
        assertThat(afterById.get("r03").get("voided").booleanValue()).isTrue();
        assertThat(afterById.get("r03").get("void_reason").textValue()).isEqualTo("更新主单元数据");
        assertThat(afterById.get("r03").get("voided_by").textValue()).isEqualTo("r08");
        assertThat(afterById.get("r04").get("voided").booleanValue()).isTrue();
        assertThat(afterById.get("r04").get("void_reason").textValue()).isEqualTo("更新主单元数据");
        assertThat(afterById.get("r04").get("voided_by").textValue()).isEqualTo("r08");
        assertThat(afterById.get("r06").get("voided").booleanValue()).isTrue();
        assertThat(afterById.get("r06").get("void_reason").textValue()).isEqualTo("因上游依赖重新生成而作废");
        assertThat(afterById.get("r06").get("voided_by").textValue()).isEqualTo("r08");

        // 3.2 中途 AI 失败（覆盖 FAKE_AI_NO_MATCH、AI_INVOCATION_FAILED、AI_OUTPUT_INVALID 三类调用期错误）G2 守恒验证
        Map<String, String> midFlightFailureScripts = new LinkedHashMap<>();
        midFlightFailureScripts.put("FAKE_AI_NO_MATCH", """
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "单元数值" },
                      "reply_json": { "found": true, "value": "88", "quote": "88" }
                    }
                  ]
                }
                """);
        midFlightFailureScripts.put("AI_INVOCATION_FAILED", """
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "单元数值" },
                      "throw_error": "模拟模型网关连接中断"
                    }
                  ]
                }
                """);
        midFlightFailureScripts.put("AI_OUTPUT_INVALID", """
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "单元数值" },
                      "reply_json": { "found": true, "value": "88", "quote": "素材中不存在的引文" }
                    }
                  ]
                }
                """);

        for (Map.Entry<String, String> entry : midFlightFailureScripts.entrySet()) {
            String expectedErrCode = entry.getKey();
            try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
                ObjectNode before = UnitStateSeeder.seed(
                        sb.dataSource(),
                        r2AndG2BaseState.deepCopy(),
                        true,
                        UnitCapabilities.REGENERATE
                );
                ObjectNode body = NF.objectNode();
                body.put("target_instance_id", "r03");
                body.put("trigger", "显式重建");
                body.put("reason", "中途失败G2守恒测试");
                body.set("fake_ai", MAPPER.readTree(entry.getValue()));

                UnitRuntimeService svc = new UnitRuntimeService(sb.dataSource());
                assertThatThrownBy(() -> svc.regenerateFromJson(body, true))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode().name())
                                .isEqualTo(expectedErrCode));

                ObjectNode after = UnitStateExporter.read(sb.dataSource());
                ObjectNode errResp = NF.objectNode().put("error", expectedErrCode);
                ObjectNode fullReq = body.deepCopy();
                fullReq.set("state", r2AndG2BaseState.deepCopy());

                // UnitStateExpectation 全量不变量（含 G1、G2、G3、G4 与 R2）必须 0 违规通过
                assertThat(UnitStateExpectation.verify(
                        UnitCapabilities.REGENERATE,
                        fullReq,
                        errResp,
                        before,
                        after
                )).as("中途 AI 失败 [" + expectedErrCode + "] 部分提交后必须满足 G2 与全部不变量").isEmpty();

                // 直接在 H2 库表核验：旧下游复合子实例 r06 与列表叶子项 r07 已预作废且 voided_by_instance_id 已回填指向 r08，
                // 父实例 r01 下游字段 down_comp / down_refs 已重置为 PENDING 且无残留 run_field_value，历史 r02/r05 未被篡改
                JdbcTransactions.read(sb.dataSource(), conn -> {
                    long r08RowId = queryInstanceRowId(conn, "r08");
                    long r04RowId = queryInstanceRowId(conn, "r04");
                    long r06RowId = queryInstanceRowId(conn, "r06");

                    for (String newlyVoidedIdent : List.of("r03", "r04", "r06", "r07")) {
                        assertInstanceVoidedState(conn, newlyVoidedIdent, true, r08RowId);
                    }
                    assertInstanceVoidedState(conn, "r02", true, r04RowId);
                    assertInstanceVoidedState(conn, "r05", true, r06RowId);
                    assertInstanceVoidedState(conn, "r08", false, null);

                    // 零活动字段指向任何已作废节点（SQL 级 G2 断言）
                    try (PreparedStatement ps = conn.prepareStatement("""
                            SELECT COUNT(*)
                            FROM run_field_value fv
                            JOIN run_field_state fs ON fs.id = fv.field_state_id
                            JOIN run_instance host ON host.id = fs.instance_id
                            LEFT JOIN run_instance ch ON ch.id = fv.child_instance_id
                            LEFT JOIN run_instance rf ON rf.id = fv.ref_instance_id
                            LEFT JOIN run_instance li ON li.id = fv.list_item_instance_id
                            WHERE host.voided = 0
                              AND ((ch.id IS NOT NULL AND ch.voided = 1)
                                OR (rf.id IS NOT NULL AND rf.voided = 1)
                                OR (li.id IS NOT NULL AND li.voided = 1))
                            """);
                         ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getLong(1)).isZero();
                    }
                    return null;
                });

                Map<String, JsonNode> midAfterById = indexInstancesById(after.get("instances"));
                JsonNode r01After = midAfterById.get("r01");
                assertThat(r01After.get("status").textValue()).isEqualTo("处理中");
                for (JsonNode f : r01After.get("fields")) {
                    String fn = f.get("field").textValue();
                    if ("boxes".equals(fn)) {
                        assertThat(f.get("status").textValue()).isEqualTo("已确认");
                        assertThat(f.path("items").get(0).path("child_instance_id").asText()).isEqualTo("r08");
                    } else if ("down_comp".equals(fn)) {
                        assertThat(f.get("status").textValue()).isEqualTo("待处理");
                        assertThat(f.has("result")).isFalse();
                    } else if ("down_refs".equals(fn)) {
                        assertThat(f.get("status").textValue()).isEqualTo("待处理");
                        assertThat(f.get("items")).isEmpty();
                    }
                }
            }
        }

        // 3.3 重建与传播中途触发 literal_value > 4000 与 ai_call_log.instance_position > 512 的 STORAGE_CONFLICT 整单回滚
        // (a) literal_value 4000 成功 vs 4001 整单回滚（已先完成 C' 分配、旧节点作废与第 1 个字段 AI 缓存/日志写入）
        String lit4000 = "甲".repeat(4000);
        String lit4001 = "乙".repeat(4001);
        for (int len : List.of(4000, 4001)) {
            String chosenLit = (len == 4000) ? lit4000 : lit4001;
            ObjectNode litReq = buildMidFlightLiteralLengthRegenRequest(r2AndG2BaseState, chosenLit);
            CallContext litCtx = registry.newCallContext();
            JsonNode litResp = litCtx.call(UnitCapabilities.REGENERATE, litReq);
            JsonNode litStates = litCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                    .verify(litReq, litResp, litCtx.attachments())).isEmpty();
            if (len == 4000) {
                assertThat(litResp.has("ok")).isTrue();
            } else {
                assertThat(litResp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
                assertThat(CanonicalJsonPrinter.printJsonNode(litStates.get("after")))
                        .as("literal_value 4001 超长时必须整单原子回滚（含 allocated_ids、ai_cache、ai_call_logs）")
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(litStates.get("before")));
            }
        }

        // (b) ai_call_log.instance_position 512 成功 vs 513 整单回滚（C' 第 1 个短字段名先成功写 ai_cache/ai_call_log，第 2 个长字段名达 513 触发整单回滚）
        ObjectNode pos512Req = buildDeepPositionRegenRequest(512);
        CallContext pos512Ctx = registry.newCallContext();
        JsonNode pos512Resp = pos512Ctx.call(UnitCapabilities.REGENERATE, pos512Req);
        assertThat(pos512Resp.has("ok")).as("512 字符日志位置重建必须成功: " + pos512Resp).isTrue();
        JsonNode pos512Logs = pos512Ctx.attachments()
                .get(UnitCapabilities.STATE_ATTACHMENT)
                .path("after")
                .path("ai_call_logs");
        assertThat(pos512Logs).hasSize(2);
        assertThat(pos512Logs.get(1).get("instance_position").textValue()).hasSize(512);
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(pos512Req, pos512Resp, pos512Ctx.attachments())).isEmpty();

        ObjectNode pos513Req = buildDeepPositionRegenRequest(513);
        CallContext pos513Ctx = registry.newCallContext();
        JsonNode pos513Resp = pos513Ctx.call(UnitCapabilities.REGENERATE, pos513Req);
        assertThat(pos513Resp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
        JsonNode pos513States = pos513Ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(CanonicalJsonPrinter.printJsonNode(pos513States.get("after")))
                .as("instance_position 513 超长时必须整单原子回滚（含 allocated_ids、ai_cache、ai_call_logs）")
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(pos513States.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(pos513Req, pos513Resp, pos513Ctx.attachments())).isEmpty();
    }

    // =========================================================================
    // 4. UnitStateExpectation 针对 unit.regenerate 的单点篡改负向证明力矩阵
    // =========================================================================

    private record CapturedRegenRun(
            JsonNode input,
            ObjectNode response,
            ObjectNode before,
            ObjectNode after
    ) {
        Optional<RunStateExpectation.Mismatch> verifyBaseline() {
            return UnitStateExpectation.verify(UnitCapabilities.REGENERATE, input, response, before, after);
        }
    }

    private record TamperCase(String label, String expectedKeyword, Supplier<Optional<String>> verifier) {
    }

    @Test
    void unitStateExpectationDetectsAllSinglePointRegenerateTamperings() throws Exception {
        Map<String, CaseGroupFile.CaseItem> byId = indexTcRunRegenById();

        // 基线 A：TC-RUN-REGEN-018（regenerated=true, 7 键，含 3 条 regenerated_fields，已完成祖先 r01 回退处理中，保留已完成兄弟 r03）
        CapturedRegenRun listItemPropRun = captureCaseRun(byId.get("TC-RUN-REGEN-018"));
        assertThat(listItemPropRun.verifyBaseline()).isEmpty();

        // 基线 B：TC-RUN-REGEN-003（regenerated=false, 6 键）
        CapturedRegenRun notRegenRun = captureCaseRun(byId.get("TC-RUN-REGEN-003"));
        assertThat(notRegenRun.verifyBaseline()).isEmpty();

        // 基线 C：TC-RUN-REGEN-008（regenerated=true，cache_hit_count=2，before 已有 p1 且本次新增 p2，全量 ok.problems=[p1, p2]）
        CapturedRegenRun cacheAndTwoProbsRun = captureCaseRun(byId.get("TC-RUN-REGEN-008"));
        assertThat(cacheAndTwoProbsRun.verifyBaseline()).isEmpty();

        List<TamperCase> tamperCases = new ArrayList<>();

        // ① 单点打乱 regenerated=true 的 ok 顶层 7 键顺序（交换 voided_ids 与 regenerated_fields）
        tamperCases.add(new TamperCase("01-ok-7-keys-order-scrambled", "顶层固定键序", () -> {
            JsonNode origOk = listItemPropRun.response().get("ok");
            ObjectNode badOk = NF.objectNode();
            badOk.put("regenerated", origOk.get("regenerated").booleanValue());
            badOk.put("new_target_instance_id", origOk.get("new_target_instance_id").textValue());
            badOk.set("regenerated_fields", origOk.get("regenerated_fields").deepCopy());
            badOk.set("voided_ids", origOk.get("voided_ids").deepCopy());
            badOk.put("cache_hit_count", origOk.get("cache_hit_count").intValue());
            badOk.set("instances", origOk.get("instances").deepCopy());
            badOk.set("problems", origOk.get("problems").deepCopy());
            ObjectNode badResp = NF.objectNode();
            badResp.set("ok", badOk);
            assertThat(JsonResultComparator.equalsStrict(listItemPropRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    listItemPropRun.input(),
                    badResp,
                    listItemPropRun.before(),
                    listItemPropRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ② 单点打乱 regenerated=false 的 ok 顶层 6 键顺序（交换 voided_ids 与 cache_hit_count）
        tamperCases.add(new TamperCase("02-ok-6-keys-order-scrambled", "顶层固定键序", () -> {
            JsonNode origOk = notRegenRun.response().get("ok");
            ObjectNode badOk = NF.objectNode();
            badOk.put("regenerated", origOk.get("regenerated").booleanValue());
            badOk.put("cache_hit_count", origOk.get("cache_hit_count").intValue());
            badOk.set("regenerated_fields", origOk.get("regenerated_fields").deepCopy());
            badOk.set("voided_ids", origOk.get("voided_ids").deepCopy());
            badOk.set("instances", origOk.get("instances").deepCopy());
            badOk.set("problems", origOk.get("problems").deepCopy());
            ObjectNode badResp = NF.objectNode();
            badResp.set("ok", badOk);
            assertThat(JsonResultComparator.equalsStrict(notRegenRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    notRegenRun.input(),
                    badResp,
                    notRegenRun.before(),
                    notRegenRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ③ 单点打乱 ok.regenerated_fields[0] 的 5 键顺序（交换 reason 与 after_status）
        tamperCases.add(new TamperCase("03-regenerated-field-5-keys-scrambled", "regenerated_fields[0]", () -> {
            ObjectNode badResp = listItemPropRun.response().deepCopy();
            JsonNode origRf = badResp.path("ok").path("regenerated_fields").get(0);
            ObjectNode badRf = NF.objectNode();
            badRf.put("instance_id", origRf.get("instance_id").textValue());
            badRf.put("field", origRf.get("field").textValue());
            badRf.put("position", origRf.get("position").textValue());
            badRf.put("after_status", origRf.get("after_status").textValue());
            badRf.put("reason", origRf.get("reason").textValue());
            ((ArrayNode) badResp.path("ok").get("regenerated_fields")).set(0, badRf);
            assertThat(JsonResultComparator.equalsStrict(listItemPropRun.response(), badResp)).isTrue();
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    listItemPropRun.input(),
                    badResp,
                    listItemPropRun.before(),
                    listItemPropRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ④ 单点篡改 ok.cache_hit_count 数值（由 2 改为 1）
        tamperCases.add(new TamperCase("04-cache-hit-count-mismatch", "cache_hit_count", () -> {
            ObjectNode badResp = cacheAndTwoProbsRun.response().deepCopy();
            int actualHits = badResp.path("ok").path("cache_hit_count").intValue();
            assertThat(actualHits).isEqualTo(2);
            ((ObjectNode) badResp.get("ok")).put("cache_hit_count", actualHits - 1);
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    cacheAndTwoProbsRun.input(),
                    badResp,
                    cacheAndTwoProbsRun.before(),
                    cacheAndTwoProbsRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑤ 单点篡改 ok.instances 漏掉其他同执行实例（移除兄弟实例 r03）
        tamperCases.add(new TamperCase("05-ok-instances-missing-sibling", "ok.instances", () -> {
            ObjectNode badResp = listItemPropRun.response().deepCopy();
            ArrayNode okInsts = (ArrayNode) badResp.path("ok").get("instances");
            int removeIdx = -1;
            for (int i = 0; i < okInsts.size(); i++) {
                if ("r03".equals(okInsts.get(i).path("instance_id").asText())) {
                    removeIdx = i;
                    break;
                }
            }
            assertThat(removeIdx).isGreaterThanOrEqualTo(0);
            okInsts.remove(removeIdx);
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    listItemPropRun.input(),
                    badResp,
                    listItemPropRun.before(),
                    listItemPropRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑥ 单点篡改 ok.problems 仅保留本次新增增量切片 [p2] 而漏掉既有同执行问题 p1
        tamperCases.add(new TamperCase("06-ok-problems-only-incremental-slice", "ok.problems", () -> {
            ObjectNode badResp = cacheAndTwoProbsRun.response().deepCopy();
            ArrayNode okProbs = (ArrayNode) badResp.path("ok").get("problems");
            assertThat(okProbs).hasSize(2);
            JsonNode onlyNewP2 = okProbs.get(1).deepCopy();
            assertThat(onlyNewP2.path("problem_id").asText()).isEqualTo("p2");
            okProbs.removeAll();
            okProbs.add(onlyNewP2);
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    cacheAndTwoProbsRun.input(),
                    badResp,
                    cacheAndTwoProbsRun.before(),
                    cacheAndTwoProbsRun.after()
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑦ 单点篡改新置作废实例 r02 的 voided_by 指向同执行其他实例 r03（而非 new_target_instance_id r06）
        tamperCases.add(new TamperCase("07-newly-voided-instance-wrong-voided-by", "voided_by", () -> {
            ObjectNode badAfter = listItemPropRun.after().deepCopy();
            ObjectNode badResp = listItemPropRun.response().deepCopy();
            setInstanceProperty(badAfter.get("instances"), "r02", "voided_by", "r03");
            setInstanceProperty(badResp.path("ok").get("instances"), "r02", "voided_by", "r03");
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    listItemPropRun.input(),
                    badResp,
                    listItemPropRun.before(),
                    badAfter
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑧ 单点篡改重建祖先链上的实例 r01 status 仍留在 "已完成"（未回退为 "处理中"）
        tamperCases.add(new TamperCase("08-regen-ancestor-remained-completed", "重建祖先链上的实例", () -> {
            ObjectNode badAfter = listItemPropRun.after().deepCopy();
            ObjectNode badResp = listItemPropRun.response().deepCopy();
            setInstanceProperty(badAfter.get("instances"), "r01", "status", "已完成");
            setInstanceProperty(badResp.path("ok").get("instances"), "r01", "status", "已完成");
            return UnitStateExpectation.verify(
                    UnitCapabilities.REGENERATE,
                    listItemPropRun.input(),
                    badResp,
                    listItemPropRun.before(),
                    badAfter
            ).map(RunStateExpectation.Mismatch::summary);
        }));

        // ⑨ 缺少 unit.state 状态快照附件
        tamperCases.add(new TamperCase("09-missing-unit-state-attachment", UnitCapabilities.STATE_ATTACHMENT, () ->
                UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                        .verify(listItemPropRun.input(), listItemPropRun.response(), Map.of())
                        .map(PostStateVerifier.PostStateMismatch::summary)
        ));

        assertThat(tamperCases).hasSize(9);
        for (TamperCase tc : tamperCases) {
            Optional<String> detected = tc.verifier().get();
            assertThat(detected)
                    .as("单点篡改 [" + tc.label() + "] 必须被 UnitStateExpectation 精准检出")
                    .isPresent();
            assertThat(detected.get())
                    .as("单点篡改 [" + tc.label() + "] 检出说明须命中预期规则点")
                    .contains(tc.expectedKeyword());
        }
    }

    // =========================================================================
    // 内部测试辅助方法（供本类与 MySqlUnitRegenerateTest 共用）
    // =========================================================================

    private static CaseGroupFile loadTcRunRegenGroup() throws Exception {
        try (InputStream in = UnitRegenerateRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-REGEN.json")) {
            assertThat(in).isNotNull();
            return CaseFileReader.read(in);
        }
    }

    private static Map<String, CaseGroupFile.CaseItem> indexTcRunRegenById() throws Exception {
        CaseGroupFile group = loadTcRunRegenGroup();
        Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            byId.put(item.id(), item);
        }
        return byId;
    }

    private static CapturedRegenRun captureCaseRun(CaseGroupFile.CaseItem caseItem) {
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.REGENERATE, caseItem.input());
        assertThat(resp.has("ok")).isTrue();
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        return new CapturedRegenRun(
                caseItem.input(),
                (ObjectNode) resp,
                (ObjectNode) states.get("before"),
                (ObjectNode) states.get("after")
        );
    }

    private static void setInstanceProperty(JsonNode instancesArr, String instanceId, String key, String value) {
        for (JsonNode instNode : instancesArr) {
            if (instanceId.equals(instNode.path("instance_id").asText())) {
                ((ObjectNode) instNode).put(key, value);
                return;
            }
        }
        throw new AssertionError("未找到目标实例: " + instanceId);
    }

    private static Map<String, JsonNode> indexInstancesById(JsonNode instancesArr) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        for (JsonNode inst : instancesArr) {
            map.put(inst.get("instance_id").textValue(), inst);
        }
        return map;
    }

    private static ObjectNode baseRegenReq(ObjectNode state, String targetId, String trigger) throws Exception {
        ObjectNode req = NF.objectNode();
        req.set("state", state.deepCopy());
        req.put("target_instance_id", targetId);
        req.put("trigger", trigger);
        req.set("fake_ai", emptyFakeAiJson());
        return req;
    }

    private static JsonNode emptyFakeAiJson() throws Exception {
        return MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}");
    }

    private static void assertErrorAndZeroSideEffects(
            CapabilityRegistry registry,
            ObjectNode req,
            String expectedErrorCode
    ) throws Exception {
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.REGENERATE, req);
        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedErrorCode + "\"}"));
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                .as("错误码 " + expectedErrorCode + " 必须保证非空库字节级零副作用 (after == before)")
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(req, resp, ctx.attachments())).isEmpty();
    }

    private static void removeAiEntriesByCallKind(ObjectNode state, String callKind) {
        if (state.has("ai_cache") && state.get("ai_cache").isArray()) {
            ArrayNode cacheArr = (ArrayNode) state.get("ai_cache");
            for (int i = cacheArr.size() - 1; i >= 0; i--) {
                if (callKind.equals(cacheArr.get(i).path("call_kind").asText())) {
                    cacheArr.remove(i);
                }
            }
        }
        if (state.has("ai_call_logs") && state.get("ai_call_logs").isArray()) {
            ArrayNode logArr = (ArrayNode) state.get("ai_call_logs");
            for (int i = logArr.size() - 1; i >= 0; i--) {
                if (callKind.equals(logArr.get(i).path("call_kind").asText())) {
                    logArr.remove(i);
                }
            }
        }
    }

    private static void assertMissingPresetLogRejectedAndRolledBack(
            CapabilityRegistry registry,
            ObjectNode fullRequest
    ) throws SQLException {
        // ① 经验证台能力入口调用：StateRejectedException 转为 CapabilityInputException
        CallContext ctx = registry.newCallContext();
        assertThatThrownBy(() -> ctx.call(UnitCapabilities.REGENERATE, fullRequest))
                .isInstanceOf(CapabilityInputException.class)
                .hasCauseInstanceOf(StateRejectedException.class);

        // ② 经沙盒库直调 UnitRuntimeService：抛 StateRejectedException 且单连接写事务完整回滚零残留
        try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
            ObjectNode before = UnitStateSeeder.seed(
                    sb.dataSource(),
                    fullRequest.get("state"),
                    true,
                    UnitCapabilities.REGENERATE
            );
            ObjectNode body = fullRequest.deepCopy();
            body.remove("state");
            UnitRuntimeService svc = new UnitRuntimeService(sb.dataSource());
            assertThatThrownBy(() -> svc.regenerateFromJson(body, true))
                    .isInstanceOf(StateRejectedException.class);
            ObjectNode after = UnitStateExporter.read(sb.dataSource());
            assertThat(CanonicalJsonPrinter.printJsonNode(after))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));
        }
    }

    private static long queryInstanceRowId(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_instance WHERE ident = ?")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("必须找到 run_instance: " + ident).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static void assertInstanceVoidedState(
            Connection conn,
            String ident,
            boolean expectedVoided,
            Long expectedVoidedByRowId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT voided, active_marker, void_reason, voided_by_instance_id FROM run_instance WHERE ident = ?")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("必须找到 run_instance: " + ident).isTrue();
                boolean actualVoided = rs.getInt(1) == 1;
                int rawMarker = rs.getInt(2);
                Integer actualMarker = rs.wasNull() ? null : rawMarker;
                String voidReason = rs.getString(3);
                long rawVby = rs.getLong(4);
                Long actualVby = rs.wasNull() ? null : rawVby;

                assertThat(actualVoided).isEqualTo(expectedVoided);
                if (expectedVoided) {
                    assertThat(actualMarker).isNull();
                    assertThat(voidReason).isNotBlank();
                    assertThat(actualVby).isEqualTo(expectedVoidedByRowId);
                } else {
                    assertThat(actualMarker).isEqualTo(1);
                    assertThat(voidReason).isNull();
                    assertThat(actualVby).isNull();
                }
            }
        }
    }

    /**
     * 构造包含全部 10 个前置键且均非空的第 B 级状态：
     * 包含全部 7 种 R6 内置定义复合实例（r02..r08）、值列表叶子节点（r09）、已作废复合实例（r10）、
     * 无素材活跃复合实例（r11）、进行中草稿设计、启用/停用模型配置、有效 AI 缓存与调用日志。
     */
    private static ObjectNode buildFull10KeyNonEmptyR6State() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "designs": [
                    {
                      "name": "未定稿沙盒设计",
                      "description": "验证非空库designs切片零副作用守恒",
                      "status": "进行中"
                    }
                  ],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06", "r07", "r08", "r09", "r10", "r11"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/regen_ut/r6_host@1", "status": "执行中" },
                    { "execution_id": "r11", "stage": "s1", "entry_type": "def/regen_ut/r6_host@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "内置部件与十键非空边界测试文档，配额100。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r10",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r6_host@1",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "历史旧根实例作废",
                      "voided_by": "r01",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r6_host@1",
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
                        },
                        {
                          "field": "amount",
                          "quantity": "可选",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "100",
                            "source": { "kind": "原文", "materials": ["src/d1/19~21"] },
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
                    },
                    {
                      "instance_id": "r11",
                      "execution_id": "r11",
                      "type": "def/regen_ut/r6_host@1",
                      "status": "处理中",
                      "materials": []
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "不清楚",
                      "position": "inst/s1[r01]/vdef[r02]/base",
                      "found_at": { "kind": "核验", "name": "类型检查" },
                      "judgment": { "kind": "判断", "conclusion": "类型不符", "reason": "子层字段历史问题" }
                    }
                  ],
                  "model_instances": [
                    {
                      "instance_key": "mi-enabled",
                      "name": "启用测试模型",
                      "provider_key": "prov-regen-ok",
                      "provider_type": "openai",
                      "provider_enabled": true,
                      "model_id": "gpt-test",
                      "enabled": true,
                      "is_default": true
                    },
                    {
                      "instance_key": "mi-disabled",
                      "name": "停用测试模型",
                      "provider_key": "prov-regen-off",
                      "provider_type": "openai",
                      "provider_enabled": true,
                      "model_id": "gpt-off",
                      "enabled": false,
                      "is_default": false
                    }
                  ],
                  "ai_cache": [
                    {
                      "call_kind": "抽取",
                      "input": {
                        "materials": ["内置部件与十键非空边界测试文档，配额100。"],
                        "field": {
                          "name": "配额",
                          "description": "可选配额",
                          "type": { "base": "def/core/number" }
                        },
                        "params": [],
                        "prior_fields": []
                      },
                      "output": {
                        "found": true,
                        "value": "100",
                        "quote": "100"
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
                      "fingerprint": "1111111111111111111111111111111111111111111111111111111111111111",
                      "cache_hit": false,
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/amount",
                      "status": "SUCCESS",
                      "prompt": "[baton-prompt/v1] 抽取\\n{}",
                      "reply": "{\\"found\\":true,\\"value\\":\\"100\\",\\"quote\\":\\"100\\"}"
                    }
                  ]
                }
                """.formatted(R6_REGEN_HOST_TYPE_JSON));
    }

    /**
     * 构造同时包含历史已作废后代（{@code r02}、{@code r05}）与活跃下游复合/列表叶子（{@code r06}、{@code r07}）的前置状态。
     */
    static ObjectNode buildR2AndDownstreamPropagationState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s, %s, %s, %s],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06", "r07"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/regen_ut/r2_root@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "主数值初50新88，叶旧码A1，叶新码B2，下游节点旧甲，下游节点新甲，标签T0，标签T1。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r2_root@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "boxes",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r03",
                              "value_kind": "下层实例",
                              "child_instance_id": "r03",
                              "source": { "kind": "原文", "materials": ["src/d1/1~21"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "down_comp",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r06",
                            "source": { "kind": "原文", "materials": ["src/d1/23~28"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "down_refs",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r07",
                              "value_kind": "引用",
                              "ref_target_id": "r03",
                              "source": { "kind": "原文", "materials": ["src/d1/37~40"] },
                              "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r2_box@1",
                      "parent_instance_id": "r01",
                      "parent_field": "boxes",
                      "item_seq": 1,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "val",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "50",
                            "source": { "kind": "原文", "materials": ["src/d1/5~6"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "sub_leaf",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r04",
                            "source": { "kind": "原文", "materials": ["src/d1/11~15"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r2_leaf@1",
                      "parent_instance_id": "r03",
                      "parent_field": "sub_leaf",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "历史叶节点首版作废",
                      "voided_by": "r04",
                      "materials": [{ "position": "src/d1/11~15", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r2_leaf@1",
                      "parent_instance_id": "r03",
                      "parent_field": "sub_leaf",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "code",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "A1",
                            "source": { "kind": "原文", "materials": ["src/d1/14~15"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r05",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r2_down@1",
                      "parent_instance_id": "r01",
                      "parent_field": "down_comp",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "历史下游节点旧版作废",
                      "voided_by": "r06",
                      "materials": [{ "position": "src/d1/23~28", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/regen_ut/r2_down@1",
                      "parent_instance_id": "r01",
                      "parent_field": "down_comp",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "dname",
                          "quantity": "必填",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "旧甲",
                            "source": { "kind": "原文", "materials": ["src/d1/27~28"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(R2_LEAF_TYPE_JSON, R2_BOX_TYPE_JSON, R2_DOWNSTREAM_TYPE_JSON, R2_ROOT_TYPE_JSON));
    }

    static ObjectNode buildMidFlightLiteralLengthRegenRequest(ObjectNode baseState, String longLiteral)
            throws Exception {
        ObjectNode state = baseState.deepCopy();
        ObjectNode docNode = (ObjectNode) state.get("material_docs").get(0);
        docNode.put("content", docNode.get("content").textValue() + "长串：" + longLiteral + "。");

        ObjectNode req = NF.objectNode();
        req.set("state", state);
        req.put("target_instance_id", "r03");
        req.put("trigger", "显式重建");
        req.put("reason", "字面量列宽边界测试");
        ObjectNode fakeAi = NF.objectNode();
        fakeAi.put("format", "baton-fake-ai/1");
        ArrayNode steps = fakeAi.putArray("steps");
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "抽取",
                  "match": { "field_name": "单元数值" },
                  "reply_json": { "found": true, "value": "88", "quote": "88" }
                }
                """));
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "定位出处",
                  "match": { "field_name": "子叶项" },
                  "reply_json": { "found": true, "quote": "长串" }
                }
                """));
        // 让 sub_leaf 继承整份 src/d1 以便提取 4000/4001 长串：定位出处选包含整段长串的唯一引文
        ((ObjectNode) steps.get(1).get("reply_json")).put("quote", "长串：" + longLiteral);
        ObjectNode extractLeaf = NF.objectNode();
        extractLeaf.put("call_kind", "抽取");
        extractLeaf.putObject("match").put("field_name", "叶编码");
        extractLeaf.putObject("reply_json")
                .put("found", true)
                .put("value", longLiteral)
                .put("quote", longLiteral);
        steps.add(extractLeaf);
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "定位出处",
                  "match": { "field_name": "下游复合" },
                  "reply_json": { "found": true, "quote": "下游节点新甲" }
                }
                """));
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "抽取",
                  "match": { "field_name": "下游名称" },
                  "reply_json": { "found": true, "value": "新甲", "quote": "新甲" }
                }
                """));
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "列项",
                  "match": { "field_name": "下游引用列表" },
                  "reply_json": { "items": [{ "quote": "标签T1" }] }
                }
                """));
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "列全核验",
                  "match": { "field_name": "下游引用列表" },
                  "reply_json": { "complete": true, "has_duplicate": false, "reason": "已列全" }
                }
                """));
        steps.add(MAPPER.readTree("""
                {
                  "call_kind": "选择",
                  "match": { "field_name": "下游引用列表" },
                  "reply_json": { "found": true, "selected": "1", "quote": "标签T1" }
                }
                """));
        req.set("fake_ai", fakeAi);
        return req;
    }

    /**
     * 构造深层嵌套复合实例重建请求：
     * 新建末层实例 {@code r09}（位置长度 {@code targetLogPositionLength - 21}）先推进短字段 {@code s1} 成功写入
     * {@code ai_cache} 与 {@code ai_call_log}，再推进 20 字符字段 {@code fbbbbbbbbbbbbbbbbbbb} 使
     * {@code ai_call_log.instance_position} 精确达到 {@code targetLogPositionLength}（512 成功，513 触发整单回滚）。
     */
    static ObjectNode buildDeepPositionRegenRequest(int targetLogPositionLength) throws Exception {
        // 新末层实例标识为 r10（5 字符 "[r10]"）：
        // 8 段 "/<56>[rXX]" = 496；根 "inst/" (5) + stage + "[r01]" (5) = 10 + stageLen
        // 字段后缀 "/" (1) + longField (20) = 21 -> 总长度 = 527 + stageLen？用 7 层嵌套即可：
        // 7 * (1 + 56 + 5) = 434；10 + stageLen + 434 + 21 = 465 + stageLen = targetLogPositionLength
        // 512 -> stageLen = 47；513 -> stageLen = 48（均在 1..64 合法范围内）
        int depth = 7;
        int wrapFieldLen = 56;
        String wrapField = "w" + "a".repeat(wrapFieldLen - 1);
        String shortLeafField = "s1";
        String longLeafField = "f" + "b".repeat(19); // 20 chars
        int stageLen = targetLogPositionLength - (10 + depth * (1 + wrapFieldLen + 5) + 1 + longLeafField.length());
        assertThat(stageLen).isBetween(1, 64);
        String stage = "s" + "c".repeat(stageLen - 1);

        ObjectNode state = NF.objectNode();
        ArrayNode finalized = state.putArray("finalized");

        ObjectNode leafType = finalized.addObject();
        leafType.put("identifier", "def/deep_regen/leaf");
        leafType.put("version", 1);
        leafType.put("upgrade_reason", "自身修改");
        leafType.put("name", "深层重建叶");
        leafType.put("sentence", "短{" + shortLeafField + "}长{" + longLeafField + "}。");
        ArrayNode leafFields = leafType.putArray("fields");
        leafFields.addObject()
                .put("identifier", shortLeafField)
                .put("name", "短字段")
                .put("quantity", "必填")
                .put("type", "def/core/number")
                .put("description", "先成功写入缓存与日志的短字段");
        leafFields.addObject()
                .put("identifier", longLeafField)
                .put("name", "长名字段")
                .put("quantity", "必填")
                .put("type", "def/core/number")
                .put("description", "触发512或513日志位置边界的字段");

        for (int level = depth; level >= 1; level--) {
            String childType = (level == depth)
                    ? "def/deep_regen/leaf@1"
                    : ("def/deep_regen/wrap_" + (level + 1) + "@1");
            ObjectNode wrap = finalized.addObject();
            wrap.put("identifier", "def/deep_regen/wrap_" + level);
            wrap.put("version", 1);
            wrap.put("upgrade_reason", "自身修改");
            wrap.put("name", "深层包装" + level);
            wrap.put("sentence", "子{" + wrapField + "}。");
            wrap.putArray("fields").addObject()
                    .put("identifier", wrapField)
                    .put("name", "包装子项" + level)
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
                .put("entry_type", "def/deep_regen/wrap_1@1")
                .put("status", "执行中");

        state.putArray("material_docs").addObject()
                .put("execution_id", "r01")
                .put("doc", "src/d1")
                .put("source", "原始数据")
                .put("content", "短值10，长值20。");

        ArrayNode instances = state.putArray("instances");
        for (int level = 1; level <= depth; level++) {
            String curId = String.format("r%02d", level);
            String childId = String.format("r%02d", level + 1);
            ObjectNode inst = instances.addObject();
            inst.put("instance_id", curId);
            inst.put("execution_id", "r01");
            inst.put("type", "def/deep_regen/wrap_" + level + "@1");
            if (level > 1) {
                inst.put("parent_instance_id", String.format("r%02d", level - 1));
                inst.put("parent_field", wrapField);
            }
            inst.put("status", "已完成");
            inst.putArray("materials").addObject()
                    .put("position", "src/d1")
                    .put("source", "上层传下");
            ObjectNode fSnap = inst.putArray("fields").addObject();
            fSnap.put("field", wrapField);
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

        String leafId = String.format("r%02d", depth + 1); // r08，重建分配新标识 r09（同样 "[r09]" 为 5 字符）
        ObjectNode leafInst = instances.addObject();
        leafInst.put("instance_id", leafId);
        leafInst.put("execution_id", "r01");
        leafInst.put("type", "def/deep_regen/leaf@1");
        leafInst.put("parent_instance_id", String.format("r%02d", depth));
        leafInst.put("parent_field", wrapField);
        leafInst.put("status", "已完成");
        leafInst.putArray("materials").addObject()
                .put("position", "src/d1")
                .put("source", "上层传下");
        ArrayNode leafInstFields = leafInst.putArray("fields");
        for (String[] pair : List.of(new String[]{shortLeafField, "10", "src/d1/3~4"},
                new String[]{longLeafField, "20", "src/d1/8~9"})) {
            ObjectNode fObj = leafInstFields.addObject();
            fObj.put("field", pair[0]);
            fObj.put("quantity", "必填");
            fObj.put("status", "已确认");
            ObjectNode rObj = fObj.putObject("result");
            rObj.put("value_kind", "字面量");
            rObj.put("value", pair[1]);
            rObj.putObject("source").put("kind", "原文").putArray("materials").add(pair[2]);
            rObj.put("status", "已确认");
        }

        ObjectNode req = NF.objectNode();
        req.set("state", state);
        req.put("target_instance_id", leafId);
        req.put("trigger", "显式重建");
        req.put("reason", "深层日志位置边界测试");
        req.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "短字段" },
                      "reply_json": { "found": true, "value": "10", "quote": "10" }
                    },
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "长名字段" },
                      "reply_json": { "found": true, "value": "20", "quote": "20" }
                    }
                  ]
                }
                """));
        return req;
    }

    // =========================================================================
    // 5. 多层祖先链（3 层与 4 层）兄弟字段校验失败跨层增量依赖传播与中途 AI 失败 G2 守恒单测
    // =========================================================================

    @Test
    void multiLevelAncestorSiblingFieldCheckFailureIncrementalPropagationAndMidFlightAiAbortG2Conservation()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 5.1 3 层实例树（Root r01 -> Mid r02 -> Leaf r03）：
        //     Mid 含未直接依赖 Leaf 但带 {sib_f} 不高于 {c_f.val} 表达式 field_check 的已确认兄弟字段 sib_f(40)、
        //     依赖 {sib_f} 的复合列表 dep_list（已落地项 r04）及带自然语言 field_check 的后序已确认兄弟字段 mid_audit；
        //     Root 含通过 {p1_f.dep_list} 按引用传参并持有指向 r04 引用的 consumer(r05)、传递依赖 {consumer.cnote} 的
        //     post_consumer(r06) 及按值传参 {p1_f.sib_f} 的 sib_consumer(r07)。
        ObjectNode threeLvState = buildThreeLevelSiblingFailurePropagationState();

        // ① 3 层树正常完成路径
        ObjectNode threeLvOkReq = NF.objectNode();
        threeLvOkReq.set("state", threeLvState.deepCopy());
        threeLvOkReq.put("target_instance_id", "r03");
        threeLvOkReq.put("trigger", "显式重建");
        threeLvOkReq.put("reason", "三层跨层兄弟校验失败增量传播测试");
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

        CallContext threeLvCtx = registry.newCallContext();
        JsonNode threeLvResp = threeLvCtx.call(UnitCapabilities.REGENERATE, threeLvOkReq);
        assertThat(threeLvResp.has("ok")).as("3 层跨层传播正常路径必须成功: " + threeLvResp).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(threeLvOkReq, threeLvResp, threeLvCtx.attachments())).isEmpty();

        JsonNode ok3 = threeLvResp.get("ok");
        assertThat(ok3.get("regenerated").booleanValue()).isTrue();
        assertThat(ok3.get("new_target_instance_id").textValue()).isEqualTo("r08");

        List<String> voided3 = new ArrayList<>();
        ok3.get("voided_ids").forEach(n -> voided3.add(n.textValue()));
        assertThat(voided3).containsExactly("r03", "r04", "r05", "r06", "r07");

        Map<String, JsonNode> after3ById = indexInstancesById(
                threeLvCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).path("after").path("instances")
        );
        for (String vid : List.of("r03", "r04", "r05", "r06", "r07")) {
            assertThat(after3ById.get(vid).get("voided").booleanValue()).isTrue();
            assertThat(after3ById.get(vid).get("voided_by").textValue()).isEqualTo("r08");
        }
        assertThat(after3ById.get("r03").get("void_reason").textValue()).isEqualTo("三层跨层兄弟校验失败增量传播测试");
        for (String propVid : List.of("r04", "r05", "r06", "r07")) {
            assertThat(after3ById.get(propVid).get("void_reason").textValue()).isEqualTo("因上游依赖重新生成而作废");
        }

        // Root 上的 consumer、post_consumer、sib_consumer 均已重置为 "待处理" 且无残留结果
        for (JsonNode fNode : after3ById.get("r01").get("fields")) {
            String fn = fNode.get("field").textValue();
            if ("p1_f".equals(fn)) {
                assertThat(fNode.get("status").textValue()).isEqualTo("已确认");
            } else {
                assertThat(fNode.get("status").textValue()).isEqualTo("待处理");
                assertThat(fNode.has("result")).isFalse();
            }
        }

        JsonNode rf3 = ok3.get("regenerated_fields");
        assertThat(rf3).hasSize(5);
        assertThat(rf3.get(0)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r02","field":"c_f","position":"inst/s1[r01]/p1_f[r02]/c_f","reason":"起点换绑","after_status":"已确认"}
                """));
        assertThat(rf3.get(1)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r02","field":"dep_list","position":"inst/s1[r01]/p1_f[r02]/dep_list","reason":"依赖传播","after_status":"待处理"}
                """));
        assertThat(rf3.get(2)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r01","field":"consumer","position":"inst/s1[r01]/consumer","reason":"依赖传播","after_status":"待处理"}
                """));
        assertThat(rf3.get(3)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r01","field":"post_consumer","position":"inst/s1[r01]/post_consumer","reason":"依赖传播","after_status":"待处理"}
                """));
        assertThat(rf3.get(4)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r01","field":"sib_consumer","position":"inst/s1[r01]/sib_consumer","reason":"依赖传播","after_status":"待处理"}
                """));

        // ②a 3 层树中途调用期 AI 失败部分提交路径（Mid.sib_f 失败作废 r04 后，外层循环尚未进入 Root 即在 Mid 中途失败）
        Map<String, String> threeLvMidAbortScripts = new LinkedHashMap<>();
        threeLvMidAbortScripts.put("FAKE_AI_NO_MATCH", """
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
                """);
        threeLvMidAbortScripts.put("AI_OUTPUT_INVALID", """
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
                      "reply_json": { "conclusion": "否", "evidence_quotes": ["不存在引文"], "reason": "模拟输出无效" }
                    }
                  ]
                }
                """);

        for (Map.Entry<String, String> abortEntry : threeLvMidAbortScripts.entrySet()) {
            String expectedErr = abortEntry.getKey();
            try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
                ObjectNode before = UnitStateSeeder.seed(
                        sb.dataSource(),
                        threeLvState.deepCopy(),
                        true,
                        UnitCapabilities.REGENERATE
                );
                ObjectNode body = NF.objectNode();
                body.put("target_instance_id", "r03");
                body.put("trigger", "显式重建");
                body.put("reason", "三层中途AI失败G2测试");
                body.set("fake_ai", MAPPER.readTree(abortEntry.getValue()));

                UnitRuntimeService svc = new UnitRuntimeService(sb.dataSource());
                assertThatThrownBy(() -> svc.regenerateFromJson(body, true))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode().name()).isEqualTo(expectedErr));

                ObjectNode after = UnitStateExporter.read(sb.dataSource());
                ObjectNode errResp = NF.objectNode().put("error", expectedErr);
                ObjectNode fullReq = body.deepCopy();
                fullReq.set("state", threeLvState.deepCopy());

                assertThat(UnitStateExpectation.verify(
                        UnitCapabilities.REGENERATE,
                        fullReq,
                        errResp,
                        before,
                        after
                )).as("3 层中途 AI 失败 [" + expectedErr + "] 部分提交后必须满足全量不变量与 G2").isEmpty();

                JdbcTransactions.read(sb.dataSource(), conn -> {
                    long r08RowId = queryInstanceRowId(conn, "r08");
                    for (String vid : List.of("r03", "r04", "r05", "r06", "r07")) {
                        assertInstanceVoidedState(conn, vid, true, r08RowId);
                    }
                    assertInstanceVoidedState(conn, "r08", false, null);
                    assertZeroBrokenReferencesSqlG2(conn);
                    return null;
                });
            }
        }

        // 5.2 4 层实例树（Root r01 -> Upper r02 -> Mid r03 -> Leaf r04）：
        //     Mid 自身无 PENDING 字段且配置引用 {c_f.val} 的自然语言 type_check，Upper 含依赖 {m_f.sib_f} 的复合列表
        //     dep_list(r05)，Root 含按引用传参 {u_f.dep_list} 并内部持有指向 r05 引用的 consumer(r06)。
        //     既验证连续跨两层增量依赖传播，又验证 Mid 在第 4 步执行自然语言 type_check 触发 FAKE_AI_NO_MATCH /
        //     AI_OUTPUT_INVALID 部分提交时的跨多层 G2 守恒。
        ObjectNode fourLvState = buildFourLevelMidNlTypeCheckPropagationState();

        // ① 4 层树正常完成路径
        ObjectNode fourLvOkReq = NF.objectNode();
        fourLvOkReq.set("state", fourLvState.deepCopy());
        fourLvOkReq.put("target_instance_id", "r04");
        fourLvOkReq.put("trigger", "显式重建");
        fourLvOkReq.put("reason", "四层跨两层增量传播正常完成测试");
        fourLvOkReq.set("fake_ai", MAPPER.readTree("""
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "叶值" },
                      "reply_json": { "found": true, "value": "20", "quote": "20" }
                    },
                    {
                      "call_kind": "类型校验（自然语言）",
                      "reply_json": { "conclusion": "是", "reason": "中层口径一致" }
                    }
                  ]
                }
                """));

        CallContext fourLvCtx = registry.newCallContext();
        JsonNode fourLvResp = fourLvCtx.call(UnitCapabilities.REGENERATE, fourLvOkReq);
        assertThat(fourLvResp.has("ok")).as("4 层跨两层传播正常路径必须成功: " + fourLvResp).isTrue();
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.REGENERATE)
                .verify(fourLvOkReq, fourLvResp, fourLvCtx.attachments())).isEmpty();

        JsonNode ok4 = fourLvResp.get("ok");
        assertThat(ok4.get("new_target_instance_id").textValue()).isEqualTo("r07");
        List<String> voided4 = new ArrayList<>();
        ok4.get("voided_ids").forEach(n -> voided4.add(n.textValue()));
        assertThat(voided4).containsExactly("r04", "r05", "r06");

        JsonNode rf4 = ok4.get("regenerated_fields");
        assertThat(rf4).hasSize(3);
        assertThat(rf4.get(0)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r03","field":"c_f","position":"inst/s1[r01]/u_f[r02]/m_f[r03]/c_f","reason":"起点换绑","after_status":"已确认"}
                """));
        assertThat(rf4.get(1)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r02","field":"dep_list","position":"inst/s1[r01]/u_f[r02]/dep_list","reason":"依赖传播","after_status":"待处理"}
                """));
        assertThat(rf4.get(2)).isEqualTo(MAPPER.readTree("""
                {"instance_id":"r01","field":"consumer","position":"inst/s1[r01]/consumer","reason":"依赖传播","after_status":"待处理"}
                """));

        // ②b 4 层树在 Mid 第 4 步自然语言 type_check 触发 FAKE_AI_NO_MATCH 与 AI_OUTPUT_INVALID 部分提交路径
        Map<String, String> fourLvMidTcAbortScripts = new LinkedHashMap<>();
        fourLvMidTcAbortScripts.put("FAKE_AI_NO_MATCH", """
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
                """);
        fourLvMidTcAbortScripts.put("AI_OUTPUT_INVALID", """
                {
                  "format": "baton-fake-ai/1",
                  "steps": [
                    {
                      "call_kind": "抽取",
                      "match": { "field_name": "叶值" },
                      "reply_json": { "found": true, "value": "20", "quote": "20" }
                    },
                    {
                      "call_kind": "类型校验（自然语言）",
                      "reply_json": { "conclusion": "否", "involved_fields": ["不存在字段"], "reason": "非法涉及字段" }
                    }
                  ]
                }
                """);

        for (Map.Entry<String, String> abortEntry : fourLvMidTcAbortScripts.entrySet()) {
            String expectedErr = abortEntry.getKey();
            try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
                ObjectNode before = UnitStateSeeder.seed(
                        sb.dataSource(),
                        fourLvState.deepCopy(),
                        true,
                        UnitCapabilities.REGENERATE
                );
                ObjectNode body = NF.objectNode();
                body.put("target_instance_id", "r04");
                body.put("trigger", "显式重建");
                body.put("reason", "四层Mid第4步自然语言类型校验中途失败G2测试");
                body.set("fake_ai", MAPPER.readTree(abortEntry.getValue()));

                UnitRuntimeService svc = new UnitRuntimeService(sb.dataSource());
                assertThatThrownBy(() -> svc.regenerateFromJson(body, true))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode().name()).isEqualTo(expectedErr));

                ObjectNode after = UnitStateExporter.read(sb.dataSource());
                ObjectNode errResp = NF.objectNode().put("error", expectedErr);
                ObjectNode fullReq = body.deepCopy();
                fullReq.set("state", fourLvState.deepCopy());

                assertThat(UnitStateExpectation.verify(
                        UnitCapabilities.REGENERATE,
                        fullReq,
                        errResp,
                        before,
                        after
                )).as("4 层 Mid 第 4 步自然语言 type_check 失败 [" + expectedErr + "] 部分提交后必须满足 G2").isEmpty();

                // 核验最后一条失败日志精确发生在 Mid(r03) 的 "类型校验（自然语言）"
                JsonNode logs = after.get("ai_call_logs");
                JsonNode lastLog = logs.get(logs.size() - 1);
                assertThat(lastLog.get("call_kind").textValue()).isEqualTo("类型校验（自然语言）");
                assertThat(lastLog.get("instance_position").textValue()).isEqualTo("inst/s1[r01]/u_f[r02]/m_f[r03]");
                assertThat(lastLog.get("status").textValue()).isEqualTo("FAILED");

                JdbcTransactions.read(sb.dataSource(), conn -> {
                    long r07RowId = queryInstanceRowId(conn, "r07");
                    for (String vid : List.of("r04", "r05", "r06")) {
                        assertInstanceVoidedState(conn, vid, true, r07RowId);
                    }
                    assertInstanceVoidedState(conn, "r07", false, null);
                    assertZeroBrokenReferencesSqlG2(conn);
                    return null;
                });
            }
        }
    }

    static void assertZeroBrokenReferencesSqlG2(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM run_field_value fv
                JOIN run_field_state fs ON fs.id = fv.field_state_id
                JOIN run_instance host ON host.id = fs.instance_id
                LEFT JOIN run_instance ch ON ch.id = fv.child_instance_id
                LEFT JOIN run_instance rf ON rf.id = fv.ref_instance_id
                LEFT JOIN run_instance li ON li.id = fv.list_item_instance_id
                WHERE host.voided = 0
                  AND ((ch.id IS NOT NULL AND ch.voided = 1)
                    OR (rf.id IS NOT NULL AND rf.voided = 1)
                    OR (li.id IS NOT NULL AND li.voided = 1))
                """);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).as("活跃实例字段不得持有任何指向已作废节点的引用 (G2)").isZero();
        }
    }

    static ObjectNode buildThreeLevelSiblingFailurePropagationState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/regen_3lv/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "底层叶节点",
                      "sentence": "叶数值{val}。",
                      "fields": [
                        {
                          "identifier": "val",
                          "name": "叶值",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "底层叶数值"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/dep_item",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "受控列表项",
                      "params": [
                        {
                          "identifier": "floor_in",
                          "name": "底线入参",
                          "quantity": "必填",
                          "type": "def/core/number"
                        }
                      ],
                      "sentence": "项标{tag}。",
                      "fields": [
                        {
                          "identifier": "tag",
                          "name": "项标签",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "受控项标签"
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{$floor_in} 不低于 0"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/mid",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "中层宿主",
                      "sentence": "叶{c_f}，底线{sib_f}，派生表{dep_list}，核准{mid_audit}。",
                      "fields": [
                        {
                          "identifier": "c_f",
                          "name": "叶槽位",
                          "quantity": "必填",
                          "type": "def/regen_3lv/leaf@1"
                        },
                        {
                          "identifier": "sib_f",
                          "name": "兄弟底线",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "中层底线数值",
                          "field_checks": [
                            {
                              "scope": "本身",
                              "form": "表达式",
                              "content": "{sib_f} 不高于 {c_f.val}"
                            }
                          ]
                        },
                        {
                          "identifier": "dep_list",
                          "name": "派生复合表",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/regen_3lv/dep_item@1",
                          "arguments": [
                            { "param": "floor_in", "value": "{sib_f}" }
                          ]
                        },
                        {
                          "identifier": "mid_audit",
                          "name": "中层核准",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "中层独立核准状态",
                          "field_checks": [
                            {
                              "scope": "本身",
                              "form": "自然语言",
                              "content": "{mid_audit} 与 {c_f.val} 档位匹配"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/consumer",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "跨层引用消费者",
                      "params": [
                        {
                          "identifier": "items_in",
                          "name": "候选列表",
                          "quantity": "列表",
                          "type": "def/regen_3lv/dep_item@1"
                        }
                      ],
                      "sentence": "选{picked}记{cnote}。",
                      "fields": [
                        {
                          "identifier": "picked",
                          "name": "选中项",
                          "quantity": "必填",
                          "ref_target": "$items_in",
                          "description": "按引用消费上层列表项"
                        },
                        {
                          "identifier": "cnote",
                          "name": "消费备注",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "消费说明文本"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/note_echo",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "后序传递消费者",
                      "params": [
                        {
                          "identifier": "note_in",
                          "name": "上游备注",
                          "quantity": "必填",
                          "type": "def/core/text"
                        }
                      ],
                      "sentence": "回声{etxt}。",
                      "fields": [
                        {
                          "identifier": "etxt",
                          "name": "回声文本",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "传递消费回声文本"
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{etxt} 不等于 {$note_in}"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/sib_echo",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "跨层按值消费者",
                      "params": [
                        {
                          "identifier": "sib_in",
                          "name": "底线入参",
                          "quantity": "必填",
                          "type": "def/core/number"
                        }
                      ],
                      "sentence": "底回{sval}。",
                      "fields": [
                        {
                          "identifier": "sval",
                          "name": "底回数值",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "跨层底线回显值"
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{sval} 等于 {$sib_in}"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/root",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "顶层宿主",
                      "sentence": "中{p1_f}，消费{consumer}，传递{post_consumer}，底回{sib_consumer}。",
                      "fields": [
                        {
                          "identifier": "p1_f",
                          "name": "中层单元",
                          "quantity": "必填",
                          "type": "def/regen_3lv/mid@1"
                        },
                        {
                          "identifier": "consumer",
                          "name": "引用消费单元",
                          "quantity": "必填",
                          "type": "def/regen_3lv/consumer@1",
                          "arguments": [
                            { "param": "items_in", "value": "{p1_f.dep_list}" }
                          ]
                        },
                        {
                          "identifier": "post_consumer",
                          "name": "传递后序单元",
                          "quantity": "必填",
                          "type": "def/regen_3lv/note_echo@1",
                          "arguments": [
                            { "param": "note_in", "value": "{consumer.cnote}" }
                          ]
                        },
                        {
                          "identifier": "sib_consumer",
                          "name": "按值跨层单元",
                          "quantity": "必填",
                          "type": "def/regen_3lv/sib_echo@1",
                          "arguments": [
                            { "param": "sib_in", "value": "{p1_f.sib_f}" }
                          ]
                        }
                      ]
                    }
                  ],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06", "r07"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/regen_3lv/root@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "叶初50叶新20，底线40，项甲，核准，消费甲，回声甲，底回40。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/root@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "p1_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~19"] }, "status": "已确认" }
                        },
                        {
                          "field": "consumer", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r05", "source": { "kind": "原文", "materials": ["src/d1/15~23"] }, "status": "已确认" }
                        },
                        {
                          "field": "post_consumer", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r06", "source": { "kind": "原文", "materials": ["src/d1/25~27"] }, "status": "已确认" }
                        },
                        {
                          "field": "sib_consumer", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r07", "source": { "kind": "原文", "materials": ["src/d1/29~32"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/mid@1",
                      "parent_instance_id": "r01",
                      "parent_field": "p1_f",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~19", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "c_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/1~8"] }, "status": "已确认" }
                        },
                        {
                          "field": "sib_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "40", "source": { "kind": "原文", "materials": ["src/d1/12~13"] }, "status": "已确认" }
                        },
                        {
                          "field": "dep_list", "quantity": "列表", "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1, "item_id": "r04", "value_kind": "下层实例", "child_instance_id": "r04",
                              "source": { "kind": "原文", "materials": ["src/d1/15~16"] }, "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "mid_audit", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "核准", "source": { "kind": "原文", "materials": ["src/d1/18~19"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/leaf@1",
                      "parent_instance_id": "r02",
                      "parent_field": "c_f",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~8", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "val", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "50", "source": { "kind": "原文", "materials": ["src/d1/3~4"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/dep_item@1",
                      "parent_instance_id": "r02",
                      "parent_field": "dep_list",
                      "item_seq": 1,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/15~16", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "tag", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "项甲", "source": { "kind": "原文", "materials": ["src/d1/15~16"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r05",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/consumer@1",
                      "parent_instance_id": "r01",
                      "parent_field": "consumer",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/15~23", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "picked", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "引用", "ref_target_id": "r04", "source": { "kind": "原文", "materials": ["src/d1/15~16"] }, "status": "已确认" }
                        },
                        {
                          "field": "cnote", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "消费甲", "source": { "kind": "原文", "materials": ["src/d1/21~23"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/note_echo@1",
                      "parent_instance_id": "r01",
                      "parent_field": "post_consumer",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/25~27", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "etxt", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "回声甲", "source": { "kind": "原文", "materials": ["src/d1/25~27"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r07",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/sib_echo@1",
                      "parent_instance_id": "r01",
                      "parent_field": "sib_consumer",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/29~32", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "sval", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "40", "source": { "kind": "原文", "materials": ["src/d1/31~32"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """);
    }

    static ObjectNode buildFourLevelMidNlTypeCheckPropagationState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/regen_3lv/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "底层叶节点",
                      "sentence": "叶数值{val}。",
                      "fields": [
                        {
                          "identifier": "val",
                          "name": "叶值",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "底层叶数值"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/dep_item",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "受控列表项",
                      "params": [
                        {
                          "identifier": "floor_in",
                          "name": "底线入参",
                          "quantity": "必填",
                          "type": "def/core/number"
                        }
                      ],
                      "sentence": "项标{tag}。",
                      "fields": [
                        {
                          "identifier": "tag",
                          "name": "项标签",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "受控项标签"
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{$floor_in} 不低于 0"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/mid_tc",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "带类型校验中层",
                      "sentence": "叶{c_f}，底线{sib_f}，备注{mid_note}。",
                      "fields": [
                        {
                          "identifier": "c_f",
                          "name": "叶槽位",
                          "quantity": "必填",
                          "type": "def/regen_3lv/leaf@1"
                        },
                        {
                          "identifier": "sib_f",
                          "name": "兄弟底线",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "中层底线数值",
                          "field_checks": [
                            {
                              "scope": "本身",
                              "form": "表达式",
                              "content": "{sib_f} 不高于 {c_f.val}"
                            }
                          ]
                        },
                        {
                          "identifier": "mid_note",
                          "name": "中层备注",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "中层备注文本"
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "自然语言",
                          "content": "{c_f.val} 与 {mid_note} 口径一致"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/upper_tc",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "次上层宿主",
                      "sentence": "中层{m_f}，派生表{dep_list}。",
                      "fields": [
                        {
                          "identifier": "m_f",
                          "name": "中层槽位",
                          "quantity": "必填",
                          "type": "def/regen_3lv/mid_tc@1"
                        },
                        {
                          "identifier": "dep_list",
                          "name": "上层派生表",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/regen_3lv/dep_item@1",
                          "arguments": [
                            { "param": "floor_in", "value": "{m_f.sib_f}" }
                          ]
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/consumer",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "跨层引用消费者",
                      "params": [
                        {
                          "identifier": "items_in",
                          "name": "候选列表",
                          "quantity": "列表",
                          "type": "def/regen_3lv/dep_item@1"
                        }
                      ],
                      "sentence": "选{picked}记{cnote}。",
                      "fields": [
                        {
                          "identifier": "picked",
                          "name": "选中项",
                          "quantity": "必填",
                          "ref_target": "$items_in",
                          "description": "按引用消费上层列表项"
                        },
                        {
                          "identifier": "cnote",
                          "name": "消费备注",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "消费说明文本"
                        }
                      ]
                    },
                    {
                      "identifier": "def/regen_3lv/top_tc",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "四层顶宿主",
                      "sentence": "上层{u_f}，消费者{consumer}。",
                      "fields": [
                        {
                          "identifier": "u_f",
                          "name": "上层槽位",
                          "quantity": "必填",
                          "type": "def/regen_3lv/upper_tc@1"
                        },
                        {
                          "identifier": "consumer",
                          "name": "顶层消费者",
                          "quantity": "必填",
                          "type": "def/regen_3lv/consumer@1",
                          "arguments": [
                            { "param": "items_in", "value": "{u_f.dep_list}" }
                          ]
                        }
                      ]
                    }
                  ],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/regen_3lv/top_tc@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "叶初50叶新20，底线40，备核准，项甲，消费甲。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/top_tc@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "u_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~20"] }, "status": "已确认" }
                        },
                        {
                          "field": "consumer", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r06", "source": { "kind": "原文", "materials": ["src/d1/19~24"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/upper_tc@1",
                      "parent_instance_id": "r01",
                      "parent_field": "u_f",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~20", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "m_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/1~17"] }, "status": "已确认" }
                        },
                        {
                          "field": "dep_list", "quantity": "列表", "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1, "item_id": "r05", "value_kind": "下层实例", "child_instance_id": "r05",
                              "source": { "kind": "原文", "materials": ["src/d1/19~20"] }, "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/mid_tc@1",
                      "parent_instance_id": "r02",
                      "parent_field": "m_f",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~17", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "c_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r04", "source": { "kind": "原文", "materials": ["src/d1/1~8"] }, "status": "已确认" }
                        },
                        {
                          "field": "sib_f", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "40", "source": { "kind": "原文", "materials": ["src/d1/12~13"] }, "status": "已确认" }
                        },
                        {
                          "field": "mid_note", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "核准", "source": { "kind": "原文", "materials": ["src/d1/16~17"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/leaf@1",
                      "parent_instance_id": "r03",
                      "parent_field": "c_f",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/1~8", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "val", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "50", "source": { "kind": "原文", "materials": ["src/d1/3~4"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r05",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/dep_item@1",
                      "parent_instance_id": "r02",
                      "parent_field": "dep_list",
                      "item_seq": 1,
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/19~20", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "tag", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "项甲", "source": { "kind": "原文", "materials": ["src/d1/19~20"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/regen_3lv/consumer@1",
                      "parent_instance_id": "r01",
                      "parent_field": "consumer",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1/19~24", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "picked", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "引用", "ref_target_id": "r05", "source": { "kind": "原文", "materials": ["src/d1/19~20"] }, "status": "已确认" }
                        },
                        {
                          "field": "cnote", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "消费甲", "source": { "kind": "原文", "materials": ["src/d1/22~24"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """);
    }
}
