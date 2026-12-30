package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.ReconStateExpectation;
import me.mzj.baton.lang.run.state.ReconStateExporter;
import me.mzj.baton.lang.run.state.ReconStateSeeder;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitException;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.8（子目标 5/6）H2 单元与第 8 层引擎反例单测矩阵（获批方案第六章 6.2 节第 3 条）：
 * <ol>
 *   <li>{@code unit.reconstruct}（16 项）、{@code run.execute}（20 项）、{@code run.resume}（16 项）及步骤 5.1
 *       三个骨架能力（16 / 11 / 5 项）错误码白名单双向精确守卫；</li>
 *   <li>{@code TC-RUN-RECON.json} 全量 86 条用例（29 + 36 + 21）同源 {@link CaseRunner} 逐字节规范键序与十项强不变量回归；</li>
 *   <li>三个能力在完整 11 键非空第 C 级状态上的第 0–3 层跨层与同层左起错误优先级抢占及零副作用核验；</li>
 *   <li>同一复合实例因下层重生成重新执行终态还原检查时，相同区间 {@code unassigned} 幂等去重不重复插行、不重复生 {@code "未归属"} 问题；</li>
 *   <li>父实例因遗漏重生成期间，新建子实例在自底向上还原检查检出遗漏时直接转交用户引导（不嵌套二次重建、不落表子实例当轮未归属）；</li>
 *   <li>{@code eliminated_by_field_ident > 64}、{@code instance_position > 512}、多条遗漏合并 {@code reason > 2000}、
 *       字段字面量 {@code > 4000} 触发 {@code STORAGE_CONFLICT} 时整单原子回滚（含 {@code run.execute} 已传 {@code raw_docs}
 *       零残留，{@code after == before}）；</li>
 *   <li>调用期三类 AI 错误（{@code FAKE_AI_NO_MATCH}、{@code AI_INVOCATION_FAILED}、{@code AI_OUTPUT_INVALID}）提交保留前序已落表轨迹
 *       与末尾 {@code FAILED} {@code ai_call_log}（且不写脏 {@code ai_cache}）。</li>
 * </ol>
 */
class ReconRuntimeAndEngineCounterexampleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    // =========================================================================
    // 1. 错误码白名单双向精确守卫（含 5.1 三个骨架能力零漂移核对）
    // =========================================================================

    @Test
    void capabilityErrorCodeWhitelistsEnforceBidirectionalExactGuardsAcrossUnitAndRunLayers() {
        assertThat(UnitErrorCode.values()).hasSize(33);

        Set<UnitErrorCode> expectedUnitRecon16 = EnumSet.of(
                UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                UnitErrorCode.FORMAT_KEY_UNKNOWN,
                UnitErrorCode.FORMAT_KEY_MISSING,
                UnitErrorCode.FORMAT_VALUE_INVALID,
                UnitErrorCode.INSTANCE_ID_INVALID,
                UnitErrorCode.PARAM_BINDING_INVALID,
                UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                UnitErrorCode.INSTANCE_NOT_FOUND,
                UnitErrorCode.INSTANCE_IMMUTABLE,
                UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                UnitErrorCode.MODEL_INSTANCE_DISABLED,
                UnitErrorCode.FAKE_AI_NO_MATCH,
                UnitErrorCode.AI_INVOCATION_FAILED,
                UnitErrorCode.AI_OUTPUT_INVALID,
                UnitErrorCode.STORAGE_CONFLICT
        );
        assertBidirectionalUnitWhitelist(UnitCapabilities.RECONSTRUCT, expectedUnitRecon16, 16);

        Set<RunErrorCode> expectedRunExecute20 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.MATERIAL_POSITION_INVALID,
                RunErrorCode.MATERIAL_CONTENT_EMPTY,
                RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ENTRY_PARAMS_UNBOUND,
                RunErrorCode.MATERIAL_DOC_NOT_FOUND,
                RunErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_DISABLED,
                RunErrorCode.FAKE_AI_NO_MATCH,
                RunErrorCode.AI_INVOCATION_FAILED,
                RunErrorCode.AI_OUTPUT_INVALID,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertBidirectionalRunWhitelist(RunCapabilities.EXECUTE, expectedRunExecute20, 20);

        Set<RunErrorCode> expectedRunResume16 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_DISABLED,
                RunErrorCode.FAKE_AI_NO_MATCH,
                RunErrorCode.AI_INVOCATION_FAILED,
                RunErrorCode.AI_OUTPUT_INVALID,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertBidirectionalRunWhitelist(RunCapabilities.RESUME, expectedRunResume16, 16);

        // 5.1 三个骨架能力双向精确白名单守卫（16 / 11 / 5 项零漂移）
        Set<RunErrorCode> expectedStartSkeleton16 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.MATERIAL_POSITION_INVALID,
                RunErrorCode.MATERIAL_CONTENT_EMPTY,
                RunErrorCode.STEP_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ENTRY_PARAMS_UNBOUND,
                RunErrorCode.MATERIAL_DOC_NOT_FOUND,
                RunErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                RunErrorCode.STEP_SCRIPT_NO_MATCH,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertBidirectionalRunWhitelist(RunCapabilities.START_SKELETON, expectedStartSkeleton16, 16);

        Set<RunErrorCode> expectedResumeSkeleton11 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.STEP_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                RunErrorCode.STEP_SCRIPT_NO_MATCH,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertBidirectionalRunWhitelist(RunCapabilities.RESUME_SKELETON, expectedResumeSkeleton11, 11);

        Set<RunErrorCode> expectedGetState5 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND
        );
        assertBidirectionalRunWhitelist(RunCapabilities.GET_STATE, expectedGetState5, 5);
    }

    // =========================================================================
    // 2. TC-RUN-RECON 全量 86 条封板用例逐字节规范键序与后状态十项不变量核对
    // =========================================================================

    @Test
    void tcRunReconAll86SealedCasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group;
        try (InputStream in = ReconRuntimeAndEngineCounterexampleTest.class
                .getResourceAsStream("/lang/TC-RUN-RECON.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-RECON");
        assertThat(group.cases()).hasSize(86);

        CaseRunner runner = CaseRunner.createDefault();
        Map<String, Integer> countByCap = new HashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            countByCap.merge(item.capability(), 1, Integer::sum);
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " (" + item.capability() + ") 失败: " + result.failureReason())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 响应 JSON 规范键序须逐字节匹配期望")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(countByCap)
                .containsEntry(UnitCapabilities.RECONSTRUCT, 29)
                .containsEntry(RunCapabilities.EXECUTE, 36)
                .containsEntry(RunCapabilities.RESUME, 21)
                .hasSize(3);
    }

    // =========================================================================
    // 3. 三个新能力的第 0–3 层跨层与同层错误优先级抢占及完整 11 键非空库零副作用
    // =========================================================================

    @Test
    void layer0To3CrossLayerAndIntraLayerErrorPrioritiesHoldWithZeroSideEffectsOnFull11KeyState() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        ObjectNode emptyScript = (ObjectNode) MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}");

        // 3.1 第 0 层（1）：顶层非对象与无 state 空对象 {} 均挂 10 键空快照并返回 FORMAT_STRUCTURE_INVALID
        for (String cap : List.of(UnitCapabilities.RECONSTRUCT, RunCapabilities.EXECUTE, RunCapabilities.RESUME)) {
            for (JsonNode badTop : List.of(
                    NF.nullNode(),
                    NF.arrayNode(),
                    NF.textNode("not-an-object"),
                    NF.numberNode(99),
                    NF.booleanNode(false),
                    NF.objectNode()
            )) {
                CallContext ctx = registry.newCallContext();
                JsonNode resp = ctx.call(cap, badTop);
                assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
                String attachKey = UnitCapabilities.RECONSTRUCT.equals(cap)
                        ? UnitCapabilities.STATE_ATTACHMENT
                        : RunCapabilities.STATE_ATTACHMENT;
                JsonNode states = ctx.attachments().get(attachKey);
                assertThat(states).isNotNull();
                assertThat(CanonicalJsonPrinter.printJsonNode(states.get("before")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(ReconStateExporter.emptyState()));
                assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
                assertThat(ReconStateExpectation.forCapability(cap)
                        .verify(badTop, resp, ctx.attachments())).isEmpty();
            }

            // 第 0 层（2）：前置 state 损坏时统一抛 CapabilityInputException，绝不伪装为业务错误码
            ObjectNode badStateReq = NF.objectNode();
            badStateReq.set("state", MAPPER.readTree("{\"unassigned\":\"not-an-array\"}"));
            assertThatThrownBy(() -> registry.newCallContext().call(cap, badStateReq))
                    .isInstanceOf(CapabilityInputException.class)
                    .hasCauseInstanceOf(StateRejectedException.class);
        }

        // 构造完整 11 键均非空的第 C 级前置状态
        ObjectNode full11State = buildFull11KeyNonEmptyPriorityState();
        assertThat(full11State.size()).isEqualTo(11);
        for (String key : List.of(
                "finalized", "designs", "allocated_ids", "executions", "material_docs",
                "instances", "problems", "unassigned", "model_instances", "ai_cache", "ai_call_logs"
        )) {
            assertThat(full11State.has(key)).as("必须含键 " + key).isTrue();
            assertThat(full11State.get(key).isEmpty()).as("切片 " + key + " 必须非空").isFalse();
        }

        // 3.2 仅携带 {"state": full11State}（剥离后 body 为空）：
        //     run.execute 报 FORMAT_STRUCTURE_INVALID；unit.reconstruct 与 run.resume 报 FORMAT_KEY_MISSING
        ObjectNode onlyStateReq = NF.objectNode();
        onlyStateReq.set("state", full11State.deepCopy());
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, onlyStateReq, "FORMAT_STRUCTURE_INVALID");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, onlyStateReq, "FORMAT_KEY_MISSING");
        assertErrorAndZeroSideEffects(registry, RunCapabilities.RESUME, onlyStateReq, "FORMAT_KEY_MISSING");

        // 3.3 unit.reconstruct 第 1 -> 3 层优先级
        // 第 1 层：null / {} (如 root_params: {}) / [] 抢占未知键与缺键
        for (JsonNode emptyContainer : List.of(NF.nullNode(), NF.objectNode(), NF.arrayNode())) {
            ObjectNode req = NF.objectNode();
            req.set("state", full11State.deepCopy());
            req.set("root_params", emptyContainer.deepCopy());
            req.put("unknown_key", "v");
            assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, req, "FORMAT_STRUCTURE_INVALID");
        }
        // 未知键抢占缺必填键
        ObjectNode uUnknown = NF.objectNode();
        uUnknown.set("state", full11State.deepCopy());
        uUnknown.put("extra_unknown", 1);
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uUnknown, "FORMAT_KEY_UNKNOWN");
        // 缺必填键抢占第 2 层词法错误
        ObjectNode uMissing = NF.objectNode();
        uMissing.set("state", full11State.deepCopy());
        uMissing.put("instance_id", "BAD_ID");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uMissing, "FORMAT_KEY_MISSING");

        // 第 2 层左起：① instance_id -> ② bubble_unassigned -> ③ root_params -> ④ model_instance / prompt_version -> ⑤ fake_ai
        ObjectNode uL2Step1 = NF.objectNode();
        uL2Step1.set("state", full11State.deepCopy());
        uL2Step1.put("instance_id", "BAD_ID");
        uL2Step1.put("bubble_unassigned", "not-bool");
        uL2Step1.put("root_params", "not-obj");
        uL2Step1.put("model_instance", "bad model!");
        uL2Step1.put("fake_ai", "not-script");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uL2Step1, "INSTANCE_ID_INVALID");

        ObjectNode uL2Step2 = uL2Step1.deepCopy().put("instance_id", "r01");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uL2Step2, "FORMAT_VALUE_INVALID");

        ObjectNode uL2Step3 = uL2Step2.deepCopy().put("bubble_unassigned", true);
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uL2Step3, "PARAM_BINDING_INVALID");

        ObjectNode uL2Step4a = uL2Step3.deepCopy();
        uL2Step4a.remove("root_params");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uL2Step4a, "FORMAT_VALUE_INVALID");

        ObjectNode uL2Step4b = uL2Step4a.deepCopy()
                .put("model_instance", "fake-default")
                .put("prompt_version", "../bad");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uL2Step4b, "FORMAT_VALUE_INVALID");

        ObjectNode uL2Step5 = uL2Step4b.deepCopy().put("prompt_version", "v1");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uL2Step5, "FAKE_AI_SCRIPT_INVALID");

        // 第 3 层：① INSTANCE_NOT_FOUND（不存在 r99 / 叶子 r04）-> ② INSTANCE_IMMUTABLE（已作废 r05 / 已完成 r06）
        //        -> ③ R6 内置实例 r03 (FORMAT_VALUE_INVALID) -> ④ PARAM_BINDING_INVALID -> ⑤ INSTANCE_MATERIAL_EMPTY (r07)
        //        -> ⑥ MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED
        for (String notFoundId : List.of("r99", "r04", "r" + "9".repeat(33))) {
            ObjectNode req = baseUnitReconReq(full11State, notFoundId, emptyScript)
                    .put("model_instance", "no-such-model");
            assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, req, "INSTANCE_NOT_FOUND");
        }
        for (String immutableId : List.of("r05", "r06")) {
            ObjectNode req = baseUnitReconReq(full11State, immutableId, emptyScript)
                    .put("model_instance", "no-such-model");
            assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, req, "INSTANCE_IMMUTABLE");
        }
        ObjectNode uR6Req = baseUnitReconReq(full11State, "r03", emptyScript)
                .put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uR6Req, "FORMAT_VALUE_INVALID");

        ObjectNode uParamSemReq = baseUnitReconReq(full11State, "r07", emptyScript);
        uParamSemReq.set("root_params", MAPPER.readTree("{\"undeclared_p\":{\"kind\":\"value\",\"value\":\"1\"}}"));
        uParamSemReq.put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uParamSemReq, "PARAM_BINDING_INVALID");

        ObjectNode uEmptyMatReq = baseUnitReconReq(full11State, "r07", emptyScript)
                .put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uEmptyMatReq, "INSTANCE_MATERIAL_EMPTY");

        ObjectNode uModelNotFoundReq = baseUnitReconReq(full11State, "r01", emptyScript)
                .put("model_instance", "no-such-model");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uModelNotFoundReq, "MODEL_INSTANCE_NOT_FOUND");

        ObjectNode uModelDisabledReq = baseUnitReconReq(full11State, "r01", emptyScript)
                .put("model_instance", "mi-disabled");
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, uModelDisabledReq, "MODEL_INSTANCE_DISABLED");

        // 3.4 run.execute 第 1 -> 3 层优先级
        // 第 1 层：互斥 raw_docs 与 materials 同时提供 -> FORMAT_STRUCTURE_INVALID；同时缺失 -> FORMAT_KEY_MISSING
        ObjectNode exBothMats = NF.objectNode();
        exBothMats.set("state", full11State.deepCopy());
        exBothMats.put("execution_id", "r10");
        exBothMats.set("raw_docs", MAPPER.readTree("[\"正文\"]"));
        exBothMats.set("materials", MAPPER.readTree("[\"src/d1\"]"));
        exBothMats.set("fake_ai", emptyScript.deepCopy());
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exBothMats, "FORMAT_STRUCTURE_INVALID");

        ObjectNode exNeitherMats = NF.objectNode();
        exNeitherMats.set("state", full11State.deepCopy());
        exNeitherMats.put("execution_id", "BAD");
        exNeitherMats.set("fake_ai", emptyScript.deepCopy());
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exNeitherMats, "FORMAT_KEY_MISSING");

        // 第 2 层左起：① execution_id -> ② raw_docs / materials -> ③ model_instance / prompt_version -> ④ fake_ai
        ObjectNode exL2Step1 = NF.objectNode();
        exL2Step1.set("state", full11State.deepCopy());
        exL2Step1.put("execution_id", "BAD_EXEC");
        exL2Step1.put("raw_docs", 123);
        exL2Step1.put("model_instance", 456);
        exL2Step1.put("fake_ai", "bad-script");
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exL2Step1, "EXECUTION_ID_INVALID");

        ObjectNode exL2Step2RawNotArr = exL2Step1.deepCopy().put("execution_id", "r10");
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exL2Step2RawNotArr, "FORMAT_VALUE_INVALID");

        ObjectNode exL2Step2ContentBlank = exL2Step2RawNotArr.deepCopy();
        exL2Step2ContentBlank.set("raw_docs", MAPPER.readTree("[{\"content\":\"   \"}]"));
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exL2Step2ContentBlank, "MATERIAL_CONTENT_EMPTY");

        ObjectNode exL2Step2MatPosBad = exL2Step2RawNotArr.deepCopy();
        exL2Step2MatPosBad.remove("raw_docs");
        exL2Step2MatPosBad.set("materials", MAPPER.readTree("[\"bad_pos\"]"));
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exL2Step2MatPosBad, "MATERIAL_POSITION_INVALID");

        ObjectNode exL2Step3ModelNonText = exL2Step2RawNotArr.deepCopy();
        exL2Step3ModelNonText.set("raw_docs", MAPPER.readTree("[\"有效正文\"]"));
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exL2Step3ModelNonText, "FORMAT_VALUE_INVALID");

        ObjectNode exL2Step4FakeAi = exL2Step3ModelNonText.deepCopy().put("model_instance", "fake-default");
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, exL2Step4FakeAi, "FAKE_AI_SCRIPT_INVALID");

        // 第 3 层：① EXECUTION_NOT_FOUND (r99) -> ② PLAN_NOT_FOUND (r08 状态为已创建且无 plan，严格先于 EXECUTION_STATE_INVALID)
        //        -> ③ EXECUTION_STATE_INVALID (r01 执行中，有 plan) -> ④ ENTRY_PARAMS_UNBOUND (r09 已就绪但入口有参数)
        //        -> ⑤ MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS (r10 已就绪) -> ⑥ MODEL_INSTANCE_NOT_FOUND / DISABLED
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteRawReq(full11State, "r99", emptyScript).put("model_instance", "no-such-model"),
                "EXECUTION_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteRawReq(full11State, "r08", emptyScript).put("model_instance", "no-such-model"),
                "PLAN_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteRawReq(full11State, "r01", emptyScript).put("model_instance", "no-such-model"),
                "EXECUTION_STATE_INVALID"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteRawReq(full11State, "r09", emptyScript).put("model_instance", "no-such-model"),
                "ENTRY_PARAMS_UNBOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteMaterialsReq(full11State, "r10", "[\"src/d9\"]", emptyScript)
                        .put("model_instance", "no-such-model"),
                "MATERIAL_DOC_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteMaterialsReq(full11State, "r10", "[\"src/d1/1~999\"]", emptyScript)
                        .put("model_instance", "no-such-model"),
                "MATERIAL_RANGE_OUT_OF_BOUNDS"
        );
        // 传 raw_docs 时遇到 MODEL_INSTANCE_NOT_FOUND / DISABLED 同样前置拦截回滚，零文档登记残留
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteRawReq(full11State, "r10", emptyScript).put("model_instance", "no-such-model"),
                "MODEL_INSTANCE_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                baseRunExecuteRawReq(full11State, "r10", emptyScript).put("model_instance", "mi-disabled"),
                "MODEL_INSTANCE_DISABLED"
        );

        // 3.5 run.resume 第 2 -> 3 层优先级
        ObjectNode resL2Step1 = NF.objectNode();
        resL2Step1.set("state", full11State.deepCopy());
        resL2Step1.put("execution_id", "BAD_ID");
        resL2Step1.put("prompt_version", 999);
        resL2Step1.put("fake_ai", 123);
        assertErrorAndZeroSideEffects(registry, RunCapabilities.RESUME, resL2Step1, "EXECUTION_ID_INVALID");

        ObjectNode resL2Step2 = resL2Step1.deepCopy().put("execution_id", "r01");
        assertErrorAndZeroSideEffects(registry, RunCapabilities.RESUME, resL2Step2, "FORMAT_VALUE_INVALID");

        ObjectNode resL2Step3 = resL2Step2.deepCopy().put("prompt_version", "v1");
        assertErrorAndZeroSideEffects(registry, RunCapabilities.RESUME, resL2Step3, "FAKE_AI_SCRIPT_INVALID");

        // 第 3 层：① EXECUTION_NOT_FOUND (r99) -> ② PLAN_NOT_FOUND (r08，先于 EXECUTION_STATE_INVALID)
        //        -> ③ EXECUTION_STATE_INVALID (r10 已就绪，先于 ROOT_INSTANCE_NOT_FOUND 与 MODEL_INSTANCE_*)
        //        -> ④ ROOT_INSTANCE_NOT_FOUND (r11 执行中但唯一根 r12 已作废) -> ⑤ MODEL_INSTANCE_NOT_FOUND / DISABLED
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.RESUME,
                baseRunResumeReq(full11State, "r99", emptyScript).put("model_instance", "no-such-model"),
                "EXECUTION_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.RESUME,
                baseRunResumeReq(full11State, "r08", emptyScript).put("model_instance", "no-such-model"),
                "PLAN_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.RESUME,
                baseRunResumeReq(full11State, "r10", emptyScript).put("model_instance", "no-such-model"),
                "EXECUTION_STATE_INVALID"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.RESUME,
                baseRunResumeReq(full11State, "r11", emptyScript).put("model_instance", "no-such-model"),
                "ROOT_INSTANCE_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.RESUME,
                baseRunResumeReq(full11State, "r01", emptyScript).put("model_instance", "no-such-model"),
                "MODEL_INSTANCE_NOT_FOUND"
        );
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.RESUME,
                baseRunResumeReq(full11State, "r01", emptyScript).put("model_instance", "mi-disabled"),
                "MODEL_INSTANCE_DISABLED"
        );
    }

    // =========================================================================
    // 4. 同实例相同区间终态 unassigned 幂等去重 & 父重生成期间子实例遗漏直交用户不嵌套二次重建
    // =========================================================================

    @Test
    void sameInstanceTerminalUnassignedDeduplicatesIdempotentlyAndChildOmissionDuringParentRegenNeverNestsSecondRegen()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 4.1 同一根实例 r01 先前已持久化了区间 src/d1/1~4 ("【前言】") 的上报未归属记录（seq=1 -> p1）；
        //     随后子实例 r02 因解锁矛盾重生成为 r03，r01 重新执行终态还原检查再次返回相同区间 "【前言】" + 新区间 "【附注】"：
        //     断言 "【前言】" 幂等去重不重复插行、不重复生成未归属问题，仅新区间 "【附注】" 分配 seq=2 并上报为新问题。
        JsonNode dedupResumeReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/recon_ce/child_pair",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "子配额",
                        "sentence": "下限{low}上限{high}。",
                        "fields": [
                          { "identifier": "low", "name": "下限", "quantity": "必填", "type": "def/core/number", "description": "下限值" },
                          { "identifier": "high", "name": "上限", "quantity": "必填", "type": "def/core/number", "description": "上限值" }
                        ],
                        "type_checks": [
                          { "scope": "本身", "form": "表达式", "content": "{low} 不高于 {high}" }
                        ]
                      },
                      {
                        "identifier": "def/recon_ce/parent_wrap",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "父包装",
                        "sentence": "单号{code}，含{sub}。",
                        "fields": [
                          { "identifier": "code", "name": "单号", "quantity": "必填", "type": "def/core/text", "description": "单据编号" },
                          { "identifier": "sub", "name": "子项", "quantity": "必填", "type": "def/recon_ce/child_pair@1", "description": "下层配额" }
                        ]
                      }
                    ],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      {
                        "execution_id": "r01",
                        "stage": "s1",
                        "entry_type": "def/recon_ce/parent_wrap@1",
                        "status": "执行中",
                        "plan": %s
                      }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "【前言】单号A1，子区间：初下限90正下限20上限50【附注】。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/recon_ce/parent_wrap@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "code",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "A1",
                              "source": { "kind": "原文", "materials": ["src/d1/7~8"] },
                              "status": "已确认"
                            }
                          },
                          {
                            "field": "sub",
                            "status": "已确认",
                            "result": {
                              "value_kind": "下层实例",
                              "child_instance_id": "r02",
                              "source": { "kind": "原文", "materials": ["src/d1/10~27"] },
                              "status": "已确认"
                            }
                          }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/recon_ce/child_pair@1",
                        "parent_instance_id": "r01",
                        "parent_field": "sub",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1/10~27", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "low",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "90",
                              "source": { "kind": "原文", "materials": ["src/d1/17~18"] },
                              "status": "已确认"
                            }
                          },
                          {
                            "field": "high",
                            "status": "已确认",
                            "result": {
                              "value_kind": "字面量",
                              "value": "50",
                              "source": { "kind": "用户补充", "materials": ["src/d1/26~27"] },
                              "status": "已确认"
                            }
                          }
                        ]
                      }
                    ],
                    "problems": [
                      {
                        "problem_id": "p1",
                        "execution_id": "r01",
                        "kind": "未归属",
                        "position": "inst/s1[r01]",
                        "found_at": { "kind": "核验", "name": "还原检查" },
                        "judgment": {
                          "kind": "判断",
                          "conclusion": "未归属信息",
                          "evidence": ["src/d1/1~4"],
                          "reason": "前言标签未归属"
                        },
                        "steps": [{ "action": "交给设计", "result": "汇总至根实例仍未归属，作为定义反馈交给设计" }],
                        "hand_to": "设计",
                        "outcome": "已交给设计"
                      },
                      {
                        "problem_id": "p2",
                        "execution_id": "r01",
                        "kind": "不清楚",
                        "position": "inst/s1[r01]/sub[r02]/high",
                        "found_at": { "kind": "核验", "name": "抽取查找" },
                        "judgment": { "kind": "判断", "conclusion": "不通过", "reason": "此前待补充上限" },
                        "steps": [{ "action": "用户补充", "result": "用户已确认上限为50" }],
                        "hand_to": "用户",
                        "outcome": "已解决（用户补充）"
                      }
                    ],
                    "unassigned": [
                      {
                        "instance_id": "r01",
                        "seq": 1,
                        "position": "src/d1/1~4",
                        "status": "已上报",
                        "reported_problem_id": "p1"
                      }
                    ],
                    "ai_call_logs": [
                      {
                        "instance_key": "fake-default",
                        "provider_type": "fake-ai",
                        "model_id": "fake-script",
                        "call_kind": "还原检查",
                        "prompt_version": "v1",
                        "fingerprint": "1111111111111111111111111111111111111111111111111111111111111111",
                        "cache_hit": false,
                        "execution_id": "r01",
                        "instance_position": "inst/s1[r01]",
                        "status": "SUCCESS",
                        "prompt": "[baton-prompt/v1] 还原检查\\n{}",
                        "reply": "{\\"covered\\":[{\\"field\\":\\"code\\",\\"quote\\":\\"A1\\"},{\\"field\\":\\"sub\\",\\"quote\\":\\"子区间：初下限90正下限20上限50\\"}],\\"omitted\\":[],\\"unassigned\\":[{\\"quote\\":\\"【前言】\\",\\"reason\\":\\"前言标签未归属\\"}]}"
                      }
                    ]
                  },
                  "execution_id": "r01",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "下限", "is_retry": true },
                        "reply_json": { "found": true, "value": "20", "quote": "20" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "上限", "is_retry": true },
                        "reply_json": { "found": true, "value": "50", "quote": "50" }
                      },
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "下限20上限50。" },
                        "reply_json": {
                          "covered": [
                            { "field": "low", "quote": "20" },
                            { "field": "high", "quote": "50" }
                          ],
                          "omitted": [],
                          "unassigned": []
                        }
                      },
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "单号A1，含下限20上限50。" },
                        "reply_json": {
                          "covered": [
                            { "field": "code", "quote": "A1" },
                            { "field": "sub", "quote": "子区间：初下限90正下限20上限50" }
                          ],
                          "omitted": [],
                          "unassigned": [
                            { "quote": "【前言】", "reason": "前言标签重复出现" },
                            { "quote": "【附注】", "reason": "尾部附注未归属" }
                          ]
                        }
                      }
                    ]
                  }
                }
                """.formatted(derivePlanJsonForTypes(
                """
                [
                  {
                    "identifier": "def/recon_ce/child_pair",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "子配额",
                    "sentence": "下限{low}上限{high}。",
                    "fields": [
                      { "identifier": "low", "name": "下限", "quantity": "必填", "type": "def/core/number", "description": "下限值" },
                      { "identifier": "high", "name": "上限", "quantity": "必填", "type": "def/core/number", "description": "上限值" }
                    ],
                    "type_checks": [
                      { "scope": "本身", "form": "表达式", "content": "{low} 不高于 {high}" }
                    ]
                  },
                  {
                    "identifier": "def/recon_ce/parent_wrap",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "父包装",
                    "sentence": "单号{code}，含{sub}。",
                    "fields": [
                      { "identifier": "code", "name": "单号", "quantity": "必填", "type": "def/core/text", "description": "单据编号" },
                      { "identifier": "sub", "name": "子项", "quantity": "必填", "type": "def/recon_ce/child_pair@1", "description": "下层配额" }
                    ]
                  }
                ]
                """,
                "def/recon_ce/parent_wrap@1"
        )));

        CallContext dedupCtx = registry.newCallContext();
        JsonNode dedupResp = dedupCtx.call(RunCapabilities.RESUME, dedupResumeReq);
        assertThat(dedupResp.has("ok")).as("dedup resume 应成功: " + dedupResp).isTrue();
        assertThat(ReconStateExpectation.forCapability(RunCapabilities.RESUME)
                .verify(dedupResumeReq, dedupResp, dedupCtx.attachments())).isEmpty();

        JsonNode dedupOk = dedupResp.get("ok");
        assertThat(dedupOk.path("execution").path("status").asText()).isEqualTo("已结束");
        assertThat(dedupOk.path("execution").path("outcome").asText()).isEqualTo("完成");
        JsonNode unaArr = dedupOk.get("unassigned");
        // r01 下仅有 seq=1 (src/d1/1~4 -> p1) 与 seq=2 (src/d1/28~31 -> p4)，src/d1/1~4 绝不重复插入第 2 行
        assertThat(unaArr).hasSize(2);
        assertThat(unaArr.get(0).path("instance_id").asText()).isEqualTo("r01");
        assertThat(unaArr.get(0).path("seq").asInt()).isEqualTo(1);
        assertThat(unaArr.get(0).path("position").asText()).isEqualTo("src/d1/1~4");
        assertThat(unaArr.get(0).path("reported_problem_id").asText()).isEqualTo("p1");
        assertThat(unaArr.get(1).path("instance_id").asText()).isEqualTo("r01");
        assertThat(unaArr.get(1).path("seq").asInt()).isEqualTo(2);
        assertThat(unaArr.get(1).path("position").asText()).isEqualTo("src/d1/28~31");
        assertThat(unaArr.get(1).path("status").asText()).isEqualTo("已上报");

        // 4.2 父实例 r01 首轮还原检查检出 memo 遗漏触发 r01 -> r03 重建（新建子实例 r04）；
        //     在 reconstructDescendantsBottomUpAfterRegen 期间，子实例 r04 的还原检查同时返回非空 omitted (cnote) 与 unassigned：
        //     断言子实例 r04 不嵌套二次重建（无 r05）、子实例当轮 unassigned 不落表、直接记问题转交用户置 r04#cnote 为 "待引导"，
        //     父实例 r03 第 2 轮通过后因活跃子实例 r04 未完成而保持 "处理中"。
        JsonNode childOmissionInParentRegenReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/recon_ce/sub_card",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "子卡片",
                        "sentence": "子名{cname}[，子注{cnote} | ，无子注]。",
                        "fields": [
                          { "identifier": "cname", "name": "子名", "quantity": "必填", "type": "def/core/text", "description": "子卡名" },
                          { "identifier": "cnote", "name": "子注", "quantity": "可选", "type": "def/core/text", "description": "子卡备注" }
                        ]
                      },
                      {
                        "identifier": "def/recon_ce/main_card",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "主卡片",
                        "sentence": "主名{mname}，含{child}[，主注{mmemo} | ，无主注]。",
                        "fields": [
                          { "identifier": "mname", "name": "主名", "quantity": "必填", "type": "def/core/text", "description": "主卡名" },
                          { "identifier": "child", "name": "子卡", "quantity": "必填", "type": "def/recon_ce/sub_card@1", "description": "内嵌子卡" },
                          { "identifier": "mmemo", "name": "主注", "quantity": "可选", "type": "def/core/text", "description": "主卡备注" }
                        ]
                      }
                    ],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_ce/main_card@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "主名甲，子段（子名乙，漏提子注丙，子游离丁），补主注戊。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/recon_ce/main_card@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "mname",
                            "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "甲", "source": { "kind": "原文", "materials": ["src/d1/3~3"] }, "status": "已确认" }
                          },
                          {
                            "field": "child",
                            "status": "已确认",
                            "result": { "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/5~22"] }, "status": "已确认" }
                          },
                          {
                            "field": "mmemo",
                            "status": "已确认"
                          }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/recon_ce/sub_card@1",
                        "parent_instance_id": "r01",
                        "parent_field": "child",
                        "status": "已完成",
                        "materials": [{ "position": "src/d1/5~22", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "cname",
                            "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "乙", "source": { "kind": "原文", "materials": ["src/d1/10~10"] }, "status": "已确认" }
                          },
                          {
                            "field": "cnote",
                            "status": "已确认"
                          }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "无主注" },
                        "reply_json": {
                          "covered": [
                            { "field": "mname", "quote": "甲" },
                            { "field": "child", "quote": "子段（子名乙，漏提子注丙，子游离丁）" }
                          ],
                          "omitted": [
                            { "field": "mmemo", "quote": "补主注戊", "reason": "漏提主卡备注戊" }
                          ],
                          "unassigned": []
                        }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "主名" },
                        "reply_json": { "found": true, "value": "甲", "quote": "甲" }
                      },
                      {
                        "call_kind": "定位出处",
                        "match": { "field_name": "子卡" },
                        "reply_json": { "found": true, "quote": "子段（子名乙，漏提子注丙，子游离丁）" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "子名" },
                        "reply_json": { "found": true, "value": "乙", "quote": "乙" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "子注" },
                        "reply_json": { "found": false, "result": "没有" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "主注", "is_retry": true },
                        "reply_json": { "found": true, "value": "戊", "quote": "戊" }
                      },
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "子名乙，无子注。" },
                        "reply_json": {
                          "covered": [{ "field": "cname", "quote": "乙" }],
                          "omitted": [{ "field": "cnote", "quote": "漏提子注丙", "reason": "子卡漏提子注丙" }],
                          "unassigned": [{ "quote": "子游离丁", "reason": "子卡当轮未归属不应落表" }]
                        }
                      },
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "主注戊。" },
                        "reply_json": {
                          "covered": [
                            { "field": "mname", "quote": "甲" },
                            { "field": "child", "quote": "子段（子名乙，漏提子注丙，子游离丁）" },
                            { "field": "mmemo", "quote": "戊" }
                          ],
                          "omitted": [],
                          "unassigned": []
                        }
                      }
                    ]
                  }
                }
                """);

        CallContext childOmCtx = registry.newCallContext();
        JsonNode childOmResp = childOmCtx.call(UnitCapabilities.RECONSTRUCT, childOmissionInParentRegenReq);
        assertThat(childOmResp.has("ok")).as("unit.reconstruct 应成功: " + childOmResp).isTrue();
        assertThat(ReconStateExpectation.forCapability(UnitCapabilities.RECONSTRUCT)
                .verify(childOmissionInParentRegenReq, childOmResp, childOmCtx.attachments())).isEmpty();

        JsonNode childOmOk = childOmResp.get("ok");
        assertThat(childOmOk.path("status").asText()).isEqualTo("重试后通过");
        // 仅分配 r03（新父）与 r04（新子），绝未嵌套触发 r04 二次重建产生 r05
        JsonNode afterChildOm = childOmCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        List<String> allocIds = new ArrayList<>();
        afterChildOm.get("allocated_ids").forEach(n -> allocIds.add(n.asText()));
        assertThat(allocIds).containsExactly("r01", "r02", "r03", "r04");
        // 子实例 r04 当轮同时返回的 unassigned ("子游离丁") 绝不落表
        assertThat(afterChildOm.get("unassigned")).isEmpty();
        // 父 r03 与子 r04 均处于 "处理中"，且 r04#cnote 为 "待引导"
        assertThat(childOmOk.path("instance").path("instance_id").asText()).isEqualTo("r03");
        assertThat(childOmOk.path("instance").path("status").asText()).isEqualTo("处理中");
        JsonNode r04Snap = afterChildOm.get("instances").get(3);
        assertThat(r04Snap.path("instance_id").asText()).isEqualTo("r04");
        assertThat(r04Snap.path("voided").asBoolean()).isFalse();
        assertThat(r04Snap.path("status").asText()).isEqualTo("处理中");
        assertThat(r04Snap.path("fields").get(1).path("status").asText()).isEqualTo("待引导");
        // p2 为子实例遗漏直交用户问题
        assertThat(childOmOk.get("problems")).hasSize(2);
        assertThat(childOmOk.get("problems").get(0).path("outcome").asText()).isEqualTo("已解决（自动）");
        assertThat(childOmOk.get("problems").get(1).path("position").asText())
                .isEqualTo("inst/s1[r03]/child[r04]");
        assertThat(childOmOk.get("problems").get(1).path("hand_to").asText()).isEqualTo("用户");
        assertThat(childOmOk.get("problems").get(1).path("steps").get(0).path("result").asText())
                .isEqualTo("子实例在父实例重生成期间出现遗漏，转交用户引导");
    }

    // =========================================================================
    // 5. 四类 STORAGE_CONFLICT 整单原子回滚（含 run.execute 已传 raw_docs 零残留，after == before）
    // =========================================================================

    @Test
    void storageConflictAcrossAllFourWidthBoundariesRollsBackEntireSingleConnectionTransactionZeroResidue()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 5.1 eliminated_by_field_ident 列宽边界：64 字符字段消去成功，>64（65 字符）在同连接写事务内抛 STORAGE_CONFLICT 并回滚全部已写文档/实例/未归属记录
        String max64Field = "f" + "a".repeat(63);
        assertThat(max64Field).hasSize(64);
        String leaf64Json = """
                {
                  "identifier": "def/recon_sc/leaf64",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "底层项",
                  "sentence": "值{v}。",
                  "fields": [
                    { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "底层文本" }
                  ]
                }
                """;
        String root64Json = """
                {
                  "identifier": "def/recon_sc/root64",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "六十四字字段根",
                  "sentence": "头部{%s}，子项{sub}。",
                  "fields": [
                    { "identifier": "%s", "name": "六十四字字段", "quantity": "必填", "type": "def/core/text", "description": "恰好64字符标识符" },
                    { "identifier": "sub", "name": "子项", "quantity": "必填", "type": "def/recon_sc/leaf64@1", "description": "子复合字段" }
                  ]
                }
                """.formatted(max64Field, max64Field);
        String plan64Json = derivePlanJsonForTypes("[" + leaf64Json + "," + root64Json + "]", "def/recon_sc/root64@1");

        JsonNode exact64ExecReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s, %s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_sc/root64@1", "status": "已就绪", "plan": %s }
                    ]
                  },
                  "execution_id": "r01",
                  "raw_docs": ["头部覆盖词与底层值乙。"],
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "抽取", "match": { "field_name": "六十四字字段" }, "reply_json": { "found": true, "value": "头部覆盖词", "quote": "头部覆盖词" } },
                      { "call_kind": "定位出处", "match": { "field_name": "子项" }, "reply_json": { "found": true, "quote": "头部覆盖词与底层值乙" } },
                      { "call_kind": "抽取", "match": { "field_name": "值" }, "reply_json": { "found": true, "value": "乙", "quote": "乙" } },
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "值乙。" },
                        "reply_json": {
                          "covered": [{ "field": "v", "quote": "乙" }],
                          "omitted": [],
                          "unassigned": [{ "quote": "头部覆盖词", "reason": "子层未归属交上层64字符字段消去" }]
                        }
                      },
                      {
                        "call_kind": "还原检查",
                        "match": { "input_contains": "头部头部覆盖词" },
                        "reply_json": {
                          "covered": [
                            { "field": "%s", "quote": "头部覆盖词" },
                            { "field": "sub", "quote": "头部覆盖词与底层值乙" }
                          ],
                          "omitted": [],
                          "unassigned": []
                        }
                      }
                    ]
                  }
                }
                """.formatted(leaf64Json, root64Json, plan64Json, max64Field));

        CallContext exact64Ctx = registry.newCallContext();
        JsonNode exact64Resp = exact64Ctx.call(RunCapabilities.EXECUTE, exact64ExecReq);
        assertThat(exact64Resp.has("ok")).as("64 字符消去字段应正常落库: " + exact64Resp).isTrue();
        assertThat(exact64Resp.path("ok").path("unassigned").get(0).path("eliminated_by_field").asText())
                .isEqualTo(max64Field);
        assertThat(ReconStateExpectation.forCapability(RunCapabilities.EXECUTE)
                .verify(exact64ExecReq, exact64Resp, exact64Ctx.attachments())).isEmpty();

        // 在同一沙盒单连接写事务中先登记 raw_doc、流转 RUNNING、创建根实例与 PENDING 未归属行，随后触发 eliminated_by_field_ident 65 字符超限：
        // 验证抛 UnitException(STORAGE_CONFLICT) 且事务整体回滚后 ReconStateExporter.read(ds) 与 before 逐字节完全相等
        try (SandboxSession sb = H2SandboxDatabase.open(true)) {
            DataSource ds = sb.dataSource();
            ObjectNode before65 = ReconStateSeeder.seed(
                    ds,
                    exact64ExecReq.get("state"),
                    true,
                    RunCapabilities.EXECUTE
            );
            String over64Field = "f".repeat(65);
            assertThatThrownBy(() -> JdbcTransactions.write(ds, conn -> {
                long execRowId = querySingleLong(conn, "SELECT id FROM run_execution WHERE ident = 'r01'");
                var docRec = new SrcRuntimeService(ds).registerDocOnConnection(
                        conn, execRowId, "r01", "原始数据", "回滚前已写入的原始文档", null
                );
                LinkRuntimeService.markExecutionRunningOnConnection(conn, execRowId, "r01");
                new InstRuntimeService(ds).createRootOnConnection(conn, execRowId, "r01", List.of(docRec.doc()));
                long rootRowId = querySingleLong(conn, "SELECT id FROM run_instance WHERE ident = 'r01'");
                long docRowId = querySingleLong(conn, "SELECT id FROM run_material_doc WHERE execution_id = " + execRowId);
                long pendingId = RunUnassignedRepository.insertPending(conn, execRowId, rootRowId, 1, docRowId, 1, 4);
                // 触发 eliminated_by_field_ident > 64 -> UnitException(STORAGE_CONFLICT)
                RunUnassignedRepository.markEliminated(conn, pendingId, rootRowId, over64Field);
                return null;
            }))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.STORAGE_CONFLICT));

            ObjectNode after65 = ReconStateExporter.read(ds);
            assertThat(CanonicalJsonPrinter.printJsonNode(after65))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(before65));
        }

        // 5.2 instance_position > 512：构造 9 层 60 字符字段嵌套复合链（底层实例位置 > 512 字符），
        //     在 run.execute（传入 raw_docs，前 8 层已创建实例并写入 AI 日志缓存）推进到底层触发 STORAGE_CONFLICT，整单回滚零残留
        List<String> chainTypeJsons = new ArrayList<>();
        String longSegField = "seg_" + "x".repeat(56); // length = 60
        String leafDeepJson = """
                {
                  "identifier": "def/recon_sc/deep0",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "深层叶",
                  "sentence": "终值{v}。",
                  "fields": [
                    { "identifier": "v", "name": "终值", "quantity": "必填", "type": "def/core/text", "description": "底层值" }
                  ]
                }
                """;
        chainTypeJsons.add(leafDeepJson);
        for (int lv = 1; lv <= 9; lv++) {
            String prevType = "def/recon_sc/deep" + (lv - 1) + "@1";
            String curType = "def/recon_sc/deep" + lv;
            chainTypeJsons.add("""
                    {
                      "identifier": "%s",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "深层%d",
                      "sentence": "层{%s}。",
                      "fields": [
                        { "identifier": "%s", "name": "深层字段%d", "quantity": "必填", "type": "%s", "description": "嵌套层" }
                      ]
                    }
                    """.formatted(curType, lv, longSegField, longSegField, lv, prevType));
        }
        String allChainTypesArray = "[" + String.join(",", chainTypeJsons) + "]";
        String deepPlanJson = derivePlanJsonForTypes(allChainTypesArray, "def/recon_sc/deep9@1");

        JsonNode posOver512ExecReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_sc/deep9@1", "status": "已就绪", "plan": %s }
                    ]
                  },
                  "execution_id": "r01",
                  "raw_docs": ["深层嵌套测试原始素材文本。"],
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "定位出处",
                        "times": 10,
                        "reply_json": { "found": true, "quote": "深层嵌套测试原始素材文本。" }
                      },
                      {
                        "call_kind": "抽取",
                        "reply_json": { "found": true, "value": "深层嵌套", "quote": "深层嵌套" }
                      }
                    ]
                  }
                }
                """.formatted(allChainTypesArray, deepPlanJson));
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, posOver512ExecReq, "STORAGE_CONFLICT");

        // unit.reconstruct 直接在深层实例 r10（instance_position > 512）上调用时同样触发 STORAGE_CONFLICT 整单回滚
        StringBuilder instancesBuilder = new StringBuilder();
        List<String> allocatedTen = List.of("r01", "r02", "r03", "r04", "r05", "r06", "r07", "r08", "r09", "r10");
        for (int idx = 0; idx < 10; idx++) {
            int lv = 9 - idx;
            String curId = allocatedTen.get(idx);
            String parentClause = idx == 0
                    ? ""
                    : "\"parent_instance_id\": \"" + allocatedTen.get(idx - 1) + "\", \"parent_field\": \"" + longSegField + "\",";
            String fieldBody = lv > 0
                    ? """
                      {
                        "field": "%s",
                        "status": "已确认",
                        "result": {
                          "value_kind": "下层实例",
                          "child_instance_id": "%s",
                          "source": { "kind": "原文", "materials": ["src/d1"] },
                          "status": "已确认"
                        }
                      }
                      """.formatted(longSegField, allocatedTen.get(idx + 1))
                    : """
                      {
                        "field": "v",
                        "status": "已确认",
                        "result": {
                          "value_kind": "字面量",
                          "value": "深层值",
                          "source": { "kind": "原文", "materials": ["src/d1"] },
                          "status": "已确认"
                        }
                      }
                      """;
            if (idx > 0) {
                instancesBuilder.append(',');
            }
            instancesBuilder.append("""
                    {
                      "instance_id": "%s",
                      "execution_id": "r01",
                      "type": "def/recon_sc/deep%d@1",
                      %s
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [%s]
                    }
                    """.formatted(curId, lv, parentClause, fieldBody));
        }
        JsonNode posOver512UnitReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01","r02","r03","r04","r05","r06","r07","r08","r09","r10"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_sc/deep9@1", "status": "执行中", "plan": %s }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "深层值" }
                    ],
                    "instances": [%s]
                  },
                  "instance_id": "r10",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "还原检查",
                        "reply_json": { "covered": [{ "field": "v", "quote": "深层值" }], "omitted": [], "unassigned": [] }
                      }
                    ]
                  }
                }
                """.formatted(allChainTypesArray, deepPlanJson, instancesBuilder));
        assertErrorAndZeroSideEffects(registry, UnitCapabilities.RECONSTRUCT, posOver512UnitReq, "STORAGE_CONFLICT");

        // 5.3 遗漏合并 reason > 2000：在 run.execute（带 raw_docs，已完成第一阶段提取落表与缓存写入）进入第二阶段还原检查时，
        //     两条各 1050 字的遗漏原因合并后 > 2000 字触发 STORAGE_CONFLICT，连同 raw_docs、根实例、AI 缓存与日志全部原子回滚
        String twoOptTypeJson = """
                {
                  "identifier": "def/recon_sc/two_opt",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "双可选单",
                  "sentence": "名{title}[，甲{opt_a} | ，无甲][，乙{opt_b} | ，无乙]。",
                  "fields": [
                    { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "单名" },
                    { "identifier": "opt_a", "name": "备注甲", "quantity": "可选", "type": "def/core/text", "description": "可选甲" },
                    { "identifier": "opt_b", "name": "备注乙", "quantity": "可选", "type": "def/core/text", "description": "可选乙" }
                  ]
                }
                """;
        String twoOptPlanJson = derivePlanJsonForTypes("[" + twoOptTypeJson + "]", "def/recon_sc/two_opt@1");
        String reason1050A = "甲".repeat(1050);
        String reason1050B = "乙".repeat(1050);

        JsonNode combinedReasonOver2000ExecReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_sc/two_opt@1", "status": "已就绪", "plan": %s }
                    ]
                  },
                  "execution_id": "r01",
                  "raw_docs": ["标题总单，漏甲段，漏乙段。"],
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "抽取", "match": { "field_name": "标题" }, "reply_json": { "found": true, "value": "总单", "quote": "总单" } },
                      { "call_kind": "抽取", "match": { "field_name": "备注甲" }, "reply_json": { "found": false, "result": "没有" } },
                      { "call_kind": "抽取", "match": { "field_name": "备注乙" }, "reply_json": { "found": false, "result": "没有" } },
                      {
                        "call_kind": "还原检查",
                        "reply_json": {
                          "covered": [{ "field": "title", "quote": "总单" }],
                          "omitted": [
                            { "field": "opt_a", "quote": "漏甲段", "reason": "%s" },
                            { "field": "opt_b", "quote": "漏乙段", "reason": "%s" }
                          ],
                          "unassigned": []
                        }
                      }
                    ]
                  }
                }
                """.formatted(twoOptTypeJson, twoOptPlanJson, reason1050A, reason1050B));
        assertErrorAndZeroSideEffects(
                registry,
                RunCapabilities.EXECUTE,
                combinedReasonOver2000ExecReq,
                "STORAGE_CONFLICT"
        );

        // 5.4 字段字面量 > 4000（4001 字符）：
        // (a) run.execute 传入 raw_docs，第 1 个字段 title 抽取落表后，第 2 个字段 opt_a 抽取出 4001 字符触发 STORAGE_CONFLICT -> raw_docs 零残留回滚
        String over4000Text = "长".repeat(4001);
        JsonNode litOver4000ExecReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_sc/two_opt@1", "status": "已就绪", "plan": %s }
                    ]
                  },
                  "execution_id": "r01",
                  "raw_docs": ["标题总单，%s。"],
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "抽取", "match": { "field_name": "标题" }, "reply_json": { "found": true, "value": "总单", "quote": "总单" } },
                      { "call_kind": "抽取", "match": { "field_name": "备注甲" }, "reply_json": { "found": true, "value": "%s", "quote": "%s" } }
                    ]
                  }
                }
                """.formatted(twoOptTypeJson, twoOptPlanJson, over4000Text, over4000Text, over4000Text));
        assertErrorAndZeroSideEffects(registry, RunCapabilities.EXECUTE, litOver4000ExecReq, "STORAGE_CONFLICT");

        // (b) unit.reconstruct 首轮检出遗漏并作废旧实例重建期间抽取出 4001 字符触发 STORAGE_CONFLICT -> 旧实例作废、p1 与首轮日志全部回滚
        JsonNode litOver4000UnitReconReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_sc/two_opt@1", "status": "执行中", "plan": %s }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "标题总单，%s。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/recon_sc/two_opt@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          {
                            "field": "title",
                            "status": "已确认",
                            "result": { "value_kind": "字面量", "value": "总单", "source": { "kind": "原文", "materials": ["src/d1/3~4"] }, "status": "已确认" }
                          },
                          { "field": "opt_a", "status": "已确认" },
                          { "field": "opt_b", "status": "已确认" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "还原检查",
                        "reply_json": {
                          "covered": [{ "field": "title", "quote": "总单" }],
                          "omitted": [{ "field": "opt_a", "quote": "标题总单", "reason": "漏提备注甲" }],
                          "unassigned": []
                        }
                      },
                      { "call_kind": "抽取", "match": { "field_name": "标题" }, "reply_json": { "found": true, "value": "总单", "quote": "总单" } },
                      { "call_kind": "抽取", "match": { "field_name": "备注甲", "is_retry": true }, "reply_json": { "found": true, "value": "%s", "quote": "%s" } }
                    ]
                  }
                }
                """.formatted(twoOptTypeJson, twoOptPlanJson, over4000Text, over4000Text, over4000Text));
        assertErrorAndZeroSideEffects(
                registry,
                UnitCapabilities.RECONSTRUCT,
                litOver4000UnitReconReq,
                "STORAGE_CONFLICT"
        );
    }

    // =========================================================================
    // 6. 调用期三类 AI 错误提交保留前序已落表轨迹与末尾 FAILED ai_call_log
    // =========================================================================

    @Test
    void invocationAiErrorsCommitPriorPersistedTraceAndTrailingFailedAiCallLogAcrossAllThreeCapabilities()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        String simpleTwoFieldType = """
                {
                  "identifier": "def/recon_ai/doc_pair",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "双字段单",
                  "sentence": "甲{fa}[，乙{fb} | ，无乙]。",
                  "fields": [
                    { "identifier": "fa", "name": "字段甲", "quantity": "必填", "type": "def/core/text", "description": "必填甲" },
                    { "identifier": "fb", "name": "字段乙", "quantity": "可选", "type": "def/core/text", "description": "可选乙" }
                  ]
                }
                """;
        String simplePlanJson = derivePlanJsonForTypes("[" + simpleTwoFieldType + "]", "def/recon_ai/doc_pair@1");

        // 分别针对 FAKE_AI_NO_MATCH、AI_INVOCATION_FAILED、AI_OUTPUT_INVALID 核验：
        // ① run.execute（传入 raw_docs，已完成第一阶段 fa/fb 抽取落表与 2 条 SUCCESS 缓存，在第二阶段 "还原检查" 触发调用期错误）
        // ② unit.reconstruct（在还原检查触发调用期错误）
        // ③ run.resume（推进待处理字段 fb 后在第二阶段 "还原检查" 触发调用期错误）
        Map<String, String> reconErrorStepByCode = Map.of(
                "FAKE_AI_NO_MATCH",
                "",
                "AI_INVOCATION_FAILED",
                ",{\"call_kind\":\"还原检查\",\"throw_error\":\"模拟远端模型网关超时\"}",
                "AI_OUTPUT_INVALID",
                ",{\"call_kind\":\"还原检查\",\"reply_json\":{\"covered\":[{\"field\":\"undeclared_f\"}],\"omitted\":[],\"unassigned\":[]}}"
        );

        for (Map.Entry<String, String> entry : reconErrorStepByCode.entrySet()) {
            String expectedCode = entry.getKey();
            String extraStepJson = entry.getValue();

            // (a) run.execute
            JsonNode execReq = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [%s],
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_ai/doc_pair@1", "status": "已就绪", "plan": %s }
                        ]
                      },
                      "execution_id": "r01",
                      "raw_docs": ["甲值壹，乙值贰。"],
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          { "call_kind": "抽取", "match": { "field_name": "字段甲" }, "reply_json": { "found": true, "value": "壹", "quote": "壹" } },
                          { "call_kind": "抽取", "match": { "field_name": "字段乙" }, "reply_json": { "found": true, "value": "贰", "quote": "贰" } }
                          %s
                        ]
                      }
                    }
                    """.formatted(simpleTwoFieldType, simplePlanJson, extraStepJson));

            CallContext execCtx = registry.newCallContext();
            JsonNode execResp = execCtx.call(RunCapabilities.EXECUTE, execReq);
            assertThat(execResp).isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedCode + "\"}"));
            assertThat(ReconStateExpectation.forCapability(RunCapabilities.EXECUTE)
                    .verify(execReq, execResp, execCtx.attachments())).isEmpty();

            JsonNode execAfter = execCtx.attachments().get(RunCapabilities.STATE_ATTACHMENT).get("after");
            // 已传 raw_docs、RUNNING 状态、根实例 r01、2 条前序 SUCCESS ai_cache 与末尾第 3 条 FAILED ai_call_log 全部保留落库
            assertThat(execAfter.get("material_docs")).hasSize(1);
            assertThat(execAfter.get("executions").get(0).path("status").asText()).isEqualTo("执行中");
            assertThat(execAfter.get("instances")).hasSize(1);
            assertThat(execAfter.get("instances").get(0).path("fields").get(0).path("status").asText())
                    .isEqualTo("已确认");
            assertThat(execAfter.get("instances").get(0).path("fields").get(1).path("status").asText())
                    .isEqualTo("已确认");
            assertThat(execAfter.get("ai_cache")).hasSize(2);
            assertThat(execAfter.get("ai_call_logs")).hasSize(3);
            JsonNode lastExecLog = execAfter.get("ai_call_logs").get(2);
            assertThat(lastExecLog.path("call_kind").asText()).isEqualTo("还原检查");
            assertThat(lastExecLog.path("status").asText()).isEqualTo("FAILED");
            assertTrailingLogErrorMatches(expectedCode, lastExecLog.path("error_message").asText());

            // (b) unit.reconstruct（首轮检出遗漏重建出 r02 后，第 2 轮还原检查触发调用期 AI 错误 -> 保留 r01 作废、r02 新实例、p1 问题与末尾 FAILED 日志）
            String unitSecondRoundStep = switch (expectedCode) {
                case "FAKE_AI_NO_MATCH" -> "";
                case "AI_INVOCATION_FAILED" ->
                        ",{\"call_kind\":\"还原检查\",\"match\":{\"input_contains\":\"乙贰。\"},\"throw_error\":\"第2轮模型中断\"}";
                default ->
                        ",{\"call_kind\":\"还原检查\",\"match\":{\"input_contains\":\"乙贰。\"},\"reply_raw\":\"{broken-json\"}";
            };
            JsonNode unitReq = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [%s],
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_ai/doc_pair@1", "status": "执行中", "plan": %s }
                        ],
                        "material_docs": [
                          { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "甲值壹，乙值贰。" }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/recon_ai/doc_pair@1",
                            "status": "处理中",
                            "materials": [{ "position": "src/d1", "source": "上层传下" }],
                            "fields": [
                              {
                                "field": "fa",
                                "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "壹", "source": { "kind": "原文", "materials": ["src/d1/3~3"] }, "status": "已确认" }
                              },
                              { "field": "fb", "status": "已确认" }
                            ]
                          }
                        ]
                      },
                      "instance_id": "r01",
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          {
                            "call_kind": "还原检查",
                            "match": { "input_contains": "无乙" },
                            "reply_json": {
                              "covered": [{ "field": "fa", "quote": "壹" }],
                              "omitted": [{ "field": "fb", "quote": "乙值贰", "reason": "漏提字段乙" }],
                              "unassigned": []
                            }
                          },
                          { "call_kind": "抽取", "match": { "field_name": "字段甲" }, "reply_json": { "found": true, "value": "壹", "quote": "壹" } },
                          { "call_kind": "抽取", "match": { "field_name": "字段乙", "is_retry": true }, "reply_json": { "found": true, "value": "贰", "quote": "贰" } }
                          %s
                        ]
                      }
                    }
                    """.formatted(simpleTwoFieldType, simplePlanJson, unitSecondRoundStep));

            CallContext unitCtx = registry.newCallContext();
            JsonNode unitResp = unitCtx.call(UnitCapabilities.RECONSTRUCT, unitReq);
            assertThat(unitResp).isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedCode + "\"}"));
            assertThat(ReconStateExpectation.forCapability(UnitCapabilities.RECONSTRUCT)
                    .verify(unitReq, unitResp, unitCtx.attachments())).isEmpty();

            JsonNode unitAfter = unitCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
            assertThat(unitAfter.get("instances")).hasSize(2);
            assertThat(unitAfter.get("instances").get(0).path("voided").asBoolean()).isTrue();
            assertThat(unitAfter.get("instances").get(1).path("instance_id").asText()).isEqualTo("r02");
            assertThat(unitAfter.get("problems")).hasSize(1);
            assertThat(unitAfter.get("ai_cache")).hasSize(3);
            assertThat(unitAfter.get("ai_call_logs")).hasSize(4);
            JsonNode lastUnitLog = unitAfter.get("ai_call_logs").get(3);
            assertThat(lastUnitLog.path("status").asText()).isEqualTo("FAILED");
            assertTrailingLogErrorMatches(expectedCode, lastUnitLog.path("error_message").asText());

            // (c) run.resume（推进待处理的 fb 字段确认落表后，在第二阶段还原检查触发调用期 AI 错误 -> 保留 fb 已确认与末尾 FAILED 日志）
            JsonNode resumeReq = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [%s],
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/recon_ai/doc_pair@1", "status": "执行中", "plan": %s }
                        ],
                        "material_docs": [
                          { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "甲值壹，乙值贰。" }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/recon_ai/doc_pair@1",
                            "status": "处理中",
                            "materials": [{ "position": "src/d1", "source": "上层传下" }],
                            "fields": [
                              {
                                "field": "fa",
                                "status": "已确认",
                                "result": { "value_kind": "字面量", "value": "壹", "source": { "kind": "原文", "materials": ["src/d1/3~3"] }, "status": "已确认" }
                              },
                              { "field": "fb", "status": "待处理" }
                            ]
                          }
                        ]
                      },
                      "execution_id": "r01",
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          { "call_kind": "抽取", "match": { "field_name": "字段乙" }, "reply_json": { "found": true, "value": "贰", "quote": "贰" } }
                          %s
                        ]
                      }
                    }
                    """.formatted(simpleTwoFieldType, simplePlanJson, extraStepJson));

            CallContext resumeCtx = registry.newCallContext();
            JsonNode resumeResp = resumeCtx.call(RunCapabilities.RESUME, resumeReq);
            assertThat(resumeResp).isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedCode + "\"}"));
            assertThat(ReconStateExpectation.forCapability(RunCapabilities.RESUME)
                    .verify(resumeReq, resumeResp, resumeCtx.attachments())).isEmpty();

            JsonNode resumeAfter = resumeCtx.attachments().get(RunCapabilities.STATE_ATTACHMENT).get("after");
            assertThat(resumeAfter.get("instances").get(0).path("fields").get(1).path("status").asText())
                    .isEqualTo("已确认");
            assertThat(resumeAfter.get("ai_cache")).hasSize(1);
            assertThat(resumeAfter.get("ai_call_logs")).hasSize(2);
            JsonNode lastResumeLog = resumeAfter.get("ai_call_logs").get(1);
            assertThat(lastResumeLog.path("status").asText()).isEqualTo("FAILED");
            assertTrailingLogErrorMatches(expectedCode, lastResumeLog.path("error_message").asText());
        }
    }

    // =========================================================================
    // 内部断言与测试数据构造辅助方法
    // =========================================================================

    private static void assertBidirectionalUnitWhitelist(
            String capability,
            Set<UnitErrorCode> expected,
            int expectedSize
    ) {
        Set<UnitErrorCode> actual = UnitErrorCode.allowedForCapability(capability);
        assertThat(actual).hasSize(expectedSize).isEqualTo(expected);
        for (UnitErrorCode code : UnitErrorCode.values()) {
            if (expected.contains(code)) {
                assertThat(UnitErrorCode.requireAllowed(capability, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> UnitErrorCode.requireAllowed(capability, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(capability, null))
                .isInstanceOf(IllegalStateException.class);
    }

    private static void assertBidirectionalRunWhitelist(
            String capability,
            Set<RunErrorCode> expected,
            int expectedSize
    ) {
        Set<RunErrorCode> actual = RunErrorCode.allowedForCapability(capability);
        assertThat(actual).hasSize(expectedSize).isEqualTo(expected);
        for (RunErrorCode code : RunErrorCode.values()) {
            if (expected.contains(code)) {
                assertThat(RunErrorCode.requireAllowed(capability, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> RunErrorCode.requireAllowed(capability, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(capability, null))
                .isInstanceOf(IllegalStateException.class);
    }

    private static void assertTrailingLogErrorMatches(String expectedCode, String actualErrMsg) {
        if ("AI_OUTPUT_INVALID".equals(expectedCode) || "FAKE_AI_NO_MATCH".equals(expectedCode)) {
            assertThat(actualErrMsg).isEqualTo(expectedCode);
        } else {
            assertThat(actualErrMsg).isNotBlank();
        }
    }

    private static void assertErrorAndZeroSideEffects(
            CapabilityRegistry registry,
            String capability,
            JsonNode req,
            String expectedErrorCode
    ) throws Exception {
        CallContext ctx = registry.newCallContext();
        JsonNode resp = ctx.call(capability, req);
        assertThat(resp)
                .as(capability + " 期望返回错误码 " + expectedErrorCode + "，实际为: " + resp)
                .isEqualTo(MAPPER.readTree("{\"error\":\"" + expectedErrorCode + "\"}"));

        String attachKey = UnitCapabilities.RECONSTRUCT.equals(capability)
                ? UnitCapabilities.STATE_ATTACHMENT
                : RunCapabilities.STATE_ATTACHMENT;
        JsonNode states = ctx.attachments().get(attachKey);
        assertThat(states).isNotNull();
        assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                .as(capability + " 返回 " + expectedErrorCode + " 后全 10 键快照必须逐字节等于 before")
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
        assertThat(ReconStateExpectation.forCapability(capability)
                .verify(req, resp, ctx.attachments())).isEmpty();
    }

    private static ObjectNode baseUnitReconReq(ObjectNode state, String instanceId, ObjectNode script) {
        ObjectNode req = NF.objectNode();
        req.set("state", state.deepCopy());
        req.put("instance_id", instanceId);
        req.set("fake_ai", script.deepCopy());
        return req;
    }

    private static ObjectNode baseRunExecuteRawReq(ObjectNode state, String executionId, ObjectNode script)
            throws Exception {
        ObjectNode req = NF.objectNode();
        req.set("state", state.deepCopy());
        req.put("execution_id", executionId);
        req.set("raw_docs", MAPPER.readTree("[\"测试原始文档正文\"]"));
        req.set("fake_ai", script.deepCopy());
        return req;
    }

    private static ObjectNode baseRunExecuteMaterialsReq(
            ObjectNode state,
            String executionId,
            String materialsArrayJson,
            ObjectNode script
    ) throws Exception {
        ObjectNode req = NF.objectNode();
        req.set("state", state.deepCopy());
        req.put("execution_id", executionId);
        req.set("materials", MAPPER.readTree(materialsArrayJson));
        req.set("fake_ai", script.deepCopy());
        return req;
    }

    private static ObjectNode baseRunResumeReq(ObjectNode state, String executionId, ObjectNode script) {
        ObjectNode req = NF.objectNode();
        req.set("state", state.deepCopy());
        req.put("execution_id", executionId);
        req.set("fake_ai", script.deepCopy());
        return req;
    }

    private static String derivePlanJsonForTypes(String finalizedArrayJson, String entryType) throws Exception {
        try (SandboxSession sb = H2SandboxDatabase.open(true)) {
            DataSource ds = sb.dataSource();
            ObjectNode seedState = NF.objectNode();
            seedState.set("finalized", MAPPER.readTree(finalizedArrayJson));
            ReconStateSeeder.seed(ds, seedState, true, RunCapabilities.EXECUTE);
            LinkRuntimeService linkSvc = new LinkRuntimeService(ds);
            var prep = linkSvc.prepareExecution("s1", entryType);
            ObjectNode plan = linkSvc.getPlan(prep.execution().executionId()).plan();
            return CanonicalJsonPrinter.printJsonNode(plan);
        }
    }

    /**
     * 构造包含完整 11 个顶层非空切片的第 C 级状态，同时覆盖第 3 层各抢占分支所需的执行与实例形态：
     * <ul>
     *   <li>{@code r01}：执行中（有 plan），根实例 {@code r01}（处理中、有素材、含列表叶子 {@code r04}、子复合实例 {@code r02}、R6 内置实例 {@code r03}、历史作废实例 {@code r05}）；</li>
     *   <li>{@code r06}：执行中（有 plan），已完成根实例 {@code r06}（测 {@code INSTANCE_IMMUTABLE}）；</li>
     *   <li>{@code r07}：执行中（有 plan），无素材根实例 {@code r07}（测 {@code INSTANCE_MATERIAL_EMPTY}）；</li>
     *   <li>{@code r08}：已创建（无 plan，测 {@code PLAN_NOT_FOUND} 抢占 {@code EXECUTION_STATE_INVALID}）；</li>
     *   <li>{@code r09}：已就绪（有 plan，入口含未绑定依据参数，测 {@code ENTRY_PARAMS_UNBOUND}）；</li>
     *   <li>{@code r10}：已就绪（有 plan 且已预置 {@code src/d1}，测 {@code MATERIAL_*} 与 {@code MODEL_INSTANCE_*}）；</li>
     *   <li>{@code r11}：执行中（有 plan，但唯一根 {@code r12} 已作废，测 {@code ROOT_INSTANCE_NOT_FOUND}）。</li>
     * </ul>
     */
    private static ObjectNode buildFull11KeyNonEmptyPriorityState() throws Exception {
        String typesJson = """
                [
                  {
                    "identifier": "def/prio/child",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "子项",
                    "sentence": "子值{cv}。",
                    "fields": [
                      { "identifier": "cv", "name": "子值", "quantity": "必填", "type": "def/core/text", "description": "子文本" }
                    ]
                  },
                  {
                    "identifier": "def/prio/root",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "主根",
                    "sentence": "标题{title}，标签{tags}，子{sub}，值定{vdef}。",
                    "fields": [
                      { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" },
                      { "identifier": "tags", "name": "标签", "quantity": "列表", "list_spec": { "min_items": 1 }, "type": "def/core/text", "description": "标签列表" },
                      { "identifier": "sub", "name": "子项", "quantity": "必填", "type": "def/prio/child@1", "description": "子复合" },
                      { "identifier": "vdef", "name": "值定", "quantity": "必填", "type": "def/core/value_type_def", "description": "值定义" }
                    ]
                  },
                  {
                    "identifier": "def/prio/simple",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "简根",
                    "sentence": "名称{sname}。",
                    "fields": [
                      { "identifier": "sname", "name": "名称", "quantity": "必填", "type": "def/core/text", "description": "名称" }
                    ]
                  },
                  {
                    "identifier": "def/prio/with_param",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "带参入口",
                    "params": [
                      { "identifier": "p_in", "name": "输入参", "quantity": "必填", "type": "def/core/text" }
                    ],
                    "sentence": "值{val}。",
                    "fields": [
                      { "identifier": "val", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                    ],
                    "type_checks": [
                      { "scope": "本身", "form": "表达式", "content": "{$p_in} 不等于 \\"空\\"" }
                    ]
                  }
                ]
                """;
        String rootPlanJson = derivePlanJsonForTypes(typesJson, "def/prio/root@1");
        String simplePlanJson = derivePlanJsonForTypes(typesJson, "def/prio/simple@1");
        String paramPlanJson = derivePlanJsonForTypes(typesJson, "def/prio/with_param@1");

        // 从已登记 AI 调用缓存构造 1 条完全合法的 ai_cache + ai_call_logs
        CapabilityRegistry reg = DefaultCapabilities.registry();
        CallContext aiSeedCtx = reg.newCallContext();
        JsonNode aiSeedResp = aiSeedCtx.call("ai.call", MAPPER.readTree("""
                {
                  "call_kind": "抽取",
                  "input": {
                    "materials": ["主根测试素材全文"],
                    "field": {
                      "name": "名称",
                      "description": "名称",
                      "type": { "base": "def/core/text" }
                    },
                    "params": [],
                    "prior_fields": []
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "抽取", "reply_json": { "found": true, "value": "种子", "quote": "主根" } }
                    ]
                  }
                }
                """));
        assertThat(aiSeedResp.has("ok")).isTrue();
        String fp = aiSeedResp.path("ok").path("fingerprint").asText();

        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": %s,
                  "designs": [
                    { "name": "进行中无关草稿设计", "description": "用于填充非空 designs 切片", "status": "进行中" }
                  ],
                  "allocated_ids": ["r01","r02","r03","r04","r05","r06","r07","r08","r09","r10","r11","r12"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/prio/root@1", "status": "执行中", "plan": %s },
                    { "execution_id": "r06", "stage": "s1", "entry_type": "def/prio/simple@1", "status": "执行中", "plan": %s },
                    { "execution_id": "r07", "stage": "s1", "entry_type": "def/prio/simple@1", "status": "执行中", "plan": %s },
                    { "execution_id": "r08", "stage": "s1", "entry_type": "def/prio/simple@1", "status": "已创建" },
                    { "execution_id": "r09", "stage": "s1", "entry_type": "def/prio/with_param@1", "status": "已就绪", "plan": %s },
                    { "execution_id": "r10", "stage": "s1", "entry_type": "def/prio/simple@1", "status": "已就绪", "plan": %s },
                    { "execution_id": "r11", "stage": "s1", "entry_type": "def/prio/simple@1", "status": "执行中", "plan": %s }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "主根测试素材全文" },
                    { "execution_id": "r06", "doc": "src/d1", "source": "原始数据", "content": "已完成根素材" },
                    { "execution_id": "r10", "doc": "src/d1", "source": "原始数据", "content": "已就绪执行素材" },
                    { "execution_id": "r11", "doc": "src/d1", "source": "原始数据", "content": "无存活根执行素材" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/prio/root@1",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "title",
                          "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "主根", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        {
                          "field": "tags",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r04",
                              "value_kind": "字面量",
                              "value": "标签一",
                              "source": { "kind": "原文", "materials": ["src/d1/3~4"] },
                              "status": "已确认"
                            }
                          ]
                        },
                        {
                          "field": "sub",
                          "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/5~8"] }, "status": "已确认" }
                        },
                        {
                          "field": "vdef",
                          "status": "已确认",
                          "result": { "value_kind": "定义数据", "child_instance_id": "r03", "source": { "kind": "定义", "materials": ["src/d1/1~4"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/prio/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "sub",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1/5~8", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "cv",
                          "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "素材", "source": { "kind": "原文", "materials": ["src/d1/5~6"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/core/value_type_def",
                      "parent_instance_id": "r01",
                      "parent_field": "vdef",
                      "status": "处理中",
                      "materials": [{ "position": "src/d1/1~4", "source": "上层传下" }],
                      "fields": [
                        { "field": "readable_name", "status": "已确认" },
                        { "field": "description", "status": "已确认" },
                        {
                          "field": "base",
                          "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "def/core/text", "source": { "kind": "定义", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        {
                          "field": "options_ordered",
                          "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        { "field": "min_value", "status": "已确认" },
                        { "field": "max_value", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r05",
                      "execution_id": "r01",
                      "type": "def/prio/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "sub",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "历史旧子实例已作废",
                      "voided_by": "r02",
                      "materials": [{ "position": "src/d1/5~8", "source": "上层传下" }],
                      "fields": []
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r06",
                      "type": "def/prio/simple@1",
                      "status": "已完成",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "sname",
                          "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "完结名", "source": { "kind": "原文", "materials": ["src/d1/1~3"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r07",
                      "execution_id": "r07",
                      "type": "def/prio/simple@1",
                      "status": "处理中",
                      "materials": [],
                      "fields": []
                    },
                    {
                      "instance_id": "r12",
                      "execution_id": "r11",
                      "type": "def/prio/simple@1",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "唯一根已作废",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": []
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "未归属",
                      "position": "inst/s1[r01]/sub[r02]",
                      "found_at": { "kind": "核验", "name": "还原检查" },
                      "judgment": { "kind": "判断", "conclusion": "未归属信息", "evidence": ["src/d1/7~8"], "reason": "全文二字未归属" },
                      "steps": [{ "action": "交给设计", "result": "汇总至根实例仍未归属，作为定义反馈交给设计" }],
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    }
                  ],
                  "unassigned": [
                    {
                      "instance_id": "r02",
                      "seq": 1,
                      "position": "src/d1/7~8",
                      "status": "已上报",
                      "reported_problem_id": "p1"
                    }
                  ],
                  "model_instances": [
                    {
                      "instance_key": "mi-enabled",
                      "name": "启用模型",
                      "provider_key": "prov-mi",
                      "provider_type": "openai",
                      "provider_enabled": true,
                      "model_id": "gpt-test",
                      "enabled": true,
                      "is_default": false
                    },
                    {
                      "instance_key": "mi-disabled",
                      "name": "停用模型",
                      "provider_key": "prov-mi",
                      "provider_type": "openai",
                      "provider_enabled": true,
                      "model_id": "gpt-disabled",
                      "enabled": false,
                      "is_default": false
                    }
                  ],
                  "ai_cache": [
                    {
                      "call_kind": "抽取",
                      "prompt_version": "v1",
                      "model_instance": "fake-default",
                      "fingerprint": "%s",
                      "input": {
                        "materials": ["主根测试素材全文"],
                        "field": {
                          "name": "名称",
                          "description": "名称",
                          "type": { "base": "def/core/text" }
                        },
                        "params": [],
                        "prior_fields": []
                      },
                      "output": { "found": true, "value": "种子", "quote": "主根" }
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
                      "execution_id": "r06",
                      "instance_position": "inst/s1[r06]/sname",
                      "status": "SUCCESS",
                      "prompt": "[baton-prompt/v1] 抽取\\n{}",
                      "reply": "{\\"found\\":true,\\"value\\":\\"种子\\",\\"quote\\":\\"主根\\"}"
                    }
                  ]
                }
                """.formatted(
                typesJson,
                rootPlanJson,
                simplePlanJson,
                simplePlanJson,
                paramPlanJson,
                simplePlanJson,
                simplePlanJson,
                fp,
                fp
        ));
    }

    private static long querySingleLong(java.sql.Connection conn, String sql) throws java.sql.SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
