package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.AiRuntimeService.ResolvedModelProvider;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptEngine;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxDatabaseProvider;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.RunRuntimeService.Stage5LockedGuard;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.GuideQuestionResult;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 6.3（子目标 3/4）H2 下影响范围判定与从终点向下重新生成（{@code run.answer_with_impact}）全量封板用例与内核专项测试：
 * <ol>
 *   <li>通过同源 {@link CaseRunner#createDefault()} 运行 {@code TC-RUN-IMPACT.json} 全量 77 条封板用例
 *       （10 条 {@code ai.call} + 2 条 {@code ai.call_sequence} + 3 条 {@code unit.composite_field}
 *       + 3 条 {@code unit.list_field} + 28 条 {@code unit.impact_scope} + 31 条 {@code run.answer_with_impact}），
 *       逐条核对通过、后状态 11 项强不变量无违例且响应与 {@code expect} 的 {@link CanonicalJsonPrinter} 规范键序逐字节一致；</li>
 *   <li>核验顶层非对象 JSON 输入在 {@code unit.impact_scope} 与 {@code run.answer_with_impact} 上报
 *       {@code FORMAT_STRUCTURE_INVALID} 且不清空非空第 D 级沙盒库；</li>
 *   <li>核验编程式入口（{@link RunRuntimeService#answerWithImpact}、{@link RunRuntimeService#answerWithImpactWithBackend}）
 *       与单连接三阶段门卫入口（{@link RunRuntimeService#executeAnswerWithImpactStage5WithGuard}）门卫抢占及
 *       {@code NO_PROPAGATE} / {@code PROPAGATED} 闭环；</li>
 *   <li>核验 {@code COMPLETED} 传递终点祖先回退 {@code PROCESSING} 并入补充素材、四层树上浮至中间层祖先时根实例原位换绑零作废、
 *       多段 {@code quotes} 防全子树广播串味（无关兄弟 100% 命中 {@code ai_cache}）、以及被作废子树多条未结用户问题按结构槽位结算；</li>
 *   <li>核验 {@code "影响范围判定"} 调用期失败与重生成中途调用期失败均不写脏 {@code run_annotation}，
 *       且重生成中途失败后可通过 {@code run.resume} 命中 {@code ai_cache} 增量续跑完结。</li>
 * </ol>
 */
class ImpactRuntimeTest {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    // =========================================================================
    // 1. TC-RUN-IMPACT.json 全量 77 条封板用例逐字节规范键序与后状态 11 项强不变量回归
    // =========================================================================

    @Test
    void tcRunImpactAll77CasesPassAndMatchCanonicalJsonKeyOrderByteForByte() throws Exception {
        CaseGroupFile group;
        try (InputStream in = ImpactRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-IMPACT");
        assertThat(group.cases()).hasSize(77);

        CaseRunner runner = CaseRunner.createDefault();
        Map<String, Integer> byCap = new HashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " (" + item.capability() + ") 失败: " + result.failureReason()
                            + "\n期望:\n" + result.expectedDisplay()
                            + "\n实际:\n" + result.actualDisplay())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 规范键序 JSON 须与 expect 逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(byCap)
                .hasSize(6)
                .containsEntry(AiCapabilities.CALL, 10)
                .containsEntry(AiCapabilities.CALL_SEQUENCE, 2)
                .containsEntry(UnitCapabilities.COMPOSITE_FIELD, 3)
                .containsEntry(UnitCapabilities.LIST_FIELD, 3)
                .containsEntry(UnitCapabilities.IMPACT_SCOPE, 28)
                .containsEntry(RunCapabilities.ANSWER_WITH_IMPACT, 31);
    }

    // =========================================================================
    // 2. 顶层非对象 JSON 输入报 FORMAT_STRUCTURE_INVALID 且保护已有第 D 级状态不丢失
    // =========================================================================

    @Test
    void topLevelNonObjectInputsReturnFormatStructureInvalidWithoutTouchingPreseededLevelDState() throws Exception {
        ObjectNode baseState = loadCaseState("TC-RUN-IMPACT-025");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, baseState, true, RunCapabilities.ANSWER_WITH_IMPACT);
            ObjectNode before = GuideStateExporter.read(ds);
            assertThat(before.path("executions")).isNotEmpty();
            assertThat(before.path("problems")).isNotEmpty();

            SandboxDatabaseProvider unseededReuseProvider = seedBuiltins -> new SandboxSession() {
                @Override
                public DataSource dataSource() {
                    return ds;
                }

                @Override
                public void close() {
                    // 复用同一沙盒库验证非对象输入不触发预置清库
                }
            };

            CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
            UnitCapabilities.registerAll(builder, unseededReuseProvider);
            RunCapabilities.registerAll(builder, unseededReuseProvider);
            CapabilityRegistry reg = builder.build();

            List<JsonNode> nonObjectPayloads = List.of(
                    NF.nullNode(),
                    NF.arrayNode(),
                    NF.textNode("str"),
                    NF.numberNode(123),
                    NF.booleanNode(true)
            );
            List<String> caps = List.of(
                    UnitCapabilities.IMPACT_SCOPE,
                    RunCapabilities.ANSWER_WITH_IMPACT
            );
            for (String cap : caps) {
                for (JsonNode raw : nonObjectPayloads) {
                    CallContext ctx = reg.newCallContext();
                    JsonNode resp = reg.getRequired(cap).handler().execute(raw, ctx);
                    assertThat(resp).isEqualTo(NF.objectNode().put("error", "FORMAT_STRUCTURE_INVALID"));

                    ObjectNode after = GuideStateExporter.read(ds);
                    assertThat(after).isEqualTo(before);
                    assertThat(GuideStateExpectation.verify(cap, null, resp, before, after)).isEmpty();
                }
            }
        }
    }

    // =========================================================================
    // 3. 编程式入口与单连接三阶段门卫入口 executeAnswerWithImpactStage5WithGuard 闭环核验
    // =========================================================================

    @Test
    void programmaticAndGuardedSingleTransactionEntryPointsEnforceGuardsAndCompleteNoPropagateAndPropagatedLoops()
            throws Exception {
        ObjectNode case25Input = loadCaseInput("TC-RUN-IMPACT-025");
        String q25 = case25Input.get("question_text").textValue();
        String a25 = case25Input.get("answer_text").textValue();
        FakeAiScript script25 = FakeAiScriptValidator.validate(case25Input.get("fake_ai"));

        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before = GuideStateSeeder.seed(
                    ds, case25Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT
            );
            RunRuntimeService runService = new RunRuntimeService(ds);

            // 3.1 编程式第 2 层入参守卫：未指定 problem_id 时禁止单传 asking_field、fakeAiScript/backend 判空等
            assertThatThrownBy(() -> runService.answerWithImpactWithBackend(
                    "r01", null, null, q25, a25, null, null, null
            )).isInstanceOf(NullPointerException.class);
            assertRunError(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    () -> runService.answerWithImpact("r01", null, "is_member", q25, a25, null, null, script25)
            );
            assertRunError(
                    RunErrorCode.FAKE_AI_SCRIPT_INVALID,
                    () -> runService.answerWithImpact("r01", "p1", "is_member", q25, a25, null, null, null)
            );

            // 3.2 三阶段门卫抢占：① expected_current 失配 -> ② verifyPlanSupported 拒绝 -> ③ resolveModelProvider 拒绝，均零残留回滚
            Stage5LockedGuard rejectExpectedCurrentGuard = new Stage5LockedGuard() {
                @Override
                public void verifyExpectedCurrent(LinkRuntimeService.ExecutionMetadataRow lockedMeta) {
                    throw new RunException(RunErrorCode.EXECUTION_STATE_INVALID, "模拟 expected_current 失配拦截");
                }

                @Override
                public void verifyPlanSupported(
                        LinkRuntimeService.StoredPlanSnapshotRow storedPlan,
                        PlanSnapshotIndex planIndex
                ) {
                    throw new AssertionError("不应进入 verifyPlanSupported");
                }

                @Override
                public ResolvedModelProvider resolveModelProvider(Connection conn) {
                    throw new AssertionError("不应进入 resolveModelProvider");
                }
            };
            assertRunError(
                    RunErrorCode.EXECUTION_STATE_INVALID,
                    () -> runService.executeAnswerWithImpactStage5WithGuard(
                            "r01", null, null, q25, a25, "v1",
                            rejectExpectedCurrentGuard,
                            new FakeAiScriptEngine(script25),
                            (conn, execRowId, res) -> res
                    )
            );

            Stage5LockedGuard rejectPlanGuard = new Stage5LockedGuard() {
                @Override
                public void verifyExpectedCurrent(LinkRuntimeService.ExecutionMetadataRow lockedMeta) {
                    assertThat(lockedMeta.record().status()).isEqualTo(ExecutionStatus.RUNNING);
                }

                @Override
                public void verifyPlanSupported(
                        LinkRuntimeService.StoredPlanSnapshotRow storedPlan,
                        PlanSnapshotIndex planIndex
                ) {
                    throw new RunException(RunErrorCode.EXECUTION_STATE_INVALID, "模拟动态类型计划不支持拦截");
                }

                @Override
                public ResolvedModelProvider resolveModelProvider(Connection conn) {
                    throw new AssertionError("不应进入 resolveModelProvider");
                }
            };
            assertRunError(
                    RunErrorCode.EXECUTION_STATE_INVALID,
                    () -> runService.executeAnswerWithImpactStage5WithGuard(
                            "r01", null, null, q25, a25, "v1",
                            rejectPlanGuard,
                            new FakeAiScriptEngine(script25),
                            (conn, execRowId, res) -> res
                    )
            );

            Stage5LockedGuard rejectModelGuard = new Stage5LockedGuard() {
                @Override
                public void verifyExpectedCurrent(LinkRuntimeService.ExecutionMetadataRow lockedMeta) {
                }

                @Override
                public void verifyPlanSupported(
                        LinkRuntimeService.StoredPlanSnapshotRow storedPlan,
                        PlanSnapshotIndex planIndex
                ) {
                }

                @Override
                public ResolvedModelProvider resolveModelProvider(Connection conn) {
                    throw new RunException(RunErrorCode.MODEL_INSTANCE_DISABLED, "模拟模型通道停用拦截");
                }
            };
            assertRunError(
                    RunErrorCode.MODEL_INSTANCE_DISABLED,
                    () -> runService.executeAnswerWithImpactStage5WithGuard(
                            "r01", "p1", "is_member", q25, a25, "v1",
                            rejectModelGuard,
                            new FakeAiScriptEngine(script25),
                            (conn, execRowId, res) -> res
                    )
            );
            assertThat(GuideStateExporter.read(ds))
                    .as("三阶段门卫拦截后库表必须零改动")
                    .isEqualTo(before);

            // 3.3 门卫通过执行 NO_PROPAGATE 局部重建完结（父 r01 与兄弟 r02 零作废，仅重建 r03 -> r04）
            Stage5LockedGuard passGuard = passGuardForFakeDefault();
            AnswerRunResult noPropRes = runService.executeAnswerWithImpactStage5WithGuard(
                    "r01",
                    null,
                    null,
                    q25,
                    a25,
                    "v1",
                    passGuard,
                    new FakeAiScriptEngine(script25),
                    (conn, execRowId, res) -> res
            );
            assertThat(noPropRes.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(noPropRes.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(noPropRes.rootInstanceId()).isEqualTo("r01");
            assertThat(noPropRes.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.NO_PROPAGATE);
            assertThat(noPropRes.annotation().regenStartInstanceId()).isEqualTo("r03");
            assertThat(noPropRes.annotation().newStartInstanceId()).isEqualTo("r04");
            assertThat(findInstance(noPropRes.instances(), "r01").voided()).isFalse();
            assertThat(findInstance(noPropRes.instances(), "r02").voided()).isFalse();
            assertThat(findInstance(noPropRes.instances(), "r03").voided()).isTrue();
            assertThat(findInstance(noPropRes.instances(), "r04").voided()).isFalse();

            ObjectNode afterNoProp = GuideStateExporter.read(ds);
            ObjectNode okNoProp = NF.objectNode();
            okNoProp.set("ok", GuideStateExporter.toAnswerRunResultJson(noPropRes));
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("question_text", q25)
                            .put("answer_text", a25),
                    okNoProp,
                    before,
                    afterNoProp
            )).isEmpty();
        }

        // 3.4 门卫通过执行 PROPAGATED 上浮根实例重建完结（TC-RUN-IMPACT-026，原两条未结问题 p1/p2 一并解决）
        ObjectNode case26Input = loadCaseInput("TC-RUN-IMPACT-026");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before26 = GuideStateSeeder.seed(
                    ds, case26Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT
            );
            RunRuntimeService runService = new RunRuntimeService(ds);
            FakeAiScript script26 = FakeAiScriptValidator.validate(case26Input.get("fake_ai"));

            AnswerRunResult propRes = runService.executeAnswerWithImpactStage5WithGuard(
                    "r01",
                    null,
                    null,
                    case26Input.get("question_text").textValue(),
                    case26Input.get("answer_text").textValue(),
                    "v1",
                    passGuardForFakeDefault(),
                    new FakeAiScriptEngine(script26),
                    (conn, execRowId, res) -> res
            );
            assertThat(propRes.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(propRes.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(propRes.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.PROPAGATED);
            assertThat(propRes.annotation().targetInstanceId()).isEqualTo("r01");
            assertThat(propRes.annotation().regenStartInstanceId()).isEqualTo("r01");
            assertThat(propRes.annotation().newStartInstanceId()).isEqualTo("r03");

            ObjectNode after26 = GuideStateExporter.read(ds);
            ObjectNode ok26 = NF.objectNode();
            ok26.set("ok", GuideStateExporter.toAnswerRunResultJson(propRes));
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("question_text", case26Input.get("question_text").textValue())
                            .put("answer_text", case26Input.get("answer_text").textValue()),
                    ok26,
                    before26,
                    after26
            )).isEmpty();
        }
    }

    // =========================================================================
    // 4. COMPLETED 传递终点祖先回退 PROCESSING 并入补充素材 + 四层树中间层祖先上浮根实例原位换绑零作废
    // =========================================================================

    @Test
    void completedTargetAncestorReopensToProcessingAndFourLayerTreeIntermediateTargetKeepsRootUnvoided()
            throws Exception {
        // 4.1 COMPLETED 传递终点祖先回退 PROCESSING 并将补充文档 src/d2 并入终点素材列表（基于 TC-RUN-IMPACT-028，r01 自身无未结问题）
        ObjectNode case28ForReopen = loadCaseInput("TC-RUN-IMPACT-028");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, case28ForReopen.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT);
            // 将全字段已确认的传递终点祖先 r01 物理置为 COMPLETED，验证上浮时先 reopenCompletedInstanceToProcessingOnConnection 再追加 src/d2
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE run_instance SET status = 'COMPLETED', completed_at = CURRENT_TIMESTAMP WHERE ident = 'r01'"
                 )) {
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            ObjectNode before = GuideStateExporter.read(ds);
            assertThat(before.withArray("instances").get(0).path("status").textValue()).isEqualTo("已完成");

            RunRuntimeService runService = new RunRuntimeService(ds);
            FakeAiScript script28 = FakeAiScriptValidator.validate(case28ForReopen.get("fake_ai"));
            AnswerRunResult resReopen = runService.answerWithImpact(
                    "r01",
                    null,
                    null,
                    case28ForReopen.get("question_text").textValue(),
                    case28ForReopen.get("answer_text").textValue(),
                    null,
                    null,
                    script28
            );

            assertThat(resReopen.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(resReopen.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(resReopen.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.PROPAGATED);
            assertThat(resReopen.annotation().targetInstanceId()).isEqualTo("r01");
            assertThat(resReopen.annotation().regenStartInstanceId()).isEqualTo("r01");
            assertThat(resReopen.annotation().newStartInstanceId()).isEqualTo("r04");

            InstanceSnapshot oldRootR01 = findInstance(resReopen.instances(), "r01");
            assertThat(oldRootR01.voided()).isTrue();
            assertThat(oldRootR01.status())
                    .as("已 COMPLETED 的终点祖先 r01 在追加素材与作废前须先回退为 PROCESSING")
                    .isEqualTo(InstanceStatus.PROCESSING);
            assertThat(oldRootR01.voidReason()).isEqualTo("影响范围判定向上传递触发终点祖先重新生成");
            assertThat(oldRootR01.materials())
                    .contains(new InstanceMaterialEntry("src/d2", InstanceMaterialSource.USER_SUPPLEMENT));

            InstanceSnapshot newRootR04 = findInstance(resReopen.instances(), "r04");
            assertThat(newRootR04.voided()).isFalse();
            assertThat(newRootR04.status()).isEqualTo(InstanceStatus.COMPLETED);
            assertThat(newRootR04.materials())
                    .contains(new InstanceMaterialEntry("src/d2", InstanceMaterialSource.USER_SUPPLEMENT));

            ObjectNode afterReopen = GuideStateExporter.read(ds);
            ObjectNode okReopen = NF.objectNode();
            okReopen.set("ok", GuideStateExporter.toAnswerRunResultJson(resReopen));
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("question_text", case28ForReopen.get("question_text").textValue())
                            .put("answer_text", case28ForReopen.get("answer_text").textValue()),
                    okReopen,
                    before,
                    afterReopen
            )).isEmpty();
        }

        // 4.2 四层树（portfolio -> project -> milestone -> task）上浮至中间层 project（r02）时，根 portfolio（r01）原位换绑零作废
        ObjectNode case27Input = loadCaseInput("TC-RUN-IMPACT-027");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, case27Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT);
            RunRuntimeService runService = new RunRuntimeService(ds);
            FakeAiScript script27 = FakeAiScriptValidator.validate(case27Input.get("fake_ai"));

            AnswerRunResult res27 = runService.answerWithImpact(
                    "r01",
                    null,
                    null,
                    case27Input.get("question_text").textValue(),
                    case27Input.get("answer_text").textValue(),
                    null,
                    null,
                    script27
            );

            assertThat(res27.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(res27.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(res27.rootInstanceId()).isEqualTo("r01");
            assertThat(res27.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.PROPAGATED);
            assertThat(res27.annotation().askingInstanceId()).isEqualTo("r06");
            assertThat(res27.annotation().targetInstanceId()).isEqualTo("r02");
            assertThat(res27.annotation().regenStartInstanceId()).isEqualTo("r02");
            assertThat(res27.annotation().newStartInstanceId()).isEqualTo("r07");

            InstanceSnapshot rootPortfolio = findInstance(res27.instances(), "r01");
            assertThat(rootPortfolio.voided())
                    .as("上浮终点为中间层 project(r02) 时，顶层根实例 portfolio(r01) 必须零作废")
                    .isFalse();
            assertThat(rootPortfolio.status()).isEqualTo(InstanceStatus.COMPLETED);
            FieldStateSnapshot projectsField = rootPortfolio.fields().stream()
                    .filter(f -> "projects".equals(f.field()))
                    .findFirst()
                    .orElseThrow();
            assertThat(projectsField.items()).hasSize(1);
            assertThat(projectsField.items().get(0).childInstanceId())
                    .as("根实例 portfolio#projects 槽位须原位换绑至新生成的 project(r07)")
                    .isEqualTo("r07");

            for (String voidedSubtreeId : List.of("r02", "r03", "r04", "r05", "r06")) {
                assertThat(findInstance(res27.instances(), voidedSubtreeId).voided()).isTrue();
            }
            for (String activeSubtreeId : List.of("r07", "r08", "r09", "r10", "r11")) {
                InstanceSnapshot activeNode = findInstance(res27.instances(), activeSubtreeId);
                assertThat(activeNode.voided()).isFalse();
                assertThat(activeNode.status()).isEqualTo(InstanceStatus.COMPLETED);
            }
        }
    }

    // =========================================================================
    // 5. 多段 quotes 防全子树广播串味（无关兄弟 100% 命中 ai_cache）+ 被作废子树多条未结问题按结构槽位结算
    // =========================================================================

    @Test
    void multiQuotesPreventSiblingContaminationWithFullAiCacheReuseAndSettleVoidedSubtreeProblemsBySlot()
            throws Exception {
        // 5.1 多段 quotes 防全子树广播串味：张三子实例仅收到原 src/d1 单段切片，全程 0 次后端调用（100% 命中 ai_cache）
        ObjectNode case28Input = loadCaseInput("TC-RUN-IMPACT-028");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, case28Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT);
            RunRuntimeService runService = new RunRuntimeService(ds);

            FakeAiScript script28 = FakeAiScriptValidator.validate(case28Input.get("fake_ai"));
            FakeAiScriptEngine delegateEngine = new FakeAiScriptEngine(script28);
            List<String> invokedPrompts = new ArrayList<>();

            AnswerRunResult res28 = runService.answerWithImpactWithBackend(
                    "r01",
                    null,
                    null,
                    case28Input.get("question_text").textValue(),
                    case28Input.get("answer_text").textValue(),
                    null,
                    null,
                    call -> {
                        invokedPrompts.add(call.promptText());
                        // 张三子实例的材料只含 ["成员1：张三，30岁，生于1996-03-01，会员：是"]，若出现其专属单实例提示词走后端则立即断言失败
                        assertThat(call.promptText())
                                .as("无关兄弟张三的字段提取、类型校验与还原检查必须 100% 命中 ai_cache，不得触发后端调用")
                                .doesNotContain("\"materials\":[\"成员1：张三，30岁，生于1996-03-01，会员：是\"]");
                        return delegateEngine.invoke(call);
                    }
            );

            assertThat(invokedPrompts).hasSize(22);
            assertThat(res28.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(res28.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);

            // 新张三 r05 仅携带 src/d1 单段切片；新王五 r06 携带 src/d1 + src/d2 两段切片
            InstanceSnapshot zhangSanNew = findInstance(res28.instances(), "r05");
            InstanceSnapshot wangWuNew = findInstance(res28.instances(), "r06");
            assertThat(zhangSanNew.materials()).hasSize(1);
            assertThat(zhangSanNew.materials().get(0).position()).startsWith("src/d1/");
            assertThat(wangWuNew.materials()).hasSize(2);
            assertThat(wangWuNew.materials().get(0).position()).startsWith("src/d1/");
            assertThat(wangWuNew.materials().get(1).position()).startsWith("src/d2/");

            ObjectNode after28 = GuideStateExporter.read(ds);
            long cacheHitLogs = 0;
            for (JsonNode log : after28.withArray("ai_call_logs")) {
                if (log.path("cache_hit").booleanValue()) {
                    cacheHitLogs++;
                }
            }
            assertThat(cacheHitLogs).isEqualTo(10);
        }

        // 5.2 被作废子树多条未结用户问题按结构槽位结算（p1 顺带解决，p2 同槽位新问题 p3 通过 cause_problem_id="p2" 接替）
        ObjectNode case30Input = loadCaseInput("TC-RUN-IMPACT-030");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, case30Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT);
            RunRuntimeService runService = new RunRuntimeService(ds);
            UnitRuntimeService unitService = new UnitRuntimeService(ds);
            FakeAiScript script30 = FakeAiScriptValidator.validate(case30Input.get("fake_ai"));

            AnswerRunResult res30 = runService.answerWithImpact(
                    "r01",
                    "p2",
                    null,
                    case30Input.get("question_text").textValue(),
                    case30Input.get("answer_text").textValue(),
                    null,
                    null,
                    script30
            );

            assertThat(res30.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
            assertThat(res30.execution().outcome()).isNull();
            assertThat(res30.problems()).hasSize(3);

            ProblemSnapshot p1 = findProblem(res30.problems(), "p1");
            ProblemSnapshot p2 = findProblem(res30.problems(), "p2");
            ProblemSnapshot p3 = findProblem(res30.problems(), "p3");
            assertThat(p1.outcome()).isNotNull();
            assertThat(p1.outcome().label()).isEqualTo("已解决（用户补充）");
            assertThat(p2.outcome()).isNull();
            assertThat(p3.outcome()).isNull();
            assertThat(p3.causeProblemId()).isEqualTo("p2");
            assertThat(p3.position()).isEqualTo("inst/s1[r04]/members[r06]/is_member");

            // 后续调用 unit.guide_question 自动聚焦接替后的活跃待引导问题 p3，并沿 cause_problem_id 链串联历史注解
            GuideQuestionResult nextGuide = unitService.guideQuestion(
                    "r01",
                    null,
                    null,
                    null,
                    call -> {
                        assertThat(call.promptText()).contains("请问第二位成员（工号02）的姓名是什么？");
                        return new BackendReply.ReplyText("""
                                {
                                  "question": "请问杜甫的会员资格复核结果是否为会员？",
                                  "options": ["是", "否"]
                                }
                                """);
                    }
            );
            assertThat(nextGuide.problemId()).isEqualTo("p3");
            assertThat(nextGuide.askingInstanceId()).isEqualTo("r06");
            assertThat(nextGuide.askingField()).isEqualTo("is_member");
            assertThat(nextGuide.askedQuestions())
                    .containsExactly(case30Input.get("question_text").textValue());
        }
    }

    // =========================================================================
    // 6. "影响范围判定" 调用期失败与重生成中途调用期失败均零脏 run_annotation，且可通过 run.resume 命中 ai_cache 续跑完结
    // =========================================================================

    @Test
    void impactScopeAndMidRegenerationInvocationFailuresLeaveZeroDirtyAnnotationsAndResumeViaAiCacheToCompletion()
            throws Exception {
        ObjectNode case28Input = loadCaseInput("TC-RUN-IMPACT-028");
        String qText = case28Input.get("question_text").textValue();
        String aText = case28Input.get("answer_text").textValue();

        // 6.1 "影响范围判定" 调用期失败：提交补充文档 src/d2、提问实例素材追加与 FAILED 日志，run_annotation 零新增且旧树零作废
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before = GuideStateSeeder.seed(
                    ds, case28Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT
            );
            RunRuntimeService runService = new RunRuntimeService(ds);

            assertRunError(
                    RunErrorCode.AI_INVOCATION_FAILED,
                    () -> runService.answerWithImpactWithBackend(
                            "r01",
                            null,
                            null,
                            qText,
                            aText,
                            null,
                            null,
                            call -> {
                                assertThat(call.promptText()).startsWith("[baton-prompt/v1] 影响范围判定");
                                return new BackendReply.InvocationFailure("模拟影响范围判定模型网关超时");
                            }
                    )
            );

            ObjectNode afterImpactFail = GuideStateExporter.read(ds);
            assertThat(afterImpactFail.path("annotations"))
                    .as("影响范围判定调用期失败严禁写入半成品 run_annotation")
                    .isEmpty();
            assertThat(afterImpactFail.path("material_docs")).hasSize(before.path("material_docs").size() + 1);
            assertThat(afterImpactFail.path("instances")).hasSize(before.path("instances").size());
            for (JsonNode inst : afterImpactFail.withArray("instances")) {
                assertThat(inst.path("voided").booleanValue()).isFalse();
            }
            JsonNode lastLog = afterImpactFail.withArray("ai_call_logs")
                    .get(afterImpactFail.withArray("ai_call_logs").size() - 1);
            assertThat(lastLog.path("status").textValue()).isEqualTo("FAILED");
            assertThat(lastLog.path("error_message").textValue()).isEqualTo("模拟影响范围判定模型网关超时");
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("question_text", qText)
                            .put("answer_text", aText),
                    NF.objectNode().put("error", "AI_INVOCATION_FAILED"),
                    before,
                    afterImpactFail
            )).isEmpty();
        }

        // 6.2 重生成中途调用期失败：已完成步骤与新子树进度已落库且无脏 run_annotation，随后 run.resume 命中 ai_cache 增量续跑完结
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before = GuideStateSeeder.seed(
                    ds, case28Input.get("state"), true, RunCapabilities.ANSWER_WITH_IMPACT
            );
            int initialCacheCount = before.path("ai_cache").size();
            RunRuntimeService runService = new RunRuntimeService(ds);

            FakeAiScript fullScript28 = FakeAiScriptValidator.validate(case28Input.get("fake_ai"));
            // 共享同一个单次消费槽位引擎（共 22 个单次步骤）：前 9 次在 answerWithImpact 中消费并落入 ai_cache，剩余 13 次在 resume 中消费
            FakeAiScriptEngine sharedSingleUseEngine = new FakeAiScriptEngine(fullScript28);
            AtomicInteger backendCallSeq = new AtomicInteger();

            // 前 9 次后端调用（第 1 次影响范围判定 + 第 2..9 次上浮重建提取）正常成功写缓存，第 10 次注入网关异常中断（不消费第 10 个脚本槽位）
            assertRunError(
                    RunErrorCode.AI_INVOCATION_FAILED,
                    () -> runService.answerWithImpactWithBackend(
                            "r01",
                            null,
                            null,
                            qText,
                            aText,
                            null,
                            null,
                            call -> {
                                int n = backendCallSeq.incrementAndGet();
                                if (n == 10) {
                                    return new BackendReply.InvocationFailure("模拟重生成中途第 10 次后端调用失败");
                                }
                                return sharedSingleUseEngine.invoke(call);
                            }
                    )
            );
            assertThat(backendCallSeq.get()).isEqualTo(10);

            ObjectNode afterMidFail = GuideStateExporter.read(ds);
            assertThat(afterMidFail.path("annotations"))
                    .as("重生成中途调用期失败绝不得写入半成品 run_annotation")
                    .isEmpty();
            assertThat(afterMidFail.path("ai_cache"))
                    .as("前 9 次成功后端调用必须已持久化进 ai_cache")
                    .hasSize(initialCacheCount + 9);
            assertThat(afterMidFail.withArray("executions").get(0).path("status").textValue())
                    .isEqualTo("执行中");
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_ANSWER_WITH_IMPACT,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("question_text", qText)
                            .put("answer_text", aText),
                    NF.objectNode().put("error", "AI_INVOCATION_FAILED"),
                    before,
                    afterMidFail
            )).isEmpty();

            // 将仅剩 13 个未消费单次步骤的 sharedSingleUseEngine 交给 run.resume：所有前序已完成调用必须 100% 命中 ai_cache
            AtomicInteger resumeBackendCalls = new AtomicInteger();
            RunExecuteResult resumed = runService.resumeWithBackend(
                    "r01",
                    null,
                    null,
                    call -> {
                        resumeBackendCalls.incrementAndGet();
                        return sharedSingleUseEngine.invoke(call);
                    }
            );

            assertThat(resumeBackendCalls.get())
                    .as("run.resume 仅需执行剩余 13 步后端调用，前序已完成步骤全部命中 ai_cache")
                    .isEqualTo(13);
            assertThat(resumed.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(resumed.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(resumed.rootInstanceId()).isEqualTo("r04");
            assertThat(resumed.renderedRoot())
                    .isEqualTo(loadCaseExpectOk("TC-RUN-IMPACT-028").get("rendered_root").textValue());

            ProblemSnapshot settledP1 = findProblem(resumed.problems(), "p1");
            assertThat(settledP1.outcome()).isNotNull();
            assertThat(settledP1.outcome().label()).isEqualTo("已解决（用户补充）");

            ObjectNode afterResume = GuideStateExporter.read(ds);
            assertThat(afterResume.path("annotations")).isEmpty();
        }
    }

    // =========================================================================
    // 辅助方法
    // =========================================================================

    private static Stage5LockedGuard passGuardForFakeDefault() {
        return new Stage5LockedGuard() {
            @Override
            public void verifyExpectedCurrent(LinkRuntimeService.ExecutionMetadataRow lockedMeta) {
                assertThat(lockedMeta.record().status()).isEqualTo(ExecutionStatus.RUNNING);
            }

            @Override
            public void verifyPlanSupported(
                    LinkRuntimeService.StoredPlanSnapshotRow storedPlan,
                    PlanSnapshotIndex planIndex
            ) {
                assertThat(planIndex.entryType()).isNotBlank();
            }

            @Override
            public ResolvedModelProvider resolveModelProvider(Connection conn) throws SQLException {
                return AiRuntimeService.checkModelEnabledOnConnection(conn, "fake-default");
            }
        };
    }

    private static InstanceSnapshot findInstance(List<InstanceSnapshot> instances, String instanceId) {
        return instances.stream()
                .filter(i -> instanceId.equals(i.instanceId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到实例: " + instanceId));
    }

    private static ProblemSnapshot findProblem(List<ProblemSnapshot> problems, String problemId) {
        return problems.stream()
                .filter(p -> problemId.equals(p.problemId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到问题: " + problemId));
    }

    private static void assertRunError(RunErrorCode expected, Runnable runnable) {
        assertThatThrownBy(runnable::run)
                .isInstanceOf(RunException.class)
                .satisfies(ex -> assertThat(((RunException) ex).errorCode()).isEqualTo(expected));
    }

    private static CaseGroupFile.CaseItem findCaseItem(String caseId) throws Exception {
        try (InputStream in = ImpactRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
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

    private static ObjectNode loadCaseInput(String caseId) throws Exception {
        return (ObjectNode) findCaseItem(caseId).input().deepCopy();
    }

    private static ObjectNode loadCaseState(String caseId) throws Exception {
        return (ObjectNode) loadCaseInput(caseId).get("state").deepCopy();
    }

    private static ObjectNode loadCaseExpectOk(String caseId) throws Exception {
        return (ObjectNode) findCaseItem(caseId).expect().get("ok").deepCopy();
    }
}
