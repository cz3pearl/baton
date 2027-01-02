package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.progress.BatonProgressProperties;
import me.mzj.baton.progress.DeliveryChecker;
import me.mzj.baton.progress.DeliveryNote;
import me.mzj.baton.progress.ImplementationPlan;
import me.mzj.baton.progress.PlanReader;
import me.mzj.baton.progress.ProgressDtos;
import me.mzj.baton.progress.ProgressIssue;
import me.mzj.baton.progress.ProgressService;
import me.mzj.baton.security.ApiTokenAuthFilter;
import me.mzj.baton.security.BatonSecurityProperties;
import me.mzj.baton.workbench.BatonWorkbenchProperties;
import me.mzj.baton.workbench.WorkbenchCaseRepository;
import me.mzj.baton.workbench.WorkbenchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 构建进度只读 HTTP 接口集成测试与反例测试：
 * 覆盖真实仓库正常态、受控边界快照、验证台按用例组运行与失败结果同源联动、步骤不存在（404）、
 * R1–R8 核对未通过整体报错（500 PROGRESS_SOURCE_INVALID，零部分结果）及令牌鉴权。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ProgressControllerTests {

    private static final Set<String> EXPECTED_OVERVIEW_KEYS = Set.of(
            "plan_file", "total_steps", "completed_steps", "next_step", "stages", "layers"
    );

    private static final Set<String> EXPECTED_STEP_DETAIL_KEYS = Set.of(
            "step", "stage_key", "stage_name", "short_title", "what_to_do", "acceptance", "spec",
            "status", "merged_into", "summary", "layers", "features", "not_included",
            "case_counts", "case_groups"
    );

    private static final Set<String> EXPECTED_STAGE_OVERVIEW_KEYS = Set.of(
            "key", "name", "status", "completed_steps", "total_steps",
            "stage_scope", "milestone_target", "milestone_status",
            "milestone_passed", "milestone_file", "feature_count", "case_counts", "steps"
    );

    private static final Set<String> EXPECTED_MILESTONE_DETAIL_KEYS = Set.of(
            "stage_key", "stage_name", "raw_heading_title", "status",
            "completed_steps", "total_steps", "prev_stage_key", "next_stage_key",
            "stage_scope", "milestone_target", "milestone_status",
            "milestone_passed", "milestone_file", "feature_count", "case_counts",
            "layers", "achievements", "report"
    );

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private BatonProgressProperties progressProperties;

    @Autowired
    private BatonWorkbenchProperties workbenchProperties;

    @Autowired
    private BatonSecurityProperties securityProperties;

    @Autowired
    private WorkbenchService workbenchService;

    @Autowired
    private ProgressService progressService;

    private String originalRepoRoot;
    private String originalCasesDir;
    private String originalApiToken;

    @BeforeEach
    void captureOriginalProperties() {
        originalRepoRoot = progressProperties.getRepoRoot();
        originalCasesDir = workbenchProperties.getCasesDir();
        originalApiToken = securityProperties.getApiToken();
        workbenchService.clearRunResults();
    }

    @AfterEach
    void restoreOriginalProperties() {
        progressProperties.setRepoRoot(originalRepoRoot);
        workbenchProperties.setCasesDir(originalCasesDir);
        securityProperties.setApiToken(originalApiToken);
        workbenchService.clearRunResults();
    }

    @Test
    void overviewStepDetailAndCapabilitiesMatchRepositoryAndWorkbenchLayers() throws Exception {
        Path repoRoot = progressService.resolveRepoRoot();
        CapabilityRegistry registry = DefaultCapabilities.registry();
        Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(registry);

        PlanReader.PlanReadResult planRead = PlanReader.read(repoRoot);
        assertThat(planRead).isInstanceOf(PlanReader.PlanReadResult.Ok.class);
        ImplementationPlan plan = ((PlanReader.PlanReadResult.Ok) planRead).plan();

        DeliveryChecker.DetailedCheckReport report = DeliveryChecker.checkDetailed(repoRoot, registeredCapNames);
        assertThat(report.isValid())
                .withFailMessage(() -> "真实仓库 R1–R8 核对必须通过：\n" + formatIssues(report.issues()))
                .isTrue();

        // 1. GET /api/progress 进度总览断言
        JsonNode overview = performGetJson("/api/progress", 200);
        assertThat(fieldNamesOf(overview)).isEqualTo(EXPECTED_OVERVIEW_KEYS);
        assertThat(overview.path("plan_file").asText())
                .startsWith("docs/implementation-plan-v")
                .endsWith(".md")
                .isEqualTo(plan.planFile());
        assertThat(overview.path("total_steps").asInt()).isEqualTo(plan.stepsInOrder().size());
        assertThat(overview.path("completed_steps").asInt()).isEqualTo(report.validNotesByStep().size());

        ImplementationPlan.PlanStep expectedNextStep = plan.stepsInOrder().stream()
                .filter(s -> !report.validNotesByStep().containsKey(s.step()))
                .findFirst()
                .orElse(null);
        Map<String, ImplementationPlan.PlanStage> stageByKey = new LinkedHashMap<>();
        for (ImplementationPlan.PlanStage stage : plan.stages()) {
            stageByKey.put(stage.key(), stage);
        }

        if (expectedNextStep != null) {
            JsonNode nextStepNode = overview.get("next_step");
            assertThat(nextStepNode).isNotNull();
            assertThat(nextStepNode.isObject()).isTrue();
            assertThat(fieldNamesOf(nextStepNode))
                    .isEqualTo(Set.of("step", "stage_key", "stage_name", "short_title", "what_to_do"));
            assertThat(nextStepNode.path("step").asText()).isEqualTo(expectedNextStep.step());
            assertThat(nextStepNode.path("stage_key").asText()).isEqualTo(expectedNextStep.stageKey());
            assertThat(nextStepNode.path("stage_name").asText())
                    .isEqualTo(stageByKey.get(expectedNextStep.stageKey()).name());
            assertThat(nextStepNode.path("short_title").asText()).isEqualTo(expectedNextStep.shortTitle());
            assertThat(nextStepNode.path("what_to_do").asText()).isEqualTo(expectedNextStep.whatToDo());
        } else {
            assertThat(overview.has("next_step") && overview.get("next_step").isNull()).isTrue();
        }

        // 阶段列表顺序、状态、已并入步骤计入完成与里程碑断言
        JsonNode stagesNode = overview.path("stages");
        assertThat(stagesNode.isArray()).isTrue();
        assertThat(stagesNode).hasSize(plan.stages().size());

        Set<String> sealedCompletedStages = Set.of("0", "1", "2", "3", "P", "4", "5", "6");
        for (int i = 0; i < plan.stages().size(); i++) {
            ImplementationPlan.PlanStage expectedStage = plan.stages().get(i);
            JsonNode stageNode = stagesNode.get(i);
            assertThat(fieldNamesOf(stageNode)).isEqualTo(EXPECTED_STAGE_OVERVIEW_KEYS);
            assertThat(stageNode.path("key").asText()).isEqualTo(expectedStage.key());
            assertThat(stageNode.path("name").asText()).isEqualTo(expectedStage.name());
            assertThat(stageNode.path("total_steps").asInt()).isEqualTo(expectedStage.steps().size());
            assertThat(stageNode.path("stage_scope").asText()).isEqualTo(expectedStage.stageScope());
            assertThat(stageNode.path("milestone_target").asText()).isEqualTo(expectedStage.milestoneTarget());
            assertThat(stageNode.path("feature_count").asInt()).isGreaterThanOrEqualTo(0);
            assertThat(fieldNamesOf(stageNode.path("case_counts")))
                    .isEqualTo(Set.of("total", "executed", "passed", "failed"));

            if (sealedCompletedStages.contains(expectedStage.key())) {
                assertThat(stageNode.path("status").asText()).isEqualTo("已完成");
                assertThat(stageNode.path("completed_steps").asInt()).isEqualTo(expectedStage.steps().size());
            }

            if ("1".equals(expectedStage.key())) {
                assertThat(stageNode.path("completed_steps").asInt()).isEqualTo(9);
                assertThat(stageNode.path("total_steps").asInt()).isEqualTo(9);
                JsonNode step19 = findStepInStage(stageNode, "1.9");
                assertThat(step19.path("status").asText()).isEqualTo("已并入");
                assertThat(step19.path("merged_into").asText()).isEqualTo("1.4");
                assertThat(step19.path("summary").asText()).isNotBlank();
                assertThat(step19.path("layers")).isEmpty();
                assertThat(step19.path("feature_count").asInt()).isZero();
                assertZeroCaseCounts(step19.path("case_counts"));
            }

            Path expectedMilestonePath = repoRoot.resolve("docs/milestones/stage-" + expectedStage.key() + ".md");
            boolean expectMilestone = Files.isRegularFile(expectedMilestonePath, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(expectedMilestonePath);
            if (Set.of("2", "3", "4", "5", "6").contains(expectedStage.key())) {
                assertThat(expectMilestone).isTrue();
            }
            assertThat(stageNode.path("milestone_passed").asBoolean()).isEqualTo(expectMilestone);
            String expectedMilestoneStatus = ProgressService.deriveMilestoneStatus(
                    expectedStage.key(),
                    stageNode.path("completed_steps").asInt(),
                    stageNode.path("total_steps").asInt(),
                    expectedStage.milestoneTarget(),
                    expectMilestone
            );
            assertThat(stageNode.path("milestone_status").asText()).isEqualTo(expectedMilestoneStatus);
            if (expectMilestone) {
                assertThat(stageNode.path("milestone_file").asText())
                        .isEqualTo("docs/milestones/stage-" + expectedStage.key() + ".md");
            } else {
                assertThat(stageNode.has("milestone_file") && stageNode.get("milestone_file").isNull()).isTrue();
            }
        }

        // 9 层汇总与验证台 GET /api/workbench/tree 动态双算同源断言
        JsonNode wbTree = performGetJson("/api/workbench/tree", 200);
        Map<String, JsonNode> wbLayerByKey = new LinkedHashMap<>();
        for (JsonNode wbLayer : wbTree.path("root").path("layers")) {
            wbLayerByKey.put(wbLayer.path("layerKey").asText(), wbLayer);
        }

        Map<Integer, List<String>> sealedHistoricalStepsByLayer = Map.of(
                1, List.of("1.1"),
                2, List.of("1.4"),
                3, List.of("1.3", "1.5", "1.6", "1.7", "1.8"),
                4, List.of("2.2", "2.3", "2.4", "2.5", "2.7"),
                5, List.of("3.1", "3.2", "3.3")
        );

        JsonNode layersNode = overview.path("layers");
        CapabilityLayer[] allLayers = CapabilityLayer.values();
        assertThat(layersNode.isArray()).isTrue();
        assertThat(layersNode).hasSize(allLayers.length);

        for (int i = 0; i < allLayers.length; i++) {
            CapabilityLayer layer = allLayers[i];
            JsonNode layerNode = layersNode.get(i);
            assertThat(fieldNamesOf(layerNode)).isEqualTo(Set.of(
                    "number", "key", "title", "display_label", "capability_count", "case_counts", "steps"
            ));
            assertThat(layerNode.path("number").asInt()).isEqualTo(layer.number());
            assertThat(layerNode.path("key").asText()).isEqualTo(layer.key());
            assertThat(layerNode.path("title").asText()).isEqualTo(layer.title());
            assertThat(layerNode.path("display_label").asText()).isEqualTo(layer.displayLabel());

            List<RegisteredCapability> layerCaps = registry.byLayer(layer);
            if (!layerCaps.isEmpty()) {
                assertThat(layerNode.path("capability_count").asInt()).isEqualTo(layerCaps.size());
                JsonNode wbLayer = wbLayerByKey.get(layer.key());
                assertThat(wbLayer).as("验证台应存在已激活层: %s", layer.key()).isNotNull();
                JsonNode counts = layerNode.path("case_counts");
                assertThat(counts.path("total").asInt()).isEqualTo(wbLayer.path("totalCases").asInt());
                assertThat(counts.path("executed").asInt()).isEqualTo(wbLayer.path("executedCases").asInt());
                assertThat(counts.path("passed").asInt()).isEqualTo(wbLayer.path("passedCases").asInt());
                assertThat(counts.path("failed").asInt()).isEqualTo(wbLayer.path("failedCases").asInt());

                Set<String> layerCapNames = layerCaps.stream()
                        .map(RegisteredCapability::name)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                List<String> expectedLayerSteps = plan.stepsInOrder().stream()
                        .map(ImplementationPlan.PlanStep::step)
                        .filter(stepId -> {
                            DeliveryNote note = report.validNotesByStep().get(stepId);
                            return note != null && note.mergedInto() == null && note.features().stream()
                                    .anyMatch(f -> f.kind() == DeliveryNote.FeatureKind.CAPABILITY
                                            && f.capabilities().stream().anyMatch(layerCapNames::contains));
                        })
                        .toList();

                List<String> actualLayerSteps = toStringList(layerNode.path("steps"));
                assertThat(actualLayerSteps).containsExactlyElementsOf(expectedLayerSteps);
                if (sealedHistoricalStepsByLayer.containsKey(layer.number())) {
                    assertThat(actualLayerSteps).containsAll(sealedHistoricalStepsByLayer.get(layer.number()));
                }
            } else {
                assertThat(layerNode.path("capability_count").asInt()).isZero();
                assertZeroCaseCounts(layerNode.path("case_counts"));
                assertThat(layerNode.path("steps")).isEmpty();
            }
        }

        // 2. GET /api/progress/steps/{stepId} 三态、四类功能与特殊路径参数断言
        // ① 已完成多能力、多用例组步骤 1.1（含能力试验 JSON "case" 键显式断言）
        JsonNode step11 = performGetJson("/api/progress/steps/1.1", 200);
        assertThat(fieldNamesOf(step11)).isEqualTo(EXPECTED_STEP_DETAIL_KEYS);
        assertThat(step11.path("step").asText()).isEqualTo("1.1");
        assertThat(step11.path("status").asText()).isEqualTo("已完成");
        assertThat(step11.has("merged_into") && step11.get("merged_into").isNull()).isTrue();
        assertThat(step11.path("layers")).hasSize(1);
        assertThat(step11.path("layers").get(0).path("display_label").asText()).isEqualTo("1 词法");

        JsonNode step11F1 = step11.path("features").get(0);
        assertThat(fieldNamesOf(step11F1)).isEqualTo(Set.of(
                "id", "kind", "title", "description", "capabilities", "tryouts"
        ));
        assertThat(step11F1.path("kind").asText()).isEqualTo("capability");
        assertThat(step11F1.path("capabilities")).hasSize(2);
        assertThat(step11F1.path("capabilities").get(0).path("name").asText()).isEqualTo("lex.identifier");
        assertThat(step11F1.path("capabilities").get(0).path("title").asText()).isEqualTo("标识符");
        assertThat(step11F1.path("capabilities").get(1).path("name").asText()).isEqualTo("lex.type");
        assertThat(step11F1.path("capabilities").get(1).path("title").asText()).isEqualTo("类型名");

        Map<String, JsonNode> step11F1TryoutByCase = new LinkedHashMap<>();
        for (JsonNode tryoutNode : step11F1.path("tryouts")) {
            assertThat(tryoutNode.has("case"))
                    .as("能力类试验 JSON 必须使用精确键名 \"case\"")
                    .isTrue();
            assertThat(tryoutNode.has("case_id")).isFalse();
            assertThat(tryoutNode.has("caseId")).isFalse();
            assertThat(fieldNamesOf(tryoutNode)).isEqualTo(Set.of(
                    "case", "title", "capability", "look_for", "last_run"
            ));
            assertThat(tryoutNode.path("title").asText()).isNotBlank();
            assertThat(tryoutNode.path("look_for").asText()).isNotBlank();
            JsonNode lastRun = tryoutNode.path("last_run");
            assertThat(fieldNamesOf(lastRun)).isEqualTo(Set.of("status", "failure_reason"));
            assertThat(lastRun.path("status").asText()).isEqualTo("未运行");
            assertThat(lastRun.has("failure_reason") && lastRun.get("failure_reason").isNull()).isTrue();
            step11F1TryoutByCase.put(tryoutNode.path("case").asText(), tryoutNode);
        }
        assertThat(step11F1TryoutByCase.get("TC-NAME-002").path("capability").asText())
                .isEqualTo("lex.identifier");
        assertThat(step11F1TryoutByCase.get("TC-NAME-011").path("capability").asText())
                .isEqualTo("lex.type");

        assertThat(step11.path("case_groups")).hasSize(2);
        assertThat(step11.path("case_groups").get(0).path("group").asText()).isEqualTo("TC-NAME");
        assertThat(step11.path("case_groups").get(0).path("node_id").asText()).isEqualTo("group:TC-NAME");
        assertThat(step11.path("case_groups").get(0).path("case_counts").path("total").asInt()).isEqualTo(167);
        assertThat(step11.path("case_groups").get(1).path("group").asText()).isEqualTo("TC-LIT");
        assertThat(step11.path("case_groups").get(1).path("node_id").asText()).isEqualTo("group:TC-LIT");
        assertThat(step11.path("case_groups").get(1).path("case_counts").path("total").asInt()).isEqualTo(156);
        assertThat(step11.path("case_counts").path("total").asInt()).isEqualTo(323);

        // ② 已完成单能力步骤 3.2
        JsonNode step32 = performGetJson("/api/progress/steps/3.2", 200);
        assertThat(step32.path("case_groups")).hasSize(1);
        assertThat(step32.path("case_groups").get(0).path("group").asText()).isEqualTo("TC-LINK");
        assertThat(step32.path("case_groups").get(0).path("title").asText()).isEqualTo("链接解析与校验");
        assertThat(step32.path("case_groups").get(0).path("node_id").asText()).isEqualTo("group:TC-LINK");
        assertThat(step32.path("case_groups").get(0).path("case_counts").path("total").asInt()).isEqualTo(38);

        // ③ 含多点号、字母后缀与 page / api / document 类别步骤
        JsonNode step051 = performGetJson("/api/progress/steps/0.5.1", 200);
        assertThat(step051.path("step").asText()).isEqualTo("0.5.1");
        assertThat(step051.path("features").get(0).path("kind").asText()).isEqualTo("document");

        JsonNode step12 = performGetJson("/api/progress/steps/1.2", 200);
        assertThat(step12.path("layers")).isEmpty();
        assertThat(step12.path("case_groups")).isEmpty();
        assertThat(fieldNamesOf(step12.path("features").get(0))).isEqualTo(Set.of(
                "id", "kind", "title", "description", "page", "tryouts"
        ));
        assertThat(step12.path("features").get(0).path("kind").asText()).isEqualTo("page");
        assertThat(step12.path("features").get(0).path("page").path("tab").asText()).isEqualTo("workbench");
        assertThat(fieldNamesOf(step12.path("features").get(1))).isEqualTo(Set.of(
                "id", "kind", "title", "description", "endpoints", "tryouts"
        ));
        assertThat(step12.path("features").get(1).path("kind").asText()).isEqualTo("api");

        JsonNode step26 = performGetJson("/api/progress/steps/2.6", 200);
        assertThat(step26.path("features").get(0).path("kind").asText()).isEqualTo("api");
        assertThat(step26.path("features").get(1).path("kind").asText()).isEqualTo("document");

        JsonNode step29a = performGetJson("/api/progress/steps/2.9a", 200);
        assertThat(step29a.path("step").asText()).isEqualTo("2.9a");
        assertThat(step29a.path("features")).hasSize(3);
        assertThat(step29a.path("features").get(0).path("kind").asText()).isEqualTo("page");
        assertThat(step29a.path("features").get(1).path("kind").asText()).isEqualTo("api");
        assertThat(step29a.path("features").get(2).path("kind").asText()).isEqualTo("document");

        JsonNode stepP1a = performGetJson("/api/progress/steps/P.1a", 200);
        assertThat(stepP1a.path("step").asText()).isEqualTo("P.1a");
        JsonNode p1aDocFeature = stepP1a.path("features").get(0);
        assertThat(p1aDocFeature.path("kind").asText()).isEqualTo("document");
        assertThat(fieldNamesOf(p1aDocFeature)).isEqualTo(Set.of(
                "id", "kind", "title", "description", "files"
        ));
        assertThat(p1aDocFeature.has("tryouts")).isFalse();
        assertThat(p1aDocFeature.has("capabilities")).isFalse();
        assertThat(p1aDocFeature.has("page")).isFalse();
        assertThat(p1aDocFeature.has("endpoints")).isFalse();

        // ④ 带 merged_into 的“已并入”步骤 1.9
        JsonNode step19Detail = performGetJson("/api/progress/steps/1.9", 200);
        assertThat(fieldNamesOf(step19Detail)).isEqualTo(EXPECTED_STEP_DETAIL_KEYS);
        assertThat(step19Detail.path("status").asText()).isEqualTo("已并入");
        assertThat(step19Detail.path("merged_into").asText()).isEqualTo("1.4");
        assertThat(step19Detail.path("summary").asText()).isNotBlank();
        assertThat(step19Detail.path("layers")).isEmpty();
        assertThat(step19Detail.path("features")).isEmpty();
        assertThat(step19Detail.path("case_groups")).isEmpty();
        assertZeroCaseCounts(step19Detail.path("case_counts"));

        // ⑤ 动态选取首个无交付说明的“未开始”步骤
        if (expectedNextStep != null) {
            JsonNode unstartedDetail = performGetJson("/api/progress/steps/" + expectedNextStep.step(), 200);
            assertThat(fieldNamesOf(unstartedDetail)).isEqualTo(EXPECTED_STEP_DETAIL_KEYS);
            assertThat(unstartedDetail.path("step").asText()).isEqualTo(expectedNextStep.step());
            assertThat(unstartedDetail.path("status").asText()).isEqualTo("未开始");
            assertThat(unstartedDetail.has("merged_into") && unstartedDetail.get("merged_into").isNull()).isTrue();
            assertThat(unstartedDetail.has("summary") && unstartedDetail.get("summary").isNull()).isTrue();
            assertThat(unstartedDetail.path("what_to_do").asText())
                    .isNotBlank()
                    .isEqualTo(expectedNextStep.whatToDo());
            assertThat(unstartedDetail.path("acceptance").asText())
                    .isNotBlank()
                    .isEqualTo(expectedNextStep.acceptance());
            assertThat(unstartedDetail.path("spec").asText())
                    .isNotBlank()
                    .isEqualTo(expectedNextStep.spec());
            assertThat(unstartedDetail.path("layers")).isEmpty();
            assertThat(unstartedDetail.path("features")).isEmpty();
            assertThat(unstartedDetail.path("not_included")).isEmpty();
            assertThat(unstartedDetail.path("case_groups")).isEmpty();
            assertZeroCaseCounts(unstartedDetail.path("case_counts"));
        }

        // 3. GET /api/progress/capabilities 能力索引断言
        JsonNode capsResp = performGetJson("/api/progress/capabilities", 200);
        assertThat(fieldNamesOf(capsResp)).isEqualTo(Set.of("capabilities"));
        JsonNode capsArray = capsResp.path("capabilities");
        List<RegisteredCapability> expectedAllCaps = registry.all();
        assertThat(capsArray).hasSize(expectedAllCaps.size());

        Map<String, List<String>> originsSummaryByCap = new LinkedHashMap<>();
        for (int i = 0; i < expectedAllCaps.size(); i++) {
            RegisteredCapability expectedCap = expectedAllCaps.get(i);
            JsonNode capNode = capsArray.get(i);
            assertThat(fieldNamesOf(capNode)).isEqualTo(Set.of("name", "title", "layer", "origins"));
            assertThat(capNode.path("name").asText()).isEqualTo(expectedCap.name());
            assertThat(capNode.path("title").asText()).isEqualTo(expectedCap.title());
            assertThat(capNode.path("layer").path("number").asInt()).isEqualTo(expectedCap.layer().number());

            JsonNode originsNode = capNode.path("origins");
            assertThat(originsNode).isNotEmpty();
            List<String> pairs = new ArrayList<>();
            for (JsonNode origin : originsNode) {
                assertThat(fieldNamesOf(origin)).isEqualTo(Set.of(
                        "step", "short_title", "feature_id", "feature_title"
                ));
                assertThat(origin.path("short_title").asText()).isNotBlank();
                assertThat(origin.path("feature_title").asText()).isNotBlank();
                pairs.add(origin.path("step").asText() + ":" + origin.path("feature_id").asText());
            }
            originsSummaryByCap.put(expectedCap.name(), pairs);
        }

        assertThat(originsSummaryByCap.get("check.design"))
                .containsExactly("1.5:F1", "1.6:F1", "1.7:F1", "1.8:F1");
        assertThat(originsSummaryByCap.get("library.finalize"))
                .containsExactly("2.4:F1", "2.5:F1");
    }

    @Test
    void controlledSnapshotCoversStageTransitionsAllCompletedNullNextStepAndMilestoneSymlinkRejection(
            @TempDir Path tempDir) throws Exception {
        // 第一层：MockMvc HTTP 集成层（基于已覆盖全部 35 个已注册能力的真实仓库完整快照，与 R6 校验自洽）
        Path repoRoot = progressService.resolveRepoRoot();
        Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());
        Path fullSnapshot = tempDir.resolve("full-snapshot");
        copyProgressRepositorySnapshot(repoRoot, fullSnapshot, registeredCapNames);
        copyRegularFile(repoRoot.resolve("AGENTS.md"), fullSnapshot.resolve("AGENTS.md"));

        Path milestonesDir = fullSnapshot.resolve("docs/milestones");
        Files.createDirectories(milestonesDir);
        Files.writeString(milestonesDir.resolve("stage-0.md"), "# 阶段 0 里程碑\n", StandardCharsets.UTF_8);

        Path outsideMilestone = tempDir.resolve("outside-stage-1.md");
        Files.writeString(outsideMilestone, "# 外部符号链接目标\n", StandardCharsets.UTF_8);
        Files.createSymbolicLink(milestonesDir.resolve("stage-1.md"), outsideMilestone);

        progressProperties.setRepoRoot(fullSnapshot.toString());

        JsonNode overviewWithMilestone = performGetJson("/api/progress", 200);
        JsonNode stage0 = findStageByKey(overviewWithMilestone, "0");
        assertThat(stage0.path("milestone_passed").asBoolean()).isTrue();
        assertThat(stage0.path("milestone_file").asText()).isEqualTo("docs/milestones/stage-0.md");

        JsonNode stage1 = findStageByKey(overviewWithMilestone, "1");
        assertThat(stage1.path("milestone_passed").asBoolean()).isFalse();
        assertThat(stage1.has("milestone_file") && stage1.get("milestone_file").isNull()).isTrue();

        // 为完整快照中剩余未开始步骤补齐最小合法 document 类交付说明，验证 HTTP 200 下 next_step 为 JSON null
        DeliveryChecker.DetailedCheckReport snapReport =
                DeliveryChecker.checkDetailed(fullSnapshot, registeredCapNames);
        assertThat(snapReport.isValid()).isTrue();
        for (ImplementationPlan.PlanStep step : snapReport.plan().stepsInOrder()) {
            if (!snapReport.validNotesByStep().containsKey(step.step())) {
                writeMinimalDocumentDeliveryNote(
                        fullSnapshot.resolve("docs/delivery/" + step.step() + ".json"),
                        step.step(),
                        "AGENTS.md"
                );
            }
        }

        JsonNode allCompletedOverview = performGetJson("/api/progress", 200);
        int expectedTotal = snapReport.plan().stepsInOrder().size();
        assertThat(allCompletedOverview.path("total_steps").asInt()).isEqualTo(expectedTotal);
        assertThat(allCompletedOverview.path("completed_steps").asInt()).isEqualTo(expectedTotal);
        assertThat(allCompletedOverview.has("next_step") && allCompletedOverview.get("next_step").isNull()).isTrue();
        for (JsonNode st : allCompletedOverview.path("stages")) {
            assertThat(st.path("status").asText()).isEqualTo("已完成");
            assertThat(st.path("completed_steps").asInt()).isEqualTo(st.path("total_steps").asInt());
        }

        // 第二层：2 阶段 3 步骤最小受控装置（独立最小 CapabilityRegistry 覆盖阶段三态、未开始步骤、空层零值与缺组空安全跳过）
        CapabilityRegistry minimalRegistry = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "lex.identifier",
                        "标识符",
                        InputFormat.TEXT,
                        "返回解析后的标识符",
                        List.of("TC-NAME", "TC-LIT"),
                        (in, ctx) -> JsonNodeFactory.instance.objectNode()
                                .set("ok", JsonNodeFactory.instance.objectNode().put("identifier", in.asText())),
                        null
                ))
                .build();

        Path minimalRepo = tempDir.resolve("minimal-repo");
        Files.createDirectories(minimalRepo.resolve("docs/delivery"));
        Files.createDirectories(minimalRepo.resolve("docs/milestones"));
        Files.createDirectories(minimalRepo.resolve("server/src/test/resources/lang"));
        Files.writeString(minimalRepo.resolve("README.md"), "# Minimal Repo\n", StandardCharsets.UTF_8);

        Files.writeString(minimalRepo.resolve("docs/implementation-plan-v1.md"), """
                # 最小测试计划

                ## 四、各阶段步骤

                ### 阶段 1：内核（最小测试阶段）

                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 1.1 | 标识符解析：校验小写字母开头的标识符 | TC-NAME 通过 | 一、1 |
                | 1.2 | 标识符格式化（已并入 1.1） | 同 1.1 | 一、1 |

                ### 阶段 2：扩展

                | 步骤 | 做什么 | 验收 | 规范 |
                |---|---|---|---|
                | 2.1 | 说明文档整理：输出最小仓库说明 | 文件存在 | — |

                ## 五、其他
                """, StandardCharsets.UTF_8);

        // 只放 TC-NAME.json，故意不放已关联在同一能力上的 TC-LIT.json，验证计算层用例统计时 null 空安全跳过
        Files.writeString(minimalRepo.resolve("server/src/test/resources/lang/TC-NAME.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-NAME",
                  "title": "名字与位置",
                  "spec_version": "9.18",
                  "matrix": [],
                  "cases": [
                    {
                      "id": "TC-NAME-001",
                      "capability": "lex.identifier",
                      "covers": ["IDENT/ok"],
                      "title": "最小合法标识符",
                      "input": "alpha",
                      "expect": {"ok": {"identifier": "alpha"}}
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(minimalRepo.resolve("docs/delivery/1.1.json"), """
                {
                  "format": "baton-delivery/1",
                  "step": "1.1",
                  "summary": "实现最小标识符解析能力",
                  "case_groups": ["TC-NAME"],
                  "features": [
                    {
                      "id": "F1",
                      "kind": "capability",
                      "title": "标识符词法解析",
                      "description": "校验并返回合法标识符。",
                      "capabilities": ["lex.identifier"],
                      "tryouts": [
                        {
                          "case": "TC-NAME-001",
                          "look_for": "返回 identifier 为 alpha"
                        }
                      ]
                    }
                  ],
                  "not_included": []
                }
                """, StandardCharsets.UTF_8);

        String merged12Json = """
                {
                  "format": "baton-delivery/1",
                  "step": "1.2",
                  "summary": "已在步骤 1.1 一并交付",
                  "merged_into": "1.1",
                  "case_groups": [],
                  "features": [],
                  "not_included": []
                }
                """;
        Files.writeString(minimalRepo.resolve("docs/delivery/1.2.json"), merged12Json, StandardCharsets.UTF_8);

        Files.writeString(minimalRepo.resolve("docs/milestones/stage-1.md"), "# 阶段 1 里程碑\n", StandardCharsets.UTF_8);
        Files.createSymbolicLink(minimalRepo.resolve("docs/milestones/stage-2.md"), outsideMilestone);

        BatonProgressProperties minimalProgressProps = new BatonProgressProperties();
        minimalProgressProps.setRepoRoot(minimalRepo.toString());
        BatonWorkbenchProperties minimalWbProps = new BatonWorkbenchProperties();
        minimalWbProps.setCasesDir(minimalRepo.resolve("server/src/test/resources/lang").toString());
        WorkbenchService minimalWbService = new WorkbenchService(
                minimalRegistry,
                new WorkbenchCaseRepository(minimalWbProps, minimalRegistry),
                new CaseRunner(minimalRegistry)
        );
        ProgressService minimalProgressService = new ProgressService(
                minimalProgressProps,
                minimalRegistry,
                minimalWbService
        );

        // 态 A：阶段 1（1 完成 + 1 已并入 = 2/2 -> 已完成），阶段 2（0/1 -> 未开始），next_step 为 2.1
        ProgressDtos.ProgressOverviewResponse ov1 = minimalProgressService.getOverview();
        assertThat(ov1.totalSteps()).isEqualTo(3);
        assertThat(ov1.completedSteps()).isEqualTo(2);
        assertThat(ov1.nextStep()).isNotNull();
        assertThat(ov1.nextStep().step()).isEqualTo("2.1");
        assertThat(ov1.stages().get(0).status()).isEqualTo("已完成");
        assertThat(ov1.stages().get(0).completedSteps()).isEqualTo(2);
        assertThat(ov1.stages().get(0).totalSteps()).isEqualTo(2);
        assertThat(ov1.stages().get(0).milestonePassed()).isTrue();
        assertThat(ov1.stages().get(0).milestoneFile()).isEqualTo("docs/milestones/stage-1.md");
        assertThat(ov1.stages().get(1).status()).isEqualTo("未开始");
        assertThat(ov1.stages().get(1).milestonePassed()).isFalse();
        assertThat(ov1.stages().get(1).milestoneFile()).isNull();

        assertThat(ov1.layers()).hasSize(9);
        assertThat(ov1.layers().get(0).capabilityCount()).isEqualTo(1);
        assertThat(ov1.layers().get(0).caseCounts().total()).isEqualTo(1);
        assertThat(ov1.layers().get(0).steps()).containsExactly("1.1");
        for (int layerIdx = 1; layerIdx < 9; layerIdx++) {
            ProgressDtos.LayerSummary emptyLayer = ov1.layers().get(layerIdx);
            assertThat(emptyLayer.number()).isEqualTo(layerIdx + 1);
            assertThat(emptyLayer.capabilityCount()).isZero();
            assertThat(emptyLayer.caseCounts()).isEqualTo(ProgressDtos.CaseCounts.ZERO);
            assertThat(emptyLayer.steps()).isEmpty();
        }

        // 确定性断言固定字面未开始步骤 "2.1"
        ProgressDtos.StepDetailResponse detail21 = minimalProgressService.getStepDetail("2.1");
        assertThat(detail21.step()).isEqualTo("2.1");
        assertThat(detail21.status()).isEqualTo("未开始");
        assertThat(detail21.mergedInto()).isNull();
        assertThat(detail21.summary()).isNull();
        assertThat(detail21.whatToDo()).isEqualTo("说明文档整理：输出最小仓库说明");
        assertThat(detail21.acceptance()).isEqualTo("文件存在");
        assertThat(detail21.spec()).isEqualTo("—");
        assertThat(detail21.layers()).isEmpty();
        assertThat(detail21.features()).isEmpty();
        assertThat(detail21.notIncluded()).isEmpty();
        assertThat(detail21.caseGroups()).isEmpty();
        assertThat(detail21.caseCounts()).isEqualTo(ProgressDtos.CaseCounts.ZERO);

        // 态 B：删去 1.2.json -> 阶段 1 变为“进行中”（1/2），next_step 变为 "1.2"
        Files.delete(minimalRepo.resolve("docs/delivery/1.2.json"));
        ProgressDtos.ProgressOverviewResponse ov2 = minimalProgressService.getOverview();
        assertThat(ov2.completedSteps()).isEqualTo(1);
        assertThat(ov2.stages().get(0).status()).isEqualTo("进行中");
        assertThat(ov2.stages().get(0).completedSteps()).isEqualTo(1);
        assertThat(ov2.nextStep()).isNotNull();
        assertThat(ov2.nextStep().step()).isEqualTo("1.2");

        // 态 C：恢复 1.2.json 并补齐 2.1.json -> 3/3 全部完成，next_step 为 null
        Files.writeString(minimalRepo.resolve("docs/delivery/1.2.json"), merged12Json, StandardCharsets.UTF_8);
        writeMinimalDocumentDeliveryNote(minimalRepo.resolve("docs/delivery/2.1.json"), "2.1", "README.md");
        ProgressDtos.ProgressOverviewResponse ov3 = minimalProgressService.getOverview();
        assertThat(ov3.totalSteps()).isEqualTo(3);
        assertThat(ov3.completedSteps()).isEqualTo(3);
        assertThat(ov3.nextStep()).isNull();
        assertThat(ov3.stages().get(0).status()).isEqualTo("已完成");
        assertThat(ov3.stages().get(1).status()).isEqualTo("已完成");
    }

    @Test
    void workbenchGroupRunAndFailureResultsSynchronizeImmediatelyWithProgressEndpoints(
            @TempDir Path tempDir) throws Exception {
        // 1. 初始未运行状态
        JsonNode overviewBefore = performGetJson("/api/progress", 200);
        JsonNode step32SummaryBefore = findStepInStage(findStageByKey(overviewBefore, "3"), "3.2");
        assertCaseCounts(step32SummaryBefore.path("case_counts"), 38, 0, 0, 0);
        assertCaseCounts(overviewBefore.path("layers").get(4).path("case_counts"), 158, 0, 0, 0);

        JsonNode step32Before = performGetJson("/api/progress/steps/3.2", 200);
        assertCaseCounts(step32Before.path("case_counts"), 38, 0, 0, 0);
        assertCaseCounts(step32Before.path("case_groups").get(0).path("case_counts"), 38, 0, 0, 0);
        for (JsonNode tryout : step32Before.path("features").get(0).path("tryouts")) {
            assertThat(tryout.path("last_run").path("status").asText()).isEqualTo("未运行");
            assertThat(tryout.path("last_run").get("failure_reason").isNull()).isTrue();
        }

        // 2. 运行 group:TC-LINK 后实时联动（38 条全部通过）
        mockMvc.perform(post("/api/workbench/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\": \"group:TC-LINK\"}"))
                .andExpect(status().isOk());

        JsonNode overviewAfterPass = performGetJson("/api/progress", 200);
        for (JsonNode stage : overviewAfterPass.path("stages")) {
            for (JsonNode step : stage.path("steps")) {
                if ("3.2".equals(step.path("step").asText())) {
                    assertCaseCounts(step.path("case_counts"), 38, 38, 38, 0);
                } else {
                    assertThat(step.path("case_counts").path("executed").asInt())
                            .as("未运行的步骤 %s executed 应为 0", step.path("step").asText())
                            .isZero();
                }
            }
        }
        for (int layerIdx = 0; layerIdx < 4; layerIdx++) {
            assertThat(overviewAfterPass.path("layers").get(layerIdx).path("case_counts").path("executed").asInt())
                    .isZero();
        }
        assertCaseCounts(overviewAfterPass.path("layers").get(4).path("case_counts"), 158, 38, 38, 0);

        JsonNode step32AfterPass = performGetJson("/api/progress/steps/3.2", 200);
        assertCaseCounts(step32AfterPass.path("case_counts"), 38, 38, 38, 0);
        assertCaseCounts(step32AfterPass.path("case_groups").get(0).path("case_counts"), 38, 38, 38, 0);
        for (JsonNode tryout : step32AfterPass.path("features").get(0).path("tryouts")) {
            assertThat(tryout.path("last_run").path("status").asText()).isEqualTo("通过");
            assertThat(tryout.path("last_run").get("failure_reason").isNull()).isTrue();
        }

        // 3. 失败结果反例证明：单点将快照中 TC-LINK-002 的 expect.ok.linked 由 true 改为 false
        Path repoRoot = progressService.resolveRepoRoot();
        Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());
        Path mutatedSnap = tempDir.resolve("mutated-failure-snap");
        copyProgressRepositorySnapshot(repoRoot, mutatedSnap, registeredCapNames);

        Path tcLinkPath = mutatedSnap.resolve("server/src/test/resources/lang/TC-LINK.json");
        ObjectNode tcLinkRoot = (ObjectNode) objectMapper.readTree(
                Files.readString(tcLinkPath, StandardCharsets.UTF_8)
        );
        boolean mutated = false;
        for (JsonNode caseNode : tcLinkRoot.withArray("cases")) {
            if ("TC-LINK-002".equals(caseNode.path("id").asText())) {
                ObjectNode expectOk = (ObjectNode) caseNode.path("expect").path("ok");
                assertThat(expectOk.path("linked").asBoolean()).isTrue();
                expectOk.put("linked", false);
                mutated = true;
                break;
            }
        }
        assertThat(mutated).isTrue();
        Files.writeString(
                tcLinkPath,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(tcLinkRoot) + "\n",
                StandardCharsets.UTF_8
        );

        progressProperties.setRepoRoot(mutatedSnap.toString());
        workbenchProperties.setCasesDir(mutatedSnap.resolve("server/src/test/resources/lang").toString());

        String failRunJson = mockMvc.perform(post("/api/workbench/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\": \"group:TC-LINK\"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode failRun = objectMapper.readTree(failRunJson);
        assertThat(failRun.path("totalCases").asInt()).isEqualTo(38);
        assertThat(failRun.path("passedCases").asInt()).isEqualTo(37);
        assertThat(failRun.path("failedCases").asInt()).isEqualTo(1);

        JsonNode overviewAfterFail = performGetJson("/api/progress", 200);
        JsonNode step32SummaryFail = findStepInStage(findStageByKey(overviewAfterFail, "3"), "3.2");
        assertCaseCounts(step32SummaryFail.path("case_counts"), 38, 38, 37, 1);
        assertCaseCounts(overviewAfterFail.path("layers").get(4).path("case_counts"), 158, 38, 37, 1);

        JsonNode step32AfterFail = performGetJson("/api/progress/steps/3.2", 200);
        assertCaseCounts(step32AfterFail.path("case_counts"), 38, 38, 37, 1);
        assertCaseCounts(step32AfterFail.path("case_groups").get(0).path("case_counts"), 38, 38, 37, 1);

        Map<String, JsonNode> tryoutByCase = new LinkedHashMap<>();
        for (JsonNode tryout : step32AfterFail.path("features").get(0).path("tryouts")) {
            tryoutByCase.put(tryout.path("case").asText(), tryout);
        }
        assertThat(tryoutByCase.get("TC-LINK-002").path("last_run").path("status").asText()).isEqualTo("失败");
        assertThat(tryoutByCase.get("TC-LINK-002").path("last_run").path("failure_reason").asText())
                .isEqualTo("结果与期望不一致");
        assertThat(tryoutByCase.get("TC-LINK-009").path("last_run").path("status").asText()).isEqualTo("通过");
        assertThat(tryoutByCase.get("TC-LINK-009").path("last_run").get("failure_reason").isNull()).isTrue();
        assertThat(tryoutByCase.get("TC-LINK-018").path("last_run").path("status").asText()).isEqualTo("通过");
        assertThat(tryoutByCase.get("TC-LINK-018").path("last_run").get("failure_reason").isNull()).isTrue();
    }

    @Test
    void stepDetailReturns404WhenCheckPassesAndStepNotInPlan() throws Exception {
        for (String missingStepId : List.of("99.9", "1.99", "P.9", "not-a-step")) {
            JsonNode err = performGetJson("/api/progress/steps/" + missingStepId, 404);
            assertThat(fieldNamesOf(err)).isEqualTo(Set.of("error", "message"));
            assertThat(err.path("error").asText()).isEqualTo("STEP_NOT_FOUND");
            assertThat(err.path("message").asText()).isEqualTo("计划步骤不存在：" + missingStepId);
        }
    }

    @Test
    void milestoneDetailCoversPassedNoGateHistoricalUpcoming404AndInvalidUtf8500(
            @TempDir Path tempDir) throws Exception {
        // 1. 已过里程碑阶段 6（含完整结构化 report、prev/next、步骤成就底账与验证台运行同源同步）
        JsonNode m6 = performGetJson("/api/progress/milestones/6", 200);
        assertThat(fieldNamesOf(m6)).isEqualTo(EXPECTED_MILESTONE_DETAIL_KEYS);
        assertThat(m6.path("stage_key").asText()).isEqualTo("6");
        assertThat(m6.path("stage_name").asText()).isEqualTo("异常修补与人工交互");
        assertThat(m6.path("status").asText()).isEqualTo("已完成");
        assertThat(m6.path("completed_steps").asInt()).isEqualTo(5);
        assertThat(m6.path("total_steps").asInt()).isEqualTo(5);
        assertThat(m6.path("prev_stage_key").asText()).isEqualTo("5");
        assertThat(m6.path("next_stage_key").asText()).isEqualTo("7");
        assertThat(m6.path("milestone_target").asText()).isEqualTo("在页面上回答问题，执行走到“完成”");
        assertThat(m6.path("milestone_status").asText()).isEqualTo("已过里程碑");
        assertThat(m6.path("milestone_passed").asBoolean()).isTrue();
        assertThat(m6.path("milestone_file").asText()).isEqualTo("docs/milestones/stage-6.md");
        assertCaseCounts(m6.path("case_counts"), 260, 0, 0, 0);
        assertThat(m6.path("achievements")).hasSize(5);

        JsonNode reportNode = m6.get("report");
        assertThat(reportNode).isNotNull();
        assertThat(fieldNamesOf(reportNode))
                .isEqualTo(Set.of("document_title", "metadata", "sections", "raw_markdown"));
        assertThat(reportNode.path("document_title").asText()).contains("阶段 6");
        assertThat(reportNode.path("metadata")).hasSize(4);
        assertThat(reportNode.path("sections")).hasSize(4);
        assertThat(reportNode.path("raw_markdown").asText()).contains("REQ-20261231-004");

        // 运行 group:TC-RUN-END (32 例) 后核对阶段 6 里程碑详情实时同步
        mockMvc.perform(post("/api/workbench/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\": \"group:TC-RUN-END\"}"))
                .andExpect(status().isOk());
        JsonNode m6AfterRun = performGetJson("/api/progress/milestones/6", 200);
        assertCaseCounts(m6AfterRun.path("case_counts"), 260, 32, 32, 0);

        // 2. 历史对话封板阶段 0（prev_stage_key == null，report == null）
        JsonNode m0 = performGetJson("/api/progress/milestones/0", 200);
        assertThat(m0.get("prev_stage_key").isNull()).isTrue();
        assertThat(m0.path("next_stage_key").asText()).isEqualTo("1");
        assertThat(m0.path("milestone_status").asText()).isEqualTo("阶段已完成（对话评审封板）");
        assertThat(m0.path("milestone_passed").asBoolean()).isFalse();
        assertThat(m0.get("report").isNull()).isTrue();

        // 3. 不设独立门禁阶段 P
        JsonNode mP = performGetJson("/api/progress/milestones/P", 200);
        assertThat(mP.path("prev_stage_key").asText()).isEqualTo("3");
        assertThat(mP.path("next_stage_key").asText()).isEqualTo("4");
        assertThat(mP.path("milestone_status").asText()).isEqualTo("不设独立门禁");
        assertThat(mP.path("milestone_passed").asBoolean()).isFalse();
        assertThat(mP.get("report").isNull()).isTrue();

        // 4. 后续待推进阶段 7 与末阶段 9
        JsonNode m7 = performGetJson("/api/progress/milestones/7", 200);
        assertThat(m7.path("milestone_status").asText())
                .isIn("待推进", "待里程碑验证", "已过里程碑");
        assertThat(m7.path("achievements")).hasSize(6);
        JsonNode m9 = performGetJson("/api/progress/milestones/9", 200);
        assertThat(m9.get("next_stage_key").isNull()).isTrue();

        // 5. 不存在阶段返回 404 MILESTONE_STAGE_NOT_FOUND
        for (String missingStage : List.of("99", "10", "unknown")) {
            JsonNode err = performGetJson("/api/progress/milestones/" + missingStage, 404);
            assertThat(fieldNamesOf(err)).isEqualTo(Set.of("error", "message"));
            assertThat(err.path("error").asText()).isEqualTo("MILESTONE_STAGE_NOT_FOUND");
            assertThat(err.path("message").asText()).isEqualTo("计划阶段不存在：" + missingStage);
        }

        // 6. 受控快照：验证“待里程碑验证”态，以及损坏里程碑档案触发 500 PROGRESS_SOURCE_INVALID
        Path repoRoot = progressService.resolveRepoRoot();
        Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());
        Path snap = tempDir.resolve("ms-edge-snap");
        copyProgressRepositorySnapshot(repoRoot, snap, registeredCapNames);
        copyRegularFile(repoRoot.resolve("AGENTS.md"), snap.resolve("AGENTS.md"));
        DeliveryChecker.DetailedCheckReport snapReport = DeliveryChecker.checkDetailed(snap, registeredCapNames);
        for (ImplementationPlan.PlanStep st : snapReport.plan().stepsInOrder()) {
            if ("7".equals(st.stageKey()) && !snapReport.validNotesByStep().containsKey(st.step())) {
                writeMinimalDocumentDeliveryNote(
                        snap.resolve("docs/delivery/" + st.step() + ".json"),
                        st.step(),
                        "AGENTS.md"
                );
            }
        }
        Files.deleteIfExists(snap.resolve("docs/milestones/stage-7.md"));
        progressProperties.setRepoRoot(snap.toString());

        JsonNode m7Pending = performGetJson("/api/progress/milestones/7", 200);
        assertThat(m7Pending.path("status").asText()).isEqualTo("已完成");
        assertThat(m7Pending.path("milestone_passed").asBoolean()).isFalse();
        assertThat(m7Pending.path("milestone_status").asText()).isEqualTo("待里程碑验证");

        // 写入带 BOM 的 stage-6.md -> GET /api/progress/milestones/6 整体返回 500 PROGRESS_SOURCE_INVALID
        Files.createDirectories(snap.resolve("docs/milestones"));
        Files.write(
                snap.resolve("docs/milestones/stage-6.md"),
                new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '#', ' ', 'B', 'O', 'M'}
        );
        JsonNode bomErr = performGetJson("/api/progress/milestones/6", 500);
        assertThat(fieldNamesOf(bomErr)).isEqualTo(Set.of("error", "message", "issues"));
        assertThat(bomErr.path("error").asText()).isEqualTo("PROGRESS_SOURCE_INVALID");
        assertThat(bomErr.path("issues")).hasSize(1);
        assertThat(bomErr.path("issues").get(0).path("file").asText()).isEqualTo("docs/milestones/stage-6.md");
        assertThat(bomErr.path("issues").get(0).path("rule").asText()).isEqualTo("R2");
    }

    @Test
    void allThreeEndpointsReturn500ProgressSourceInvalidWithoutPartialDataWhenAnyRuleFails(
            @TempDir Path tempRoot) throws Exception {
        Path repoRoot = progressService.resolveRepoRoot();
        Set<String> registeredCapNames = DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());

        // 1. 目录缺失（单条 R1）：删除 docs/delivery/ 目录（验证不抛未捕获异常也不回退真实仓库）
        Path missingDeliverySnap = tempRoot.resolve("r1-missing-delivery");
        copyProgressRepositorySnapshot(repoRoot, missingDeliverySnap, registeredCapNames);
        deleteFlatDirectory(missingDeliverySnap.resolve("docs/delivery"));
        assertAllEndpointsFailWithExactIssues(missingDeliverySnap, List.of(
                new ExpectedIssue("docs/delivery/", "R1", "docs/delivery/")
        ));

        // 2a. 计划文件缺失（单条 R2）
        Path missingPlanSnap = tempRoot.resolve("r2-missing-plan");
        copyProgressRepositorySnapshot(repoRoot, missingPlanSnap, registeredCapNames);
        deletePlanFilesInDocs(missingPlanSnap.resolve("docs"));
        assertAllEndpointsFailWithExactIssues(missingPlanSnap, List.of(
                new ExpectedIssue("docs/", "R2", "implementation-plan-v*.md")
        ));

        // 2b. 计划文件重复（单条 R2）
        Path dupPlanSnap = tempRoot.resolve("r2-dup-plan");
        copyProgressRepositorySnapshot(repoRoot, dupPlanSnap, registeredCapNames);
        Files.writeString(dupPlanSnap.resolve("docs/implementation-plan-v999.md"), "# Dup\n", StandardCharsets.UTF_8);
        assertAllEndpointsFailWithExactIssues(dupPlanSnap, List.of(
                new ExpectedIssue("docs/", "R2", "implementation-plan-v999.md")
        ));

        // 3. 已注册能力无归属（单条 R6）：仅删除 docs/delivery/3.2.json
        Path r6Snap = tempRoot.resolve("r6-missing-3.2");
        copyProgressRepositorySnapshot(repoRoot, r6Snap, registeredCapNames);
        Files.delete(r6Snap.resolve("docs/delivery/3.2.json"));
        assertAllEndpointsFailWithExactIssues(r6Snap, List.of(
                new ExpectedIssue("docs/delivery/", "R6", "link.check")
        ));

        // 4a. 交付说明格式错误（单条 R1）：在 3.2.json 注入未知顶层键
        Path r1NoteSnap = tempRoot.resolve("r1-extra-key");
        copyProgressRepositorySnapshot(repoRoot, r1NoteSnap, registeredCapNames);
        Path r1Note32 = r1NoteSnap.resolve("docs/delivery/3.2.json");
        ObjectNode r1Obj = (ObjectNode) objectMapper.readTree(Files.readString(r1Note32, StandardCharsets.UTF_8));
        r1Obj.put("unexpected_field", "bad");
        Files.writeString(
                r1Note32,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(r1Obj) + "\n",
                StandardCharsets.UTF_8
        );
        assertAllEndpointsFailWithExactIssues(r1NoteSnap, List.of(
                new ExpectedIssue("docs/delivery/3.2.json", "R1", "unexpected_field")
        ));

        // 4b. 试验引用不存在用例（单条 R4）：将 3.2.json 第一条试验改为 TC-LINK-999
        Path r4Snap = tempRoot.resolve("r4-missing-case");
        copyProgressRepositorySnapshot(repoRoot, r4Snap, registeredCapNames);
        Path r4Note32 = r4Snap.resolve("docs/delivery/3.2.json");
        ObjectNode r4Obj = (ObjectNode) objectMapper.readTree(Files.readString(r4Note32, StandardCharsets.UTF_8));
        ((ObjectNode) r4Obj.withArray("features").get(0).withArray("tryouts").get(0))
                .put("case", "TC-LINK-999");
        Files.writeString(
                r4Note32,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(r4Obj) + "\n",
                StandardCharsets.UTF_8
        );
        assertAllEndpointsFailWithExactIssues(r4Snap, List.of(
                new ExpectedIssue("docs/delivery/3.2.json", "R4", "TC-LINK-999")
        ));

        // 4c. 文档类功能引用不存在文件（单条 R7）：仅修改单份 0.2.json 的 F1.files
        Path r7Snap = tempRoot.resolve("r7-missing-file");
        copyProgressRepositorySnapshot(repoRoot, r7Snap, registeredCapNames);
        replaceDocumentFeatureFiles(
                r7Snap.resolve("docs/delivery/0.2.json"),
                "F1",
                List.of("docs/design/non-existent-r7-target.md")
        );
        assertAllEndpointsFailWithExactIssues(r7Snap, List.of(
                new ExpectedIssue("docs/delivery/0.2.json", "R7", "docs/design/non-existent-r7-target.md")
        ));

        // 5. 多规则同时违规与排序（R6 + R7 + R8 共 3 条）
        Path multiSnap = tempRoot.resolve("multi-r6-r7-r8");
        copyProgressRepositorySnapshot(repoRoot, multiSnap, registeredCapNames);
        Files.delete(multiSnap.resolve("docs/delivery/3.2.json"));
        replaceDocumentFeatureFiles(
                multiSnap.resolve("docs/delivery/0.2.json"),
                "F1",
                List.of("docs/design/non-existent-r7-target.md")
        );
        removeFileFromDocumentFeature(
                multiSnap.resolve("docs/delivery/3.0.json"),
                "F1",
                "server/src/test/resources/lang/TC-LINK.json"
        );
        assertAllEndpointsFailWithExactIssues(multiSnap, List.of(
                new ExpectedIssue("docs/delivery/", "R6", "link.check"),
                new ExpectedIssue("docs/delivery/0.2.json", "R7", "docs/design/non-existent-r7-target.md"),
                new ExpectedIssue("server/src/test/resources/lang/TC-LINK.json", "R8", "TC-LINK")
        ));
    }

    @Test
    void apiTokenAuthenticationProtectsAllThreeProgressEndpoints() throws Exception {
        securityProperties.setApiToken("progress-test-secret");

        List<String> endpoints = List.of(
                "/api/progress",
                "/api/progress/steps/1.1",
                "/api/progress/milestones/6",
                "/api/progress/capabilities"
        );

        for (String endpoint : endpoints) {
            mockMvc.perform(get(endpoint))
                    .andExpect(status().isUnauthorized());

            mockMvc.perform(get(endpoint)
                            .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "wrong-secret"))
                    .andExpect(status().isUnauthorized());

            mockMvc.perform(get(endpoint)
                            .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "progress-test-secret"))
                    .andExpect(status().isOk());

            mockMvc.perform(get(endpoint)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer progress-test-secret"))
                    .andExpect(status().isOk());
        }
    }

    private void assertAllEndpointsFailWithExactIssues(
            Path snapshotRoot,
            List<ExpectedIssue> expectedIssues
    ) throws Exception {
        progressProperties.setRepoRoot(snapshotRoot.toString());

        List<String> urls = List.of(
                "/api/progress",
                "/api/progress/steps/3.2",
                "/api/progress/steps/99.9",
                "/api/progress/milestones/6",
                "/api/progress/milestones/99",
                "/api/progress/capabilities"
        );

        for (String url : urls) {
            JsonNode err = performGetJson(url, 500);
            assertThat(fieldNamesOf(err))
                    .as("核对不通过时 %s 响应只能包含 error/message/issues 三键，绝不返回部分数据", url)
                    .isEqualTo(Set.of("error", "message", "issues"));
            assertThat(err.path("error").asText()).isEqualTo("PROGRESS_SOURCE_INVALID");
            assertThat(err.path("message").asText())
                    .isEqualTo("构建进度与交付说明核对未通过（共 " + expectedIssues.size() + " 处问题）");

            JsonNode issuesArray = err.path("issues");
            assertThat(issuesArray.isArray()).isTrue();
            assertThat(issuesArray).hasSize(expectedIssues.size());
            for (int i = 0; i < expectedIssues.size(); i++) {
                JsonNode actualIssue = issuesArray.get(i);
                ExpectedIssue exp = expectedIssues.get(i);
                assertThat(fieldNamesOf(actualIssue)).isEqualTo(Set.of("file", "rule", "message"));
                assertThat(actualIssue.path("file").asText()).isEqualTo(exp.file());
                assertThat(actualIssue.path("rule").asText()).isEqualTo(exp.rule());
                assertThat(actualIssue.path("message").asText()).contains(exp.messageSubstring());
            }
        }
    }

    private JsonNode performGetJson(String url, int expectedStatus) throws Exception {
        String content = mockMvc.perform(get(url))
                .andExpect(status().is(expectedStatus))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(content);
    }

    private void writeMinimalDocumentDeliveryNote(
            Path targetNoteFile,
            String stepId,
            String docRelFile
    ) throws IOException {
        ObjectNode note = objectMapper.createObjectNode();
        note.put("format", "baton-delivery/1");
        note.put("step", stepId);
        note.put("summary", "受控快照补齐步骤 " + stepId + " 最小合法交付说明");
        note.putArray("case_groups");
        ArrayNode features = note.putArray("features");
        ObjectNode f1 = features.addObject();
        f1.put("id", "F1");
        f1.put("kind", "document");
        f1.put("title", "受控快照最小交付文件");
        f1.put("description", "用于受控快照测试全步骤完成态的最小文档交付项。");
        f1.putArray("files").add(docRelFile);
        note.putArray("not_included");

        Files.writeString(
                targetNoteFile,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(note) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private void replaceDocumentFeatureFiles(
            Path deliveryNotePath,
            String featureId,
            List<String> newFiles
    ) throws IOException {
        ObjectNode root = (ObjectNode) objectMapper.readTree(
                Files.readString(deliveryNotePath, StandardCharsets.UTF_8)
        );
        boolean updated = false;
        for (JsonNode featureNode : root.withArray("features")) {
            if (featureId.equals(featureNode.path("id").asText())) {
                ArrayNode filesNode = ((ObjectNode) featureNode).putArray("files");
                newFiles.forEach(filesNode::add);
                updated = true;
                break;
            }
        }
        assertThat(updated).isTrue();
        Files.writeString(
                deliveryNotePath,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private void removeFileFromDocumentFeature(
            Path deliveryNotePath,
            String featureId,
            String targetFilePath
    ) throws IOException {
        ObjectNode root = (ObjectNode) objectMapper.readTree(
                Files.readString(deliveryNotePath, StandardCharsets.UTF_8)
        );
        boolean removed = false;
        for (JsonNode featureNode : root.withArray("features")) {
            if (featureId.equals(featureNode.path("id").asText())) {
                ArrayNode files = (ArrayNode) featureNode.get("files");
                for (int i = 0; i < files.size(); i++) {
                    if (targetFilePath.equals(files.get(i).asText())) {
                        files.remove(i);
                        removed = true;
                        break;
                    }
                }
                break;
            }
        }
        assertThat(removed).isTrue();
        Files.writeString(
                deliveryNotePath,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private static void copyProgressRepositorySnapshot(
            Path repoRoot,
            Path snapshotDir,
            Set<String> registeredCapabilities
    ) throws IOException {
        Files.createDirectories(snapshotDir);

        // 1. 复制 docs/ 下唯一的 implementation-plan-v*.md
        List<Path> planFiles = new ArrayList<>();
        try (Stream<Path> docsStream = Files.list(repoRoot.resolve("docs"))) {
            docsStream.forEach(entry -> {
                String name = entry.getFileName().toString();
                if (name.startsWith("implementation-plan-v")
                        && name.endsWith(".md")
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    planFiles.add(entry);
                }
            });
        }
        assertThat(planFiles).hasSize(1);
        copyRegularFile(planFiles.get(0), snapshotDir.resolve("docs").resolve(planFiles.get(0).getFileName()));

        // 2. 复制 docs/delivery/*.json
        Path srcDeliveryDir = repoRoot.resolve("docs/delivery");
        Path dstDeliveryDir = snapshotDir.resolve("docs/delivery");
        Files.createDirectories(dstDeliveryDir);
        try (Stream<Path> deliveryStream = Files.list(srcDeliveryDir)) {
            for (Path entry : deliveryStream.toList()) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".json") && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    copyRegularFile(entry, dstDeliveryDir.resolve(name));
                }
            }
        }

        // 3. 物化有效交付说明文档类功能 files 涉及的真实目录或普通文件
        DeliveryChecker.CheckReport sourceReport = DeliveryChecker.check(repoRoot, registeredCapabilities);
        assertThat(sourceReport.isValid())
                .withFailMessage(() -> "源仓库 R1–R8 必须通过：\n" + formatIssues(sourceReport.issues()))
                .isTrue();
        for (DeliveryNote note : sourceReport.validNotesByStep().values()) {
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() == DeliveryNote.FeatureKind.DOCUMENT) {
                    for (String relPath : feature.files()) {
                        if (relPath.endsWith("/")) {
                            String stripped = relPath.substring(0, relPath.length() - 1);
                            Files.createDirectories(snapshotDir.resolve(stripped));
                        } else {
                            copyRegularFile(repoRoot.resolve(relPath), snapshotDir.resolve(relPath));
                        }
                    }
                }
            }
        }

        // 4. 复制 server/src/test/resources/lang/TC-*.json 与已归档的 docs/milestones/stage-*.md 普通文件
        Path srcMilestonesDir = repoRoot.resolve("docs/milestones");
        if (Files.isDirectory(srcMilestonesDir, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(srcMilestonesDir)) {
            Path dstMilestonesDir = snapshotDir.resolve("docs/milestones");
            Files.createDirectories(dstMilestonesDir);
            try (Stream<Path> msStream = Files.list(srcMilestonesDir)) {
                for (Path entry : msStream.toList()) {
                    String name = entry.getFileName().toString();
                    if (name.startsWith("stage-")
                            && name.endsWith(".md")
                            && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isSymbolicLink(entry)) {
                        copyRegularFile(entry, dstMilestonesDir.resolve(name));
                    }
                }
            }
        }

        Path srcCaseDir = repoRoot.resolve("server/src/test/resources/lang");
        Path dstCaseDir = snapshotDir.resolve("server/src/test/resources/lang");
        Files.createDirectories(dstCaseDir);
        try (Stream<Path> caseStream = Files.list(srcCaseDir)) {
            for (Path entry : caseStream.toList()) {
                String name = entry.getFileName().toString();
                if (name.startsWith("TC-")
                        && name.endsWith(".json")
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    copyRegularFile(entry, dstCaseDir.resolve(name));
                }
            }
        }
    }

    private static void copyRegularFile(Path srcFile, Path dstFile) throws IOException {
        assertThat(Files.isRegularFile(srcFile, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(srcFile))
                .as("源文件应为非符号链接的普通文件: %s", srcFile)
                .isTrue();
        Files.createDirectories(dstFile.getParent());
        Files.copy(srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void deleteFlatDirectory(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path child : stream.toList()) {
                Files.delete(child);
            }
        }
        Files.delete(dir);
    }

    private static void deletePlanFilesInDocs(Path docsDir) throws IOException {
        try (Stream<Path> stream = Files.list(docsDir)) {
            for (Path entry : stream.toList()) {
                String name = entry.getFileName().toString();
                if (name.startsWith("implementation-plan-v") && name.endsWith(".md")) {
                    Files.delete(entry);
                }
            }
        }
    }

    private static Set<String> fieldNamesOf(JsonNode obj) {
        Set<String> names = new LinkedHashSet<>();
        obj.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> toStringList(JsonNode arrayNode) {
        List<String> out = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            out.add(item.asText());
        }
        return out;
    }

    private static JsonNode findStageByKey(JsonNode overview, String stageKey) {
        for (JsonNode stage : overview.path("stages")) {
            if (stageKey.equals(stage.path("key").asText())) {
                return stage;
            }
        }
        throw new AssertionError("未找到阶段: " + stageKey);
    }

    private static JsonNode findStepInStage(JsonNode stageNode, String stepId) {
        for (JsonNode step : stageNode.path("steps")) {
            if (stepId.equals(step.path("step").asText())) {
                return step;
            }
        }
        throw new AssertionError("未找到步骤: " + stepId);
    }

    private static void assertZeroCaseCounts(JsonNode countsNode) {
        assertCaseCounts(countsNode, 0, 0, 0, 0);
    }

    private static void assertCaseCounts(JsonNode countsNode, int total, int executed, int passed, int failed) {
        assertThat(fieldNamesOf(countsNode)).isEqualTo(Set.of("total", "executed", "passed", "failed"));
        assertThat(countsNode.path("total").asInt()).isEqualTo(total);
        assertThat(countsNode.path("executed").asInt()).isEqualTo(executed);
        assertThat(countsNode.path("passed").asInt()).isEqualTo(passed);
        assertThat(countsNode.path("failed").asInt()).isEqualTo(failed);
    }

    private static String formatIssues(List<ProgressIssue> issues) {
        return issues.stream()
                .map(i -> "[" + i.rule() + "] " + i.file() + " -> " + i.message())
                .collect(Collectors.joining("\n"));
    }

    private record ExpectedIssue(String file, String rule, String messageSubstring) {
    }
}
