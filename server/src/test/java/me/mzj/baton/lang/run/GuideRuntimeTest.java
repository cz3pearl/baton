package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import me.mzj.baton.lang.link.ExecutionOutcome;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.RunRuntimeService.Stage5LockedGuard;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.GuideQuestionResult;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 6.2（子目标 2/4）H2 下引导与回答全量封板用例与内核编程式接口回归核验（获批方案第四章第 4 层）：
 * <ol>
 *   <li>通过同源 {@link CaseRunner#createDefault()} 运行 {@code TC-RUN-GUIDE.json} 全量 93 条用例
 *       （6 条 {@code ai.call} + 1 条 {@code ai.call_sequence} + 26 条 {@code unit.guide_question}
 *       + 32 条 {@code run.answer_local} + 28 条 {@code run.mark_missing_temp}），逐条核对通过、后状态 11 项强不变量
 *       无任何违例且响应与 {@code expect} 的 {@link CanonicalJsonPrinter} 规范键序逐字节一致；</li>
 *   <li>核验顶层非对象 JSON 输入（{@code null}、数组、字符串、数值、布尔）在三个新能力上均报第 1 层
 *       {@code FORMAT_STRUCTURE_INVALID} 且不清空非空第 D 级沙盒库；</li>
 *   <li>核验编程式入口（{@link UnitRuntimeService#guideQuestion}、{@link RunRuntimeService#answerLocalWithBackend}、
 *       {@link RunRuntimeService#markMissingTempWithBackend}）以及供业务 HTTP 层复用的单连接三阶段门卫入口
 *       （{@link RunRuntimeService#executeGuideQuestionStage5WithGuard}、
 *       {@link RunRuntimeService#executeAnswerLocalStage5WithGuard}、
 *       {@link RunRuntimeService#executeMarkMissingTempStage5WithGuard}）端到端闭环与门卫优先级。</li>
 * </ol>
 */
class GuideRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    // =========================================================================
    // 1. TC-RUN-GUIDE.json 全量 93 条封板用例逐字节规范键序与后状态 11 项强不变量回归
    // =========================================================================

    @Test
    void tcRunGuideAll93CasesPassAndMatchCanonicalJsonKeyOrderByteForByte() throws Exception {
        CaseGroupFile group;
        try (InputStream in = GuideRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-GUIDE.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-GUIDE");
        assertThat(group.cases()).hasSize(93);

        CaseRunner runner = CaseRunner.createDefault();
        Map<String, Integer> byCap = new HashMap<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            byCap.merge(item.capability(), 1, Integer::sum);
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " (" + item.capability() + ") 失败: " + result.failureReason())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 规范键序 JSON 须与 expect 逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(byCap)
                .containsEntry(AiCapabilities.CALL, 6)
                .containsEntry(AiCapabilities.CALL_SEQUENCE, 1)
                .containsEntry(UnitCapabilities.GUIDE_QUESTION, 26)
                .containsEntry(RunCapabilities.ANSWER_LOCAL, 32)
                .containsEntry(RunCapabilities.MARK_MISSING_TEMP, 28);
    }

    // =========================================================================
    // 2. 顶层非对象 JSON 输入报 FORMAT_STRUCTURE_INVALID 且保护已有第 D 级状态不丢失
    // =========================================================================

    @Test
    void topLevelNonObjectInputsReturnFormatStructureInvalidWithoutTouchingPreseededLevelDState() throws Exception {
        ObjectNode baseState = loadCaseState("TC-RUN-GUIDE-016");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, baseState, true, RunCapabilities.ANSWER_LOCAL);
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
                    UnitCapabilities.GUIDE_QUESTION,
                    RunCapabilities.ANSWER_LOCAL,
                    RunCapabilities.MARK_MISSING_TEMP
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
    // 3. 编程式入口与供业务 HTTP 层复用的单连接三阶段门卫入口闭环核验
    // =========================================================================

    @Test
    void programmaticAndGuardedSingleTransactionEntryPointsCompleteGuideAnswerAndMissingTempClosedLoops()
            throws Exception {
        ObjectNode baseState = loadCaseState("TC-RUN-GUIDE-016");

        // 分支 A：单连接门卫版 guideQuestion -> answerLocal 闭环（完结至 已结束 / 完成）
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before = GuideStateSeeder.seed(ds, baseState, true, RunCapabilities.ANSWER_LOCAL);
            RunRuntimeService runService = new RunRuntimeService(ds);

            Stage5LockedGuard passGuard = new Stage5LockedGuard() {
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

            FakeAiScript guideScript = FakeAiScriptValidator.validate(MAPPER.readTree("""
                    {
                      "format": "baton-fake-ai/1",
                      "steps": [
                        {
                          "call_kind": "生成引导问题",
                          "reply_json": {
                            "question": "请问张三是否为会员？请从“是”或“否”中选择。",
                            "options": ["是", "否"]
                          }
                        }
                      ]
                    }
                    """));

            GuideQuestionResult guideRes = runService.executeGuideQuestionStage5WithGuard(
                    "r01",
                    null,
                    passGuard,
                    new FakeAiScriptEngine(guideScript),
                    (conn, execRowId, res) -> res
            );
            assertThat(guideRes.executionId()).isEqualTo("r01");
            assertThat(guideRes.problemId()).isEqualTo("p1");
            assertThat(guideRes.askingField()).isEqualTo("is_member");
            assertThat(guideRes.fillMode()).isEqualTo("选择");
            assertThat(guideRes.options()).hasSize(2);

            ObjectNode afterGuide = GuideStateExporter.read(ds);
            ObjectNode guideOk = NF.objectNode();
            guideOk.set("ok", GuideStateExporter.toGuideQuestionResultJson(guideRes));
            assertThat(GuideStateExpectation.verify(
                    UnitErrorCode.CAP_GUIDE_QUESTION,
                    NF.objectNode().put("execution_id", "r01"),
                    guideOk,
                    before,
                    afterGuide
            )).isEmpty();

            // 门卫 expected_current 失配抢占：严格先于业务写库且零副作用回滚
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
            assertThatThrownBy(() -> runService.executeAnswerLocalStage5WithGuard(
                    "r01",
                    "p1",
                    "is_member",
                    guideRes.question(),
                    "是",
                    "v1",
                    rejectExpectedCurrentGuard,
                    new FakeAiScriptEngine(guideScript),
                    (conn, execRowId, res) -> res
            ))
                    .isInstanceOf(RunException.class)
                    .satisfies(ex -> assertThat(((RunException) ex).errorCode())
                            .isEqualTo(RunErrorCode.EXECUTION_STATE_INVALID));
            assertThat(GuideStateExporter.read(ds)).isEqualTo(afterGuide);

            // 正常门卫版 answerLocal 收敛完结
            ObjectNode case16Input = loadCaseInput("TC-RUN-GUIDE-016");
            String case16AnswerText = case16Input.get("answer_text").textValue();
            FakeAiScript answerScript = FakeAiScriptValidator.validate(case16Input.get("fake_ai"));
            AnswerRunResult ansRes = runService.executeAnswerLocalStage5WithGuard(
                    "r01",
                    "p1",
                    "is_member",
                    guideRes.question(),
                    case16AnswerText,
                    "v1",
                    passGuard,
                    new FakeAiScriptEngine(answerScript),
                    (conn, execRowId, res) -> res
            );
            assertThat(ansRes.execution().status()).isEqualTo(ExecutionStatus.ENDED);
            assertThat(ansRes.execution().outcome()).isEqualTo(ExecutionOutcome.COMPLETED);
            assertThat(ansRes.annotation().annotationId()).isEqualTo("a1");
            assertThat(ansRes.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.DEFAULT_LOCAL);

            ObjectNode afterAns = GuideStateExporter.read(ds);
            ObjectNode ansOk = NF.objectNode();
            ansOk.set("ok", GuideStateExporter.toAnswerRunResultJson(ansRes));
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_ANSWER_LOCAL,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("problem_id", "p1")
                            .put("asking_field", "is_member")
                            .put("question_text", guideRes.question())
                            .put("answer_text", case16AnswerText),
                    ansOk,
                    afterGuide,
                    afterAns
            )).isEmpty();
        }

        // 分支 B：编程式 guideQuestion + 单连接门卫版 markMissingTemp 闭环（保持 执行中）
        ObjectNode case24Input = loadCaseInput("TC-RUN-GUIDE-024");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before = GuideStateSeeder.seed(
                    ds,
                    case24Input.get("state"),
                    true,
                    RunCapabilities.MARK_MISSING_TEMP
            );
            UnitRuntimeService unitService = new UnitRuntimeService(ds);
            RunRuntimeService runService = new RunRuntimeService(ds);

            FakeAiScript guideScript = FakeAiScriptValidator.validate(MAPPER.readTree("""
                    {
                      "format": "baton-fake-ai/1",
                      "steps": [
                        {
                          "call_kind": "生成引导问题",
                          "reply_json": {
                            "question": "请确认是否会员。",
                            "options": ["是", "否"]
                          }
                        }
                      ]
                    }
                    """));
            GuideQuestionResult progGuide = unitService.guideQuestion(
                    "r01",
                    null,
                    null,
                    null,
                    new FakeAiScriptEngine(guideScript)
            );
            assertThat(progGuide.problemId()).isEqualTo("p1");

            ObjectNode afterProgGuide = GuideStateExporter.read(ds);
            Stage5LockedGuard passGuard = new Stage5LockedGuard() {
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
                public ResolvedModelProvider resolveModelProvider(Connection conn) throws SQLException {
                    return AiRuntimeService.checkModelEnabledOnConnection(conn, "fake-default");
                }
            };

            FakeAiScript missingScript = FakeAiScriptValidator.validate(case24Input.get("fake_ai"));
            MarkMissingTempResult missRes = runService.executeMarkMissingTempStage5WithGuard(
                    "r01",
                    "p1",
                    case24Input.get("provided_by").textValue(),
                    case24Input.get("provide_when").textValue(),
                    "v1",
                    passGuard,
                    new FakeAiScriptEngine(missingScript),
                    (conn, execRowId, res) -> res
            );
            assertThat(missRes.execution().status()).isEqualTo(ExecutionStatus.RUNNING);
            assertThat(missRes.execution().outcome()).isNull();
            assertThat(missRes.problem().outcome().label()).isEqualTo("暂缺");
            assertThat(missRes.missingFields()).isNotEmpty();

            ObjectNode afterMiss = GuideStateExporter.read(ds);
            ObjectNode missOk = NF.objectNode();
            missOk.set("ok", GuideStateExporter.toMarkMissingTempResultJson(missRes));
            assertThat(GuideStateExpectation.verify(
                    RunErrorCode.CAP_MARK_MISSING_TEMP,
                    NF.objectNode()
                            .put("execution_id", "r01")
                            .put("problem_id", "p1")
                            .put("provided_by", case24Input.get("provided_by").textValue())
                            .put("provide_when", case24Input.get("provide_when").textValue()),
                    missOk,
                    afterProgGuide,
                    afterMiss
            )).isEmpty();
            assertThat(before.path("annotations")).isEmpty();
            assertThat(afterMiss.path("annotations")).isEmpty();
        }
    }

    private static ObjectNode loadCaseInput(String caseId) throws Exception {
        try (InputStream in = GuideRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-GUIDE.json")) {
            assertThat(in).isNotNull();
            CaseGroupFile group = CaseFileReader.read(in);
            for (CaseGroupFile.CaseItem item : group.cases()) {
                if (caseId.equals(item.id())) {
                    return (ObjectNode) item.input().deepCopy();
                }
            }
        }
        throw new IllegalArgumentException("未找到用例: " + caseId);
    }

    private static ObjectNode loadCaseState(String caseId) throws Exception {
        return (ObjectNode) loadCaseInput(caseId).get("state").deepCopy();
    }
}
