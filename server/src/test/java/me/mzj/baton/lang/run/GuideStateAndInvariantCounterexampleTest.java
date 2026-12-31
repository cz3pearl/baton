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
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.run.state.ReconStateSeeder;
import me.mzj.baton.lang.run.state.RunStateSeeder;
import me.mzj.baton.lang.unit.ImpactScopeResult;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitException;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 6.2（子目标 2/4）第 7/8 层引导与回答错误码白名单、第 A/B/C 级禁传 {@code state.annotations} 边界、
 * 第 D 级运行态编解码器（{@link GuideStateSeeder} / {@link GuideStateExporter}）单点脏前置反例矩阵，
 * 以及 11 项后状态强不变量（{@link GuideStateExpectation}）单点篡改反例测试（获批方案第四章第 3 层）。
 */
class GuideStateAndInvariantCounterexampleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    // =========================================================================
    // 1. 新能力错误码白名单双向精确守卫（17 / 23 / 20 项）
    // =========================================================================

    @Test
    void guideAnswerAndMarkMissingTempErrorCodeWhitelistsEnforceBidirectionalExactGuards() {
        assertThat(UnitErrorCode.values()).hasSize(33);
        assertThat(RunErrorCode.values()).hasSize(32);

        Set<UnitErrorCode> expectedGuideQuestion17 = EnumSet.of(
                UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                UnitErrorCode.FORMAT_KEY_UNKNOWN,
                UnitErrorCode.FORMAT_KEY_MISSING,
                UnitErrorCode.FORMAT_VALUE_INVALID,
                UnitErrorCode.EXECUTION_ID_INVALID,
                UnitErrorCode.PARAM_BINDING_INVALID,
                UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                UnitErrorCode.EXECUTION_NOT_FOUND,
                UnitErrorCode.EXECUTION_STATE_INVALID,
                UnitErrorCode.ROOT_INSTANCE_NOT_FOUND,
                UnitErrorCode.NO_GUIDANCE_PENDING,
                UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                UnitErrorCode.MODEL_INSTANCE_DISABLED,
                UnitErrorCode.FAKE_AI_NO_MATCH,
                UnitErrorCode.AI_INVOCATION_FAILED,
                UnitErrorCode.AI_OUTPUT_INVALID,
                UnitErrorCode.STORAGE_CONFLICT
        );
        assertThat(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_GUIDE_QUESTION))
                .hasSize(17)
                .isEqualTo(expectedGuideQuestion17);
        for (UnitErrorCode code : UnitErrorCode.values()) {
            if (expectedGuideQuestion17.contains(code)) {
                assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_GUIDE_QUESTION, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_GUIDE_QUESTION, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }

        Set<UnitErrorCode> expectedImpactScope21 = EnumSet.of(
                UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                UnitErrorCode.FORMAT_KEY_UNKNOWN,
                UnitErrorCode.FORMAT_KEY_MISSING,
                UnitErrorCode.INSTANCE_ID_INVALID,
                UnitErrorCode.PROBLEM_ID_INVALID,
                UnitErrorCode.IDENTIFIER_INVALID,
                UnitErrorCode.MATERIAL_POSITION_INVALID,
                UnitErrorCode.FORMAT_VALUE_INVALID,
                UnitErrorCode.FAKE_AI_SCRIPT_INVALID,
                UnitErrorCode.INSTANCE_NOT_FOUND,
                UnitErrorCode.INSTANCE_IMMUTABLE,
                UnitErrorCode.PROBLEM_NOT_FOUND,
                UnitErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                UnitErrorCode.FIELD_NOT_DECLARED,
                UnitErrorCode.MATERIAL_DOC_NOT_FOUND,
                UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                UnitErrorCode.MODEL_INSTANCE_DISABLED,
                UnitErrorCode.FAKE_AI_NO_MATCH,
                UnitErrorCode.AI_INVOCATION_FAILED,
                UnitErrorCode.AI_OUTPUT_INVALID,
                UnitErrorCode.STORAGE_CONFLICT
        );
        assertThat(UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_IMPACT_SCOPE))
                .hasSize(21)
                .isEqualTo(expectedImpactScope21);
        for (UnitErrorCode code : UnitErrorCode.values()) {
            if (expectedImpactScope21.contains(code)) {
                assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, null))
                .isInstanceOf(IllegalStateException.class);

        Set<RunErrorCode> exactAnswerLocal23 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.PROBLEM_ID_INVALID,
                RunErrorCode.IDENTIFIER_INVALID,
                RunErrorCode.MATERIAL_CONTENT_EMPTY,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                RunErrorCode.NO_GUIDANCE_PENDING,
                RunErrorCode.PROBLEM_NOT_FOUND,
                RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                RunErrorCode.FIELD_NOT_DECLARED,
                RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_DISABLED,
                RunErrorCode.FAKE_AI_NO_MATCH,
                RunErrorCode.AI_INVOCATION_FAILED,
                RunErrorCode.AI_OUTPUT_INVALID,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_ANSWER_LOCAL))
                .hasSize(23)
                .isEqualTo(exactAnswerLocal23);
        for (RunErrorCode code : RunErrorCode.values()) {
            if (exactAnswerLocal23.contains(code)) {
                assertThat(RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_LOCAL, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_LOCAL, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }

        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_ANSWER_WITH_IMPACT))
                .hasSize(23)
                .isEqualTo(exactAnswerLocal23);
        for (RunErrorCode code : RunErrorCode.values()) {
            if (exactAnswerLocal23.contains(code)) {
                assertThat(RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_WITH_IMPACT, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_WITH_IMPACT, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_WITH_IMPACT, null))
                .isInstanceOf(IllegalStateException.class);

        Set<RunErrorCode> exactMarkMissingTemp20 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.PROBLEM_ID_INVALID,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                RunErrorCode.NO_GUIDANCE_PENDING,
                RunErrorCode.PROBLEM_NOT_FOUND,
                RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                RunErrorCode.MODEL_INSTANCE_DISABLED,
                RunErrorCode.FAKE_AI_NO_MATCH,
                RunErrorCode.AI_INVOCATION_FAILED,
                RunErrorCode.AI_OUTPUT_INVALID,
                RunErrorCode.STORAGE_CONFLICT
        );
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_MARK_MISSING_TEMP))
                .hasSize(20)
                .isEqualTo(exactMarkMissingTemp20);
        for (RunErrorCode code : RunErrorCode.values()) {
            if (exactMarkMissingTemp20.contains(code)) {
                assertThat(RunErrorCode.requireAllowed(RunErrorCode.CAP_MARK_MISSING_TEMP, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunErrorCode.CAP_MARK_MISSING_TEMP, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }

        Set<RunErrorCode> exactConfirmMissingTemp12 = EnumSet.of(
                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                RunErrorCode.FORMAT_KEY_UNKNOWN,
                RunErrorCode.FORMAT_KEY_MISSING,
                RunErrorCode.FORMAT_VALUE_INVALID,
                RunErrorCode.EXECUTION_ID_INVALID,
                RunErrorCode.INSTANCE_POSITION_INVALID,
                RunErrorCode.DEF_POSITION_INVALID,
                RunErrorCode.EXECUTION_NOT_FOUND,
                RunErrorCode.PLAN_NOT_FOUND,
                RunErrorCode.EXECUTION_STATE_INVALID,
                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                RunErrorCode.MISSING_CONFIRMATION_STALE
        );
        assertThat(RunErrorCode.allowedForCapability(RunErrorCode.CAP_CONFIRM_MISSING_TEMP))
                .hasSize(12)
                .isEqualTo(exactConfirmMissingTemp12);
        for (RunErrorCode code : RunErrorCode.values()) {
            if (exactConfirmMissingTemp12.contains(code)) {
                assertThat(RunErrorCode.requireAllowed(RunErrorCode.CAP_CONFIRM_MISSING_TEMP, code)).isSameAs(code);
            } else {
                assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunErrorCode.CAP_CONFIRM_MISSING_TEMP, code))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunErrorCode.CAP_CONFIRM_MISSING_TEMP, null))
                .isInstanceOf(IllegalStateException.class);
    }

    // =========================================================================
    // 2. 第 A / B / C 级能力拒绝顶层 state.annotations（第 0 层 StateRejected / CapabilityInputException）
    // =========================================================================

    @Test
    void levelALevelBAndLevelCSeedersAndCapabilitiesRejectStateAnnotationsAtLayerZero() throws Exception {
        try (SandboxSession session = H2SandboxDatabase.open(false)) {
            DataSource ds = session.dataSource();

            ObjectNode emptyWithAnnotations = NF.objectNode();
            emptyWithAnnotations.putArray("annotations");

            assertThatThrownBy(() -> RunStateSeeder.seed(ds, emptyWithAnnotations, true, RunErrorCode.CAP_GET_STATE))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("annotations");

            assertThatThrownBy(() -> UnitStateSeeder.seed(ds, emptyWithAnnotations, true, UnitErrorCode.CAP_VALUE_FIELD))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("annotations");

            assertThatThrownBy(() -> ReconStateSeeder.seed(
                    ds, emptyWithAnnotations, true, RunErrorCode.CAP_EXECUTE
            ))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("annotations");
        }

        // 通过真实注册表边界调用第 A / B / C 级能力：传 state.annotations 均抛 CapabilityInputException（第 0 层拒绝）
        CapabilityRegistry reg = DefaultCapabilities.registry();
        ObjectNode reqA = NF.objectNode();
        reqA.set("state", NF.objectNode().set("annotations", NF.arrayNode()));
        reqA.put("execution_id", "r01");

        for (String legacyCap : List.of(
                RunCapabilities.GET_STATE,
                UnitCapabilities.VALUE_FIELD,
                UnitCapabilities.RECONSTRUCT,
                RunCapabilities.EXECUTE,
                RunCapabilities.RESUME
        )) {
            assertThatThrownBy(() -> reg.getRequired(legacyCap).handler().execute(
                    reqA,
                    reg.newCallContext()
            )).isInstanceOf(CapabilityInputException.class);
        }
    }

    // =========================================================================
    // 3. 第 D 级 GuideStateSeeder 三态正例往返与单点脏 state.annotations 原子回滚矩阵
    // =========================================================================

    @Test
    void guideStateSeederSupportsAllThreeImpactStatusesAndRollsBackAtomicallyOnDirtyAnnotations()
            throws Exception {
        // 3.1 省略 annotations 默认按 [] 装载且往返规范导出包含空 annotations 数组
        ObjectNode stateWithoutAnnotationsKey = loadCaseState("TC-RUN-GUIDE-016");
        stateWithoutAnnotationsKey.remove("annotations");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode exported = GuideStateSeeder.seed(
                    ds, stateWithoutAnnotationsKey, true, UnitErrorCode.CAP_GUIDE_QUESTION
            );
            assertThat(exported.path("annotations").isArray()).isTrue();
            assertThat(exported.path("annotations")).isEmpty();
            assertThat(CanonicalJsonPrinter.printJsonNode(exported))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(GuideStateExporter.read(ds)));
        }

        // 3.2 构造同时包含 DEFAULT_LOCAL、NO_PROPAGATE、PROPAGATED（含 evidence_positions 与 regen_start/new_start）
        //     三条注解的合法三态第 D 级状态，验证单事务装载与 11 键规范导出逐字节幂等
        ObjectNode validThreeStatusState = buildValidThreeStatusAnnotationState();
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode seeded = GuideStateSeeder.seed(
                    ds, validThreeStatusState, true, RunErrorCode.CAP_ANSWER_LOCAL
            );
            assertThat(seeded.path("annotations")).hasSize(3);
            assertThat(seeded.path("annotations").get(0).path("impact_status").textValue())
                    .isEqualTo("DEFAULT_LOCAL");
            assertThat(seeded.path("annotations").get(1).path("impact_status").textValue())
                    .isEqualTo("NO_PROPAGATE");
            assertThat(seeded.path("annotations").get(2).path("impact_status").textValue())
                    .isEqualTo("PROPAGATED");
            assertThat(seeded.path("annotations").get(2).path("target_position").textValue())
                    .isEqualTo("inst/s1[r01]");
            assertThat(seeded.path("annotations").get(2).path("evidence_positions")).hasSize(2);
            assertThat(CanonicalJsonPrinter.printJsonNode(seeded))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(GuideStateExporter.read(ds)));
        }

        // 3.3 脏 state.annotations 单点反例矩阵：逐项抛 StateRejectedException 且整单回滚为空库状态
        List<Map.Entry<String, Consumer<ObjectNode>>> dirtyMutations = List.of(
                Map.entry("annotations 顶层不是数组", s -> s.put("annotations", "bad")),
                Map.entry("注解条目含未知键 extra_key", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).put("extra_key", 1)),
                Map.entry("注解条目缺少必填键 question_text", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).remove("question_text")),
                Map.entry("annotation_no 不从 1 连续递增（跳号为 2）", s -> {
                    ObjectNode a0 = (ObjectNode) s.withArray("annotations").get(0);
                    a0.put("annotation_no", 2);
                    a0.put("annotation_id", "a2");
                }),
                Map.entry("annotation_id 与 'a' + annotation_no 失配", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).put("annotation_id", "a9")),
                Map.entry("关联执行处于 '已就绪' 未启动状态", s -> {
                    ObjectNode exec2 = NF.objectNode();
                    exec2.put("execution_id", "r99");
                    exec2.put("stage", "s1");
                    exec2.put("entry_type", "def/guide_d/parent@1");
                    exec2.put("status", "已就绪");
                    s.withArray("allocated_ids").add("r99");
                    s.withArray("executions").add(exec2);
                    ((ObjectNode) s.withArray("annotations").get(0)).put("execution_id", "r99");
                }),
                Map.entry("material_doc 带字符区间切片（非整份文档位置）", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).put("material_doc", "src/d2/1~2")),
                Map.entry("material_doc 来源为 '原始数据' 而非 '用户补充'", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).put("material_doc", "src/d1")),
                Map.entry("同执行两条注解重复绑定同一份 '用户补充' 文档", s ->
                        ((ObjectNode) s.withArray("annotations").get(1)).put("material_doc", "src/d2")),
                Map.entry("asking_field 未在提问复合实例类型中声明", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).put("asking_field", "undeclared_f")),
                Map.entry("asking_position 与父链实时派生位置不一致", s ->
                        ((ObjectNode) s.withArray("annotations").get(0))
                                .put("asking_position", "inst/s1[r99]/child[r02]")),
                Map.entry("DEFAULT_LOCAL 非法携带 target_instance_id", s ->
                        ((ObjectNode) s.withArray("annotations").get(0)).put("target_instance_id", "r01")),
                Map.entry("NO_PROPAGATE 缺少 impact_reason", s ->
                        ((ObjectNode) s.withArray("annotations").get(1)).remove("impact_reason")),
                Map.entry("PROPAGATED target_instance_id 等于 asking_instance_id（非严格祖先）", s -> {
                    ObjectNode a2 = (ObjectNode) s.withArray("annotations").get(2);
                    a2.put("target_instance_id", a2.get("asking_instance_id").textValue());
                    a2.remove("target_position");
                }),
                Map.entry("PROPAGATED evidence_positions 跨出关联的 material_doc 文档", s -> {
                    ArrayNode ev = ((ObjectNode) s.withArray("annotations").get(2)).putArray("evidence_positions");
                    ev.add("src/d1/1~2");
                }),
                Map.entry("PROPAGATED evidence_positions 码点越界", s -> {
                    ArrayNode ev = ((ObjectNode) s.withArray("annotations").get(2)).putArray("evidence_positions");
                    ev.add("src/d4/1~999");
                }),
                Map.entry("regen_start_instance_id 与 new_start_instance_id 不成对出现", s ->
                        ((ObjectNode) s.withArray("annotations").get(2)).remove("new_start_instance_id")),
                Map.entry("regen_start_instance_id 指向未作废的活跃实例", s ->
                        ((ObjectNode) s.withArray("annotations").get(2)).put("regen_start_instance_id", "r05"))
        );

        for (Map.Entry<String, Consumer<ObjectNode>> entry : dirtyMutations) {
            ObjectNode mutated = validThreeStatusState.deepCopy();
            entry.getValue().accept(mutated);
            try (SandboxSession session = H2SandboxDatabase.open(true)) {
                DataSource ds = session.dataSource();
                ObjectNode cleanBuiltinsState = GuideStateExporter.read(ds);
                assertThatThrownBy(() -> GuideStateSeeder.seed(
                        ds, mutated, true, RunErrorCode.CAP_ANSWER_LOCAL
                ))
                        .as("脏前置场景应被第 0 层拒绝: " + entry.getKey())
                        .isInstanceOf(StateRejectedException.class);
                assertThat(GuideStateExporter.read(ds))
                        .as("脏前置回滚后沙盒库应无任何新增运行态残留: " + entry.getKey())
                        .isEqualTo(cleanBuiltinsState);
            }
        }
    }

    // =========================================================================
    // 4. GuideStateExpectation 全部 11 项强不变量单点篡改反例核验
    // =========================================================================

    @Test
    void guideStateExpectationDetectsSinglePointTamperingAcrossAllElevenInvariants() throws Exception {
        CaseRunner runner = CaseRunner.createDefault();

        // 选取真实通过用例采集合法 (input, response, before, after) 基线快照
        CaseBaseline guideBase = captureBaseline(runner, "TC-RUN-GUIDE-009", "unit.state");
        CaseBaseline answerBase = captureBaseline(runner, "TC-RUN-GUIDE-016", "run.state");
        CaseBaseline missingBase = captureBaseline(runner, "TC-RUN-GUIDE-028", "run.state");

        // 基线自身核验必须全部通过
        assertThat(GuideStateExpectation.verify(
                UnitCapabilities.GUIDE_QUESTION,
                guideBase.input(),
                guideBase.response(),
                guideBase.before(),
                guideBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.ANSWER_LOCAL,
                answerBase.input(),
                answerBase.response(),
                answerBase.before(),
                answerBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.MARK_MISSING_TEMP,
                missingBase.input(),
                missingBase.response(),
                missingBase.before(),
                missingBase.after()
        )).isEmpty();

        // 不变量 1：篡改 after.model_instances 只读配置
        ObjectNode inv1After = answerBase.after().deepCopy();
        ObjectNode extraModel = NF.objectNode()
                .put("instance_key", "tampered-m1")
                .put("name", "tampered-m1")
                .put("provider_key", "prov-tampered-m1")
                .put("provider_type", "openai")
                .put("provider_enabled", true)
                .put("model_id", "gpt-x")
                .put("enabled", true)
                .put("is_default", false);
        inv1After.withArray("model_instances").add(extraModel);
        assertMismatchContains(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv1After,
                "不变量 1"
        );

        // 不变量 2（分支 A）：unit.guide_question 偷改业务表 problems 切片
        ObjectNode inv2GuideAfter = guideBase.after().deepCopy();
        ((ObjectNode) inv2GuideAfter.withArray("problems").get(0))
                .with("judgment")
                .put("reason", "被篡改理由");
        assertMismatchContains(
                UnitCapabilities.GUIDE_QUESTION, guideBase.input(), guideBase.response(), guideBase.before(), inv2GuideAfter,
                "unit.guide_question 修改了业务运行表"
        );

        // 不变量 2（分支 B）：非调用期错误响应却修改了 after 状态
        ObjectNode nonAiErrResp = NF.objectNode().put("error", "NO_GUIDANCE_PENDING");
        assertMismatchContains(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), nonAiErrResp, answerBase.before(), answerBase.after(),
                "不变量 2"
        );

        // 不变量 3：篡改已存在 allocated_ids 前缀顺序
        ObjectNode inv3After = answerBase.after().deepCopy();
        inv3After.withArray("allocated_ids").set(0, NF.textNode("r99"));
        assertMismatchContains(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv3After,
                "allocated_ids"
        );

        // 不变量 4：G4 已作废旧实例 r01 的 void_reason 被删除（破坏 G4 留痕完整性）
        ObjectNode inv4After = answerBase.after().deepCopy();
        for (JsonNode inst : inv4After.withArray("instances")) {
            if (inst.path("voided").asBoolean(false)) {
                ((ObjectNode) inst).remove("void_reason");
                break;
            }
        }
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv4After
        )).isPresent();

        // 不变量 5：G1 暂缺列表字段 team#members 下残留非空 items 数组
        ObjectNode inv5After = missingBase.after().deepCopy();
        for (JsonNode inst : inv5After.withArray("instances")) {
            if (!inst.path("voided").asBoolean(false)) {
                for (JsonNode f : inst.withArray("fields")) {
                    if ("暂缺".equals(f.path("status").textValue()) && f.has("items")) {
                        ObjectNode strayItem = NF.objectNode();
                        strayItem.put("item_seq", 1);
                        strayItem.put("item_id", "r98");
                        strayItem.put("item_position", "inst/s1[r01]/members[r98]");
                        strayItem.put("value_kind", "字面量");
                        strayItem.put("value", "幽灵项");
                        strayItem.set("source", NF.objectNode()
                                .put("kind", "原文")
                                .set("materials", NF.arrayNode().add("src/d1/1~2")));
                        strayItem.put("status", "暂缺");
                        ((ObjectNode) f).withArray("items").add(strayItem);
                        break;
                    }
                }
            }
        }
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.MARK_MISSING_TEMP,
                missingBase.input(),
                missingBase.response(),
                missingBase.before(),
                inv5After
        )).isPresent();

        // 不变量 6：G2 活跃实例引用字段 ref_target_id 指向已作废实例 r01
        ObjectNode inv6After = answerBase.after().deepCopy();
        for (JsonNode inst : inv6After.withArray("instances")) {
            if (!inst.path("voided").asBoolean(false)) {
                ObjectNode f0 = (ObjectNode) inst.withArray("fields").get(0);
                ObjectNode badRes = NF.objectNode();
                badRes.put("value_kind", "引用");
                badRes.put("ref_position", "inst/s1[r01]");
                badRes.put("ref_target_id", "r01");
                ObjectNode src = NF.objectNode();
                src.put("kind", "原文");
                src.putArray("materials").add("src/d1/1~2");
                badRes.set("source", src);
                badRes.put("status", "已确认");
                f0.set("result", badRes);
                break;
            }
        }
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv6After
        )).isPresent();

        // 不变量 7：活跃完成态实例存在 '待处理' 字段却仍标为 '已完成'
        ObjectNode inv7After = answerBase.after().deepCopy();
        for (JsonNode inst : inv7After.withArray("instances")) {
            if (!inst.path("voided").asBoolean(false)) {
                ObjectNode f0 = (ObjectNode) inst.withArray("fields").get(0);
                f0.put("status", "待处理");
                f0.remove("result");
                break;
            }
        }
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv7After
        )).isPresent();

        // 不变量 8：篡改 ok.rendered_root 与活跃树真实按句式渲染文本不一致
        ObjectNode inv8Resp = answerBase.response().deepCopy();
        ((ObjectNode) inv8Resp.get("ok")).put("rendered_root", "被篡改的根实例渲染文本");
        assertMismatchContains(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), inv8Resp, answerBase.before(), answerBase.after(),
                "rendered_root"
        );

        // 不变量 9：after.annotations[0] 中删除 new_start_instance_id 破坏注解成对重生成追溯自洽性
        ObjectNode inv9After = answerBase.after().deepCopy();
        ((ObjectNode) inv9After.withArray("annotations").get(0)).remove("new_start_instance_id");
        assertMismatchContains(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv9After,
                "不变量 9"
        );

        // 不变量 10：after.unassigned 注入关联不存在文档的脏未归属行
        ObjectNode inv10After = answerBase.after().deepCopy();
        ObjectNode badUna = NF.objectNode();
        badUna.put("instance_id", "r02");
        badUna.put("seq", 1);
        badUna.put("position", "src/d99/1~2");
        badUna.put("status", "待归属");
        badUna.put("eliminated", false);
        inv10After.withArray("unassigned").add(badUna);
        assertThat(GuideStateExpectation.verify(
                RunCapabilities.ANSWER_LOCAL, answerBase.input(), answerBase.response(), answerBase.before(), inv10After
        )).isPresent();

        // 不变量 11：run.mark_missing_temp 篡改 ok.missing_fields 列表元素与实际活跃暂缺字段不匹配
        ObjectNode inv11Resp = missingBase.response().deepCopy();
        ((ObjectNode) inv11Resp.get("ok")).putArray("missing_fields").add("inst/s1[r01]/team_name");
        assertMismatchContains(
                RunCapabilities.MARK_MISSING_TEMP,
                missingBase.input(),
                inv11Resp,
                missingBase.before(),
                missingBase.after(),
                "不变量 11"
        );
    }

    // =========================================================================
    // 5. GuideStateExpectation 针对第 7 层 unit.impact_scope 的单点篡改反例核验
    // =========================================================================

    @Test
    void guideStateExpectationDetectsSinglePointTamperingForUnitImpactScope() throws Exception {
        assertThat(GuideStateExpectation.forCapability(UnitErrorCode.CAP_IMPACT_SCOPE).expectedAttachmentKey())
                .isEqualTo(UnitStateExpectation.STATE_ATTACHMENT);

        CaseBaseline noPropBase = captureImpactScopeBaseline("TC-RUN-IMPACT-019");
        CaseBaseline propBase = captureImpactScopeBaseline("TC-RUN-IMPACT-021");
        CaseBaseline aiErrBase = captureImpactScopeBaseline("TC-RUN-IMPACT-051");

        assertThat(GuideStateExpectation.verify(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                noPropBase.input(),
                noPropBase.response(),
                noPropBase.before(),
                noPropBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                propBase.input(),
                propBase.response(),
                propBase.before(),
                propBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                aiErrBase.input(),
                aiErrBase.response(),
                aiErrBase.before(),
                aiErrBase.after()
        )).isEmpty();

        // 1. 篡改 after.instances（unit.impact_scope 严禁修改 instances）
        ObjectNode tamperedInstancesAfter = propBase.after().deepCopy();
        ((ObjectNode) tamperedInstancesAfter.withArray("instances").get(0)).put("status", "已完成");
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                propBase.input(),
                propBase.response(),
                propBase.before(),
                tamperedInstancesAfter,
                "unit.impact_scope 修改了只读运行表 instances"
        );

        // 2. 篡改 after.material_docs（第 7 层能力严禁修改 material_docs）
        ObjectNode tamperedDocsAfter = propBase.after().deepCopy();
        ObjectNode strayDoc = NF.objectNode()
                .put("execution_id", "r01")
                .put("doc_no", 99)
                .put("doc", "src/d99")
                .put("source", "用户补充")
                .put("char_count", 2)
                .put("content", "多余");
        tamperedDocsAfter.withArray("material_docs").add(strayDoc);
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                propBase.input(),
                propBase.response(),
                propBase.before(),
                tamperedDocsAfter,
                "material_docs"
        );

        // 3. 篡改 ok 固定 4 键顺序（将 propagate 排在 annotation 之前）
        ObjectNode origOk = (ObjectNode) propBase.response().get("ok");
        ObjectNode wrongOrderOk = NF.objectNode();
        wrongOrderOk.put("propagate", origOk.get("propagate").booleanValue());
        wrongOrderOk.set("annotation", origOk.get("annotation").deepCopy());
        wrongOrderOk.put("regen_start_instance_id", origOk.get("regen_start_instance_id").textValue());
        wrongOrderOk.put("regen_start_position", origOk.get("regen_start_position").textValue());
        ObjectNode wrongOrderResp = NF.objectNode();
        wrongOrderResp.set("ok", wrongOrderOk);
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                propBase.input(),
                wrongOrderResp,
                propBase.before(),
                propBase.after(),
                "ok 顶层固定键序"
        );

        // 4. 篡改 ok.annotation 使其与 after.annotations 末尾新增注解不一致
        ObjectNode mismatchedAnnResp = propBase.response().deepCopy();
        ((ObjectNode) mismatchedAnnResp.with("ok").with("annotation"))
                .put("impact_reason", "与库表末尾新增注解不一致的理由");
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                propBase.input(),
                mismatchedAnnResp,
                propBase.before(),
                propBase.after(),
                "ok.annotation 与目标执行末尾新增注解不一致"
        );

        // 5. 篡改 ok.regen_start_instance_id（propagate=true 时未指向 target_instance_id）
        ObjectNode badRegenStartResp = propBase.response().deepCopy();
        ((ObjectNode) badRegenStartResp.get("ok")).put("regen_start_instance_id", "r03");
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                propBase.input(),
                badRegenStartResp,
                propBase.before(),
                propBase.after(),
                "regen_start_*"
        );

        // 6. 调用期 AI 错误（AI_OUTPUT_INVALID）但未回滚 after.annotations
        ObjectNode unrolledAiErrAfter = aiErrBase.after().deepCopy();
        unrolledAiErrAfter.withArray("annotations").add(noPropBase.after().withArray("annotations").get(0).deepCopy());
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                aiErrBase.input(),
                aiErrBase.response(),
                aiErrBase.before(),
                unrolledAiErrAfter,
                "annotations 未回滚"
        );

        // 7. 非调用期前置错误（PROBLEM_NOT_AWAITING_GUIDE）但 after 未回滚至 before
        ObjectNode nonAiErrResp = NF.objectNode().put("error", "PROBLEM_NOT_AWAITING_GUIDE");
        assertMismatchContains(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                noPropBase.input(),
                nonAiErrResp,
                noPropBase.before(),
                noPropBase.after(),
                "未回滚至 before"
        );
    }

    // =========================================================================
    // 6. GuideStateExpectation 针对第 8 层 run.answer_with_impact 的单点篡改反例核验
    // =========================================================================

    @Test
    void guideStateExpectationDetectsSinglePointTamperingForRunAnswerWithImpact() throws Exception {
        assertThat(GuideStateExpectation.forCapability(RunErrorCode.CAP_ANSWER_WITH_IMPACT).expectedAttachmentKey())
                .isEqualTo("run.state");

        CaseRunner runner = CaseRunner.createDefault();
        CaseBaseline noPropBase = captureImpactCaseBaseline(runner, "TC-RUN-IMPACT-025", "run.state");
        CaseBaseline propBase = captureImpactCaseBaseline(runner, "TC-RUN-IMPACT-026", "run.state");
        CaseBaseline aiErrBase = captureImpactCaseBaseline(runner, "TC-RUN-IMPACT-075", "run.state");

        assertThat(GuideStateExpectation.verify(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                noPropBase.input(),
                noPropBase.response(),
                noPropBase.before(),
                noPropBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                propBase.input(),
                propBase.response(),
                propBase.before(),
                propBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                aiErrBase.input(),
                aiErrBase.response(),
                aiErrBase.before(),
                aiErrBase.after()
        )).isEmpty();

        // 1. 残留已作废宿主悬空未结用户问题（删去 p2 的 outcome 并把执行退回 '执行中'，触发不变量 8 拦截）
        ObjectNode danglingProbAfter = propBase.after().deepCopy();
        ((ObjectNode) danglingProbAfter.withArray("executions").get(0))
                .put("status", "执行中")
                .remove("outcome");
        for (JsonNode p : danglingProbAfter.withArray("problems")) {
            if ("p2".equals(p.path("problem_id").textValue())) {
                ((ObjectNode) p).remove("outcome");
            }
        }
        ObjectNode danglingProbResp = propBase.response().deepCopy();
        ((ObjectNode) danglingProbResp.with("ok").with("execution"))
                .put("status", "执行中")
                .remove("outcome");
        danglingProbResp.with("ok").set("problems", danglingProbAfter.get("problems").deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                propBase.input(),
                danglingProbResp,
                propBase.before(),
                danglingProbAfter,
                "不变量 8"
        );

        // 2. 调用期 AI 错误（AI_OUTPUT_INVALID）但未回滚 after.annotations（写入了脏注解）
        ObjectNode unrolledAiErrAfter = aiErrBase.after().deepCopy();
        unrolledAiErrAfter.withArray("annotations")
                .add(noPropBase.after().withArray("annotations").get(0).deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                aiErrBase.input(),
                aiErrBase.response(),
                aiErrBase.before(),
                unrolledAiErrAfter,
                "annotations"
        );

        // 3. 非调用期前置错误（NO_GUIDANCE_PENDING）但 after 未回滚至 before
        ObjectNode nonAiErrResp = NF.objectNode().put("error", "NO_GUIDANCE_PENDING");
        assertMismatchContains(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                noPropBase.input(),
                nonAiErrResp,
                noPropBase.before(),
                noPropBase.after(),
                "不变量 2"
        );

        // 4. run.answer_with_impact 新增注解非法使用 DEFAULT_LOCAL 状态（仅允许 NO_PROPAGATE 或 PROPAGATED）
        ObjectNode illegalDefaultLocalAfter = noPropBase.after().deepCopy();
        ObjectNode ann0 = (ObjectNode) illegalDefaultLocalAfter.withArray("annotations").get(0);
        ann0.put("impact_status", "DEFAULT_LOCAL");
        ann0.remove("impact_reason");
        ObjectNode illegalDefaultLocalResp = noPropBase.response().deepCopy();
        illegalDefaultLocalResp.with("ok").set("annotation", ann0.deepCopy());
        illegalDefaultLocalResp.with("ok")
                .set("annotations", illegalDefaultLocalAfter.get("annotations").deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                noPropBase.input(),
                illegalDefaultLocalResp,
                noPropBase.before(),
                illegalDefaultLocalAfter,
                "run.answer_with_impact"
        );

        // 5. run.answer_with_impact 新增注解缺失 regen_start_instance_id / new_start_instance_id
        ObjectNode missingRegenPairAfter = propBase.after().deepCopy();
        ObjectNode propAnn0 = (ObjectNode) missingRegenPairAfter.withArray("annotations").get(0);
        propAnn0.remove("regen_start_instance_id");
        propAnn0.remove("new_start_instance_id");
        ObjectNode missingRegenPairResp = propBase.response().deepCopy();
        missingRegenPairResp.with("ok").set("annotation", propAnn0.deepCopy());
        missingRegenPairResp.with("ok")
                .set("annotations", missingRegenPairAfter.get("annotations").deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                propBase.input(),
                missingRegenPairResp,
                propBase.before(),
                missingRegenPairAfter,
                "不变量 9"
        );

        // 6. run.answer_with_impact 成功返回 ok 固定 8 键顺序被篡改
        ObjectNode origOk = (ObjectNode) propBase.response().get("ok");
        ObjectNode wrongOrderOk = NF.objectNode();
        wrongOrderOk.set("annotation", origOk.get("annotation").deepCopy());
        wrongOrderOk.set("execution", origOk.get("execution").deepCopy());
        wrongOrderOk.put("root_instance_id", origOk.get("root_instance_id").textValue());
        wrongOrderOk.put("rendered_root", origOk.get("rendered_root").textValue());
        wrongOrderOk.set("instances", origOk.get("instances").deepCopy());
        wrongOrderOk.set("problems", origOk.get("problems").deepCopy());
        wrongOrderOk.set("unassigned", origOk.get("unassigned").deepCopy());
        wrongOrderOk.set("annotations", origOk.get("annotations").deepCopy());
        ObjectNode wrongOrderResp = NF.objectNode();
        wrongOrderResp.set("ok", wrongOrderOk);
        assertMismatchContains(
                RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                propBase.input(),
                wrongOrderResp,
                propBase.before(),
                propBase.after(),
                "ok 顶层固定键序"
        );
    }

    // =========================================================================
    // 7. GuideStateExpectation 针对步骤 6.4 run.confirm_missing_temp 与三分支结束判定的单点篡改反例核验
    // =========================================================================

    @Test
    void guideStateExpectationDetectsSinglePointTamperingForRunConfirmMissingTempAndEndingJudgment()
            throws Exception {
        assertThat(GuideStateExpectation.forCapability(RunErrorCode.CAP_CONFIRM_MISSING_TEMP).expectedAttachmentKey())
                .isEqualTo("run.state");

        CaseRunner runner = CaseRunner.createDefault();
        CaseBaseline blockedMissingBase = captureEndCaseBaseline(runner, "TC-RUN-END-006", "run.state");
        CaseBaseline confirmCompleteBase = captureEndCaseBaseline(runner, "TC-RUN-END-009", "run.state");
        CaseBaseline confirmAbandonBase = captureEndCaseBaseline(runner, "TC-RUN-END-013", "run.state");

        assertThat(GuideStateExpectation.verify(
                RunErrorCode.CAP_MARK_MISSING_TEMP,
                blockedMissingBase.input(),
                blockedMissingBase.response(),
                blockedMissingBase.before(),
                blockedMissingBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmCompleteBase.input(),
                confirmCompleteBase.response(),
                confirmCompleteBase.before(),
                confirmCompleteBase.after()
        )).isEmpty();
        assertThat(GuideStateExpectation.verify(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmAbandonBase.input(),
                confirmAbandonBase.response(),
                confirmAbandonBase.before(),
                confirmAbandonBase.after()
        )).isEmpty();

        // 1. 不变量 3：run.confirm_missing_temp 成功返回时偷改只读 allocated_ids
        ObjectNode tamperedAllocAfter = confirmCompleteBase.after().deepCopy();
        tamperedAllocAfter.withArray("allocated_ids").add("r99");
        assertMismatchContains(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmCompleteBase.input(),
                confirmCompleteBase.response(),
                confirmCompleteBase.before(),
                tamperedAllocAfter,
                "不变量 3"
        );

        // 2. 不变量 7（确认完成篡改暂缺字段元数据 provided_by）
        ObjectNode tamperedMetaAfter = confirmCompleteBase.after().deepCopy();
        for (JsonNode inst : tamperedMetaAfter.withArray("instances")) {
            if (!inst.path("voided").asBoolean(false)) {
                for (JsonNode f : inst.withArray("fields")) {
                    if ("暂缺".equals(f.path("status").textValue())) {
                        ((ObjectNode) f).put("provided_by", "被篡改的提供人");
                    }
                }
            }
        }
        ObjectNode tamperedMetaResp = confirmCompleteBase.response().deepCopy();
        tamperedMetaResp.with("ok").set("instances", tamperedMetaAfter.get("instances").deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmCompleteBase.input(),
                tamperedMetaResp,
                confirmCompleteBase.before(),
                tamperedMetaAfter,
                "不变量 7"
        );

        // 3. 不变量 7（确认完成却遗漏活跃业务复合实例未封板为 '已完成'）
        ObjectNode unsealedAfter = confirmCompleteBase.after().deepCopy();
        ((ObjectNode) unsealedAfter.withArray("instances").get(0)).put("status", "处理中");
        ObjectNode unsealedResp = confirmCompleteBase.response().deepCopy();
        unsealedResp.with("ok").set("instances", unsealedAfter.get("instances").deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmCompleteBase.input(),
                unsealedResp,
                confirmCompleteBase.before(),
                unsealedAfter,
                "不变量 7"
        );

        // 4. 不变量 7（decision='放弃' 却修改了实例状态）
        ObjectNode mutatedAbandonAfter = confirmAbandonBase.after().deepCopy();
        ((ObjectNode) mutatedAbandonAfter.withArray("instances").get(0)).put("status", "已完成");
        ObjectNode mutatedAbandonResp = confirmAbandonBase.response().deepCopy();
        mutatedAbandonResp.with("ok").set("instances", mutatedAbandonAfter.get("instances").deepCopy());
        assertMismatchContains(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmAbandonBase.input(),
                mutatedAbandonResp,
                confirmAbandonBase.before(),
                mutatedAbandonAfter,
                "不变量 7"
        );

        // 5. 不变量 8（decision='确认完成' 执行终态却写为 '未完成'）
        ObjectNode wrongConfirmOutcomeAfter = confirmCompleteBase.after().deepCopy();
        ((ObjectNode) wrongConfirmOutcomeAfter.withArray("executions").get(0)).put("outcome", "未完成");
        ObjectNode wrongConfirmOutcomeResp = confirmCompleteBase.response().deepCopy();
        ((ObjectNode) wrongConfirmOutcomeResp.with("ok").with("execution")).put("outcome", "未完成");
        assertMismatchContains(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmCompleteBase.input(),
                wrongConfirmOutcomeResp,
                confirmCompleteBase.before(),
                wrongConfirmOutcomeAfter,
                "不变量 8"
        );

        // 6. 不变量 8（run.mark_missing_temp 解决最后待引导后活跃树无待引导但含受阻，却保持 '执行中' 或误置 '完成'）
        ObjectNode blockedStayRunningAfter = blockedMissingBase.after().deepCopy();
        ((ObjectNode) blockedStayRunningAfter.withArray("executions").get(0))
                .put("status", "执行中")
                .remove("outcome");
        ObjectNode blockedStayRunningResp = blockedMissingBase.response().deepCopy();
        ((ObjectNode) blockedStayRunningResp.with("ok").with("execution"))
                .put("status", "执行中")
                .remove("outcome");
        assertMismatchContains(
                RunErrorCode.CAP_MARK_MISSING_TEMP,
                blockedMissingBase.input(),
                blockedStayRunningResp,
                blockedMissingBase.before(),
                blockedStayRunningAfter,
                "不变量 8"
        );

        ObjectNode blockedWrongCompleteAfter = blockedMissingBase.after().deepCopy();
        ((ObjectNode) blockedWrongCompleteAfter.withArray("executions").get(0)).put("outcome", "完成");
        ObjectNode blockedWrongCompleteResp = blockedMissingBase.response().deepCopy();
        ((ObjectNode) blockedWrongCompleteResp.with("ok").with("execution")).put("outcome", "完成");
        assertMismatchContains(
                RunErrorCode.CAP_MARK_MISSING_TEMP,
                blockedMissingBase.input(),
                blockedWrongCompleteResp,
                blockedMissingBase.before(),
                blockedWrongCompleteAfter,
                "不变量 8"
        );

        // 7. 不变量 9（run.confirm_missing_temp 成功返回 ok 固定 10 键顺序被篡改）
        ObjectNode origConfirmOk = (ObjectNode) confirmCompleteBase.response().get("ok");
        ObjectNode wrongConfirmOrderOk = NF.objectNode();
        wrongConfirmOrderOk.put("decision", origConfirmOk.get("decision").textValue());
        wrongConfirmOrderOk.set("execution", origConfirmOk.get("execution").deepCopy());
        wrongConfirmOrderOk.set("confirmed_missing_fields", origConfirmOk.get("confirmed_missing_fields").deepCopy());
        wrongConfirmOrderOk.set("confirmed_deferred_checks", origConfirmOk.get("confirmed_deferred_checks").deepCopy());
        wrongConfirmOrderOk.put("root_instance_id", origConfirmOk.get("root_instance_id").textValue());
        wrongConfirmOrderOk.put("rendered_root", origConfirmOk.get("rendered_root").textValue());
        wrongConfirmOrderOk.set("instances", origConfirmOk.get("instances").deepCopy());
        wrongConfirmOrderOk.set("problems", origConfirmOk.get("problems").deepCopy());
        wrongConfirmOrderOk.set("unassigned", origConfirmOk.get("unassigned").deepCopy());
        wrongConfirmOrderOk.set("annotations", origConfirmOk.get("annotations").deepCopy());
        ObjectNode wrongConfirmOrderResp = NF.objectNode();
        wrongConfirmOrderResp.set("ok", wrongConfirmOrderOk);
        assertMismatchContains(
                RunErrorCode.CAP_CONFIRM_MISSING_TEMP,
                confirmCompleteBase.input(),
                wrongConfirmOrderResp,
                confirmCompleteBase.before(),
                confirmCompleteBase.after(),
                "ok 顶层固定键序"
        );
    }

    private static CaseBaseline captureEndCaseBaseline(
            CaseRunner runner,
            String caseId,
            String attachmentKey
    ) throws Exception {
        CaseGroupFile.CaseItem item;
        try (InputStream in = GuideStateAndInvariantCounterexampleTest.class
                .getResourceAsStream("/lang/TC-RUN-END.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            item = group.cases().stream()
                    .filter(c -> caseId.equals(c.id()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("未找到用例: " + caseId));
        }
        CaseRunner.CaseRunResult res = runner.runCase(item);
        assertThat(res.passed()).as("基线用例 " + caseId + " 必须先通过: " + res.failureReason()).isTrue();
        CallContext ctx = runner.registry().newCallContext();
        JsonNode actual = ctx.call(item.capability(), item.input());
        JsonNode states = ctx.attachments().get(attachmentKey);
        assertThat(states).isNotNull();
        return new CaseBaseline(
                (ObjectNode) item.input().deepCopy(),
                (ObjectNode) actual.deepCopy(),
                (ObjectNode) states.get("before").deepCopy(),
                (ObjectNode) states.get("after").deepCopy()
        );
    }

    private static CaseBaseline captureImpactCaseBaseline(
            CaseRunner runner,
            String caseId,
            String attachmentKey
    ) throws Exception {
        CaseGroupFile.CaseItem item;
        try (InputStream in = GuideStateAndInvariantCounterexampleTest.class
                .getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            item = group.cases().stream()
                    .filter(c -> caseId.equals(c.id()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("未找到用例: " + caseId));
        }
        CaseRunner.CaseRunResult res = runner.runCase(item);
        assertThat(res.passed()).as("基线用例 " + caseId + " 必须先通过: " + res.failureReason()).isTrue();
        CallContext ctx = runner.registry().newCallContext();
        JsonNode actual = ctx.call(item.capability(), item.input());
        JsonNode states = ctx.attachments().get(attachmentKey);
        assertThat(states).isNotNull();
        return new CaseBaseline(
                (ObjectNode) item.input().deepCopy(),
                (ObjectNode) actual.deepCopy(),
                (ObjectNode) states.get("before").deepCopy(),
                (ObjectNode) states.get("after").deepCopy()
        );
    }

    private static CaseBaseline captureImpactScopeBaseline(String caseId) throws Exception {
        CaseGroupFile.CaseItem item;
        try (InputStream in = GuideStateAndInvariantCounterexampleTest.class
                .getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            item = group.cases().stream()
                    .filter(c -> caseId.equals(c.id()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("未找到用例: " + caseId));
        }
        JsonNode rawInput = item.input();
        boolean hasState = rawInput.has("state");
        JsonNode stateNode = rawInput.get("state");
        ObjectNode body = ((ObjectNode) rawInput).deepCopy();
        body.remove("state");

        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before = GuideStateSeeder.seed(ds, stateNode, hasState, UnitErrorCode.CAP_IMPACT_SCOPE);
            ObjectNode response = NF.objectNode();
            try {
                ImpactScopeResult result = new UnitRuntimeService(ds).impactScopeFromJson(body, hasState);
                response.set("ok", result.toJson());
            } catch (UnitException ex) {
                UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, ex.errorCode());
                response.put("error", ex.errorCode().name());
            }
            ObjectNode after = GuideStateExporter.read(ds);
            return new CaseBaseline((ObjectNode) rawInput.deepCopy(), response, before, after);
        }
    }

    private record CaseBaseline(
            ObjectNode input,
            ObjectNode response,
            ObjectNode before,
            ObjectNode after
    ) {
    }

    private static CaseBaseline captureBaseline(CaseRunner runner, String caseId, String attachmentKey)
            throws Exception {
        CaseGroupFile.CaseItem item = findCase(caseId);
        CaseRunner.CaseRunResult res = runner.runCase(item);
        assertThat(res.passed()).as("基线用例 " + caseId + " 必须先通过: " + res.failureReason()).isTrue();
        CallContext ctx = runner.registry().newCallContext();
        JsonNode actual = ctx.call(item.capability(), item.input());
        JsonNode states = ctx.attachments().get(attachmentKey);
        assertThat(states).isNotNull();
        return new CaseBaseline(
                (ObjectNode) item.input().deepCopy(),
                (ObjectNode) actual.deepCopy(),
                (ObjectNode) states.get("before").deepCopy(),
                (ObjectNode) states.get("after").deepCopy()
        );
    }

    private static void assertMismatchContains(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after,
            String expectedSubstring
    ) {
        var mismatch = GuideStateExpectation.verify(capability, input, response, before, after);
        assertThat(mismatch).isPresent();
        assertThat(mismatch.get().summary()).contains(expectedSubstring);
    }

    private static CaseGroupFile.CaseItem findCase(String caseId) throws Exception {
        try (InputStream in = GuideStateAndInvariantCounterexampleTest.class
                .getResourceAsStream("/lang/TC-RUN-GUIDE.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            for (CaseGroupFile.CaseItem item : group.cases()) {
                if (caseId.equals(item.id())) {
                    return item;
                }
            }
        }
        throw new IllegalArgumentException("未找到用例: " + caseId);
    }

    private static ObjectNode loadCaseState(String caseId) throws Exception {
        return (ObjectNode) findCase(caseId).input().get("state").deepCopy();
    }

    private static ObjectNode buildValidThreeStatusAnnotationState() throws Exception {
        String rawJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/guide_d/child",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "子项",
                      "sentence": "子名称{cname}。",
                      "fields": [
                        {
                          "identifier": "cname",
                          "name": "子名称",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "子项名称"
                        }
                      ]
                    },
                    {
                      "identifier": "def/guide_d/parent",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "父项",
                      "sentence": "父标题{ptitle}，包含{child}。",
                      "fields": [
                        {
                          "identifier": "ptitle",
                          "name": "父标题",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "父项标题"
                        },
                        {
                          "identifier": "child",
                          "name": "子项",
                          "quantity": "必填",
                          "type": "def/guide_d/child@1",
                          "description": "下属子项"
                        }
                      ]
                    }
                  ],
                  "designs": [],
                  "allocated_ids": ["r01", "r02", "r03", "r04", "r05", "r06"],
                  "executions": [
                    {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/guide_d/parent@1",
                      "status": "执行中"
                    }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "父标题甲，子项待定" },
                    { "execution_id": "r01", "doc": "src/d2", "source": "用户补充", "content": "补充一：子名称初版" },
                    { "execution_id": "r01", "doc": "src/d3", "source": "用户补充", "content": "补充二：维持局部" },
                    { "execution_id": "r01", "doc": "src/d4", "source": "用户补充", "content": "补充三：父标题改为乙且子名称终版" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/guide_d/parent@1",
                      "status": "处理中",
                      "voided": true,
                      "voided_by": "r05",
                      "void_reason": "向上传递重生成作废",
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" }
                      ],
                      "fields": [
                        {
                          "field": "ptitle",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "甲",
                            "source": { "kind": "原文", "materials": ["src/d1/4~4"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "child",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r04",
                            "source": { "kind": "原文", "materials": ["src/d1/6~9"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/guide_d/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "child",
                      "status": "处理中",
                      "voided": true,
                      "voided_by": "r03",
                      "void_reason": "本实例默认重生成",
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" }
                      ],
                      "fields": [
                        { "field": "cname", "status": "待引导" }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/guide_d/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "child",
                      "status": "处理中",
                      "voided": true,
                      "voided_by": "r04",
                      "void_reason": "二次局部重生成",
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" },
                        { "position": "src/d2", "source": "用户补充" }
                      ],
                      "fields": [
                        { "field": "cname", "status": "待引导" }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/guide_d/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "child",
                      "status": "处理中",
                      "voided": true,
                      "voided_by": "r05",
                      "void_reason": "随父重生成一并作废",
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" },
                        { "position": "src/d2", "source": "用户补充" },
                        { "position": "src/d3", "source": "用户补充" }
                      ],
                      "fields": [
                        { "field": "cname", "status": "待引导" }
                      ]
                    },
                    {
                      "instance_id": "r05",
                      "execution_id": "r01",
                      "type": "def/guide_d/parent@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" },
                        { "position": "src/d4", "source": "用户补充" }
                      ],
                      "fields": [
                        {
                          "field": "ptitle",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "乙",
                            "source": { "kind": "用户补充", "materials": ["src/d4/10~10"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "child",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r06",
                            "source": { "kind": "用户补充", "materials": ["src/d4/12~16"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/guide_d/child@1",
                      "parent_instance_id": "r05",
                      "parent_field": "child",
                      "status": "处理中",
                      "voided": false,
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" },
                        { "position": "src/d2", "source": "用户补充" },
                        { "position": "src/d3", "source": "用户补充" },
                        { "position": "src/d4", "source": "用户补充" }
                      ],
                      "fields": [
                        { "field": "cname", "status": "待引导" }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "缺失",
                      "position": "inst/s1[r01]/child[r02]/cname",
                      "found_at": { "kind": "核验", "name": "抽取查找" },
                      "judgment": { "kind": "判断", "conclusion": "未找到", "reason": "缺少子名称" },
                      "steps": [{ "action": "用户补充", "result": "补充一" }],
                      "hand_to": "用户",
                      "outcome": "已解决（用户补充）"
                    },
                    {
                      "problem_id": "p2",
                      "execution_id": "r01",
                      "kind": "不清楚",
                      "position": "inst/s1[r01]/child[r03]/cname",
                      "found_at": { "kind": "核验", "name": "抽取查找" },
                      "judgment": { "kind": "判断", "conclusion": "不清楚", "reason": "表述仍不清楚" },
                      "cause_problem_id": "p1",
                      "steps": [{ "action": "用户补充", "result": "补充二" }],
                      "hand_to": "用户",
                      "outcome": "已解决（用户补充）"
                    },
                    {
                      "problem_id": "p3",
                      "execution_id": "r01",
                      "kind": "矛盾",
                      "position": "inst/s1[r01]/child[r04]/cname",
                      "found_at": { "kind": "核验", "name": "抽取查找" },
                      "judgment": { "kind": "判断", "conclusion": "矛盾", "reason": "与父标题不一致" },
                      "cause_problem_id": "p2",
                      "steps": [{ "action": "用户补充", "result": "补充三" }],
                      "hand_to": "用户",
                      "outcome": "已解决（用户补充）"
                    },
                    {
                      "problem_id": "p4",
                      "execution_id": "r01",
                      "kind": "缺失",
                      "position": "inst/s1[r05]/child[r06]/cname",
                      "found_at": { "kind": "核验", "name": "抽取查找" },
                      "judgment": { "kind": "判断", "conclusion": "未找到", "reason": "待继续提取" },
                      "hand_to": "用户"
                    }
                  ],
                  "unassigned": [],
                  "annotations": [
                    {
                      "annotation_id": "a1",
                      "annotation_no": 1,
                      "execution_id": "r01",
                      "asking_instance_id": "r02",
                      "asking_position": "inst/s1[r01]/child[r02]",
                      "asking_field": "cname",
                      "problem_id": "p1",
                      "material_doc": "src/d2",
                      "question_text": "请提供子项名称。",
                      "impact_status": "DEFAULT_LOCAL",
                      "regen_start_instance_id": "r02",
                      "new_start_instance_id": "r03"
                    },
                    {
                      "annotation_id": "a2",
                      "annotation_no": 2,
                      "execution_id": "r01",
                      "asking_instance_id": "r03",
                      "asking_position": "inst/s1[r01]/child[r03]",
                      "asking_field": "cname",
                      "problem_id": "p2",
                      "material_doc": "src/d3",
                      "question_text": "请进一步澄清子项名称。",
                      "impact_status": "NO_PROPAGATE",
                      "impact_reason": "回答仅涉及当前子项名称，不影响父标题",
                      "regen_start_instance_id": "r03",
                      "new_start_instance_id": "r04"
                    },
                    {
                      "annotation_id": "a3",
                      "annotation_no": 3,
                      "execution_id": "r01",
                      "asking_instance_id": "r04",
                      "asking_position": "inst/s1[r01]/child[r04]",
                      "asking_field": "cname",
                      "problem_id": "p3",
                      "material_doc": "src/d4",
                      "question_text": "请确认子项名称及关联的父标题。",
                      "impact_status": "PROPAGATED",
                      "target_instance_id": "r01",
                      "target_position": "inst/s1[r01]",
                      "evidence_positions": ["src/d4/5~9", "src/d4/10~16"],
                      "impact_reason": "用户回答同时修正了父标题甲为乙，需从父实例重新生成",
                      "regen_start_instance_id": "r01",
                      "new_start_instance_id": "r05"
                    }
                  ],
                  "model_instances": [],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """;
        return (ObjectNode) MAPPER.readTree(rawJson);
    }
}
