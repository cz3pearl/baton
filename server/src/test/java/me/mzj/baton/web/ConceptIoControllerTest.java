package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import me.mzj.baton.concept.ConceptCatalog;
import me.mzj.baton.concept.ConceptDefinition;
import me.mzj.baton.concept.ConceptDefinitionRepository;
import me.mzj.baton.concept.ConceptFixtures;
import me.mzj.baton.concept.ConceptKey;
import me.mzj.baton.concept.ConceptSubmission;
import me.mzj.baton.concept.ConceptVersion;
import me.mzj.baton.concept.ConceptVersionService;
import me.mzj.baton.concept.ConceptVersionService.FieldChange;
import me.mzj.baton.concept.DescribedElement;
import me.mzj.baton.concept.Element;
import me.mzj.baton.concept.ElementKey;
import me.mzj.baton.concept.LinkedElement;
import me.mzj.baton.concept.io.ChildConceptRef;
import me.mzj.baton.concept.io.ConceptEntry;
import me.mzj.baton.concept.io.ConceptExportService;
import me.mzj.baton.concept.io.ConceptImportService;
import me.mzj.baton.concept.io.ConceptImportService.ConceptImportOutcomeView;
import me.mzj.baton.concept.io.ConceptImportService.ConceptImportResult;
import me.mzj.baton.concept.io.ConceptImportService.ImportIssueView;
import me.mzj.baton.concept.io.ConceptPackage;
import me.mzj.baton.concept.io.DescribedElementEntry;
import me.mzj.baton.concept.io.ElementEntry;
import me.mzj.baton.concept.io.LinkedElementEntry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ConceptIoControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConceptDefinitionRepository repository;

    @Autowired
    private ConceptVersionService versionService;

    @Test
    void exportAllContainsGoalAndEffectWithExpectedStructureInstructionsAndRoundTripConsistency() throws Exception {
        String today = LocalDate.now().toString();
        String json = mockMvc.perform(get("/api/concept-io/export"))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        containsString("attachment; filename=\"baton-concepts-" + today + ".json\"")
                ))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("application/json")))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("UTF-8")))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        // Indented pretty JSON with unescaped Chinese text
        assertThat(json).contains("\n  \"format\": \"baton-concepts/1\"");
        assertThat(json).contains("\"目标\"").contains("\"作用\"");
        assertThat(json).doesNotContain("\\u76ee\\u6807");

        // Verify raw JSON element shapes omit irrelevant fields cleanly
        JsonNode rootNode = objectMapper.readTree(json);
        JsonNode goalElementsNode = rootNode.path("concepts").get(0).path("elements");
        JsonNode beneficiaryNode = goalElementsNode.get(0);
        assertThat(beneficiaryNode.path("kind").asText()).isEqualTo("DESCRIBED");
        assertThat(beneficiaryNode.has("child")).isFalse();

        JsonNode effectLinkNode = goalElementsNode.get(2);
        assertThat(effectLinkNode.path("kind").asText()).isEqualTo("LINKED");
        assertThat(effectLinkNode.has("description")).isFalse();
        assertThat(effectLinkNode.has("criterion")).isFalse();
        assertThat(effectLinkNode.has("termination")).isFalse();
        assertThat(effectLinkNode.path("child").path("concept").asText()).isEqualTo("effect");
        assertThat(effectLinkNode.path("child").path("version").asInt()).isEqualTo(1);

        // Read back with Jackson into ConceptPackage (both Spring ObjectMapper and plain ObjectMapper)
        ConceptPackage pkg = new ObjectMapper().readValue(json, ConceptPackage.class);
        assertThat(pkg.format()).isEqualTo("baton-concepts/1");
        assertThat(pkg.exportedAt()).isNotBlank();

        String expectedInstructions = new ClassPathResource(ConceptExportService.INSTRUCTIONS_RESOURCE_PATH)
                .getContentAsString(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .stripTrailing();
        assertThat(pkg.instructions()).isEqualTo(expectedInstructions);

        assertThat(pkg.concepts()).extracting(ConceptEntry::key).containsExactly("goal", "effect");
        assertThat(pkg.concepts()).extracting(ConceptEntry::baseVersion).containsExactly(1, 1);
        assertThat(pkg.concepts()).extracting(ConceptEntry::changeNote).containsExactly("", "");

        // Verify every deserialized field matches the database catalog
        ConceptCatalog dbCatalog = repository.loadCatalog();
        for (ConceptEntry entry : pkg.concepts()) {
            ConceptKey key = new ConceptKey(entry.key());
            ConceptDefinition dbDef = dbCatalog.find(key, entry.baseVersion()).orElseThrow();
            assertEntryMatchesDefinition(entry, dbDef);
        }

        // Specifically verify goal's effect element is LinkedElementEntry(effect, 1)
        ConceptEntry goalEntry = pkg.concepts().get(0);
        ElementEntry goalEffectElem = goalEntry.elements().stream()
                .filter(e -> "effect".equals(e.key()))
                .findFirst()
                .orElseThrow();
        assertThat(goalEffectElem).isEqualTo(new LinkedElementEntry(
                "effect",
                "作用",
                "LINKED",
                new ChildConceptRef("effect", 1)
        ));
    }

    @Test
    void exportSingleConceptIncludesReachableLatestConceptsWhilePreservingPinnedLinkVersion() throws Exception {
        // 1. Exporting effect includes only effect
        String effectJson = mockMvc.perform(get("/api/concept-io/export").param("concept", "effect"))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        containsString("baton-concepts-effect-")
                ))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        ConceptPackage effectPkg = objectMapper.readValue(effectJson, ConceptPackage.class);
        assertThat(effectPkg.concepts()).extracting(ConceptEntry::key).containsExactly("effect");

        // 2. Exporting goal includes goal and reachable effect
        String goalJson = mockMvc.perform(get("/api/concept-io/export").param("concept", "goal"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        ConceptPackage goalPkg = objectMapper.readValue(goalJson, ConceptPackage.class);
        assertThat(goalPkg.concepts()).extracting(ConceptEntry::key).containsExactly("goal", "effect");

        // 3. Advance effect to v2 without updating goal v1:
        //    exporting goal should export goal v1 (whose link version remains 1) + effect v2 (latest)
        ConceptDefinition effectV1 = ConceptFixtures.effectDefinition();
        DescribedElement oldCurrent = (DescribedElement) effectV1.elements().get(0);
        ConceptSubmission effectV2Sub = new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                effectV1.name(),
                1,
                "升级作用到v2以测试导出版本规则",
                effectV1.template(),
                List.of(
                        new DescribedElement(
                                oldCurrent.key(),
                                oldCurrent.name(),
                                oldCurrent.description(),
                                "可核查的事实记录",
                                oldCurrent.termination()
                        ),
                        (DescribedElement) effectV1.elements().get(1)
                )
        );
        assertThat(versionService.submit(List.of(effectV2Sub), false).succeeded()).isTrue();

        String goalAfterEffectV2Json = mockMvc.perform(get("/api/concept-io/export").param("concept", "goal"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        ConceptPackage afterPkg = objectMapper.readValue(goalAfterEffectV2Json, ConceptPackage.class);
        assertThat(afterPkg.concepts()).hasSize(2);
        ConceptEntry exportedGoal = afterPkg.concepts().get(0);
        ConceptEntry exportedEffect = afterPkg.concepts().get(1);
        assertThat(exportedGoal.key()).isEqualTo("goal");
        assertThat(exportedGoal.baseVersion()).isEqualTo(1);
        assertThat(exportedEffect.key()).isEqualTo("effect");
        assertThat(exportedEffect.baseVersion()).isEqualTo(2);

        LinkedElementEntry pinnedLink = (LinkedElementEntry) exportedGoal.elements().stream()
                .filter(e -> "effect".equals(e.key()))
                .findFirst()
                .orElseThrow();
        assertThat(pinnedLink.child()).isEqualTo(new ChildConceptRef("effect", 1));

        // 4. Unknown concept returns 404
        mockMvc.perform(get("/api/concept-io/export").param("concept", "unknown_concept"))
                .andExpect(status().isNotFound());
    }

    @Test
    void aiPackContainsInstructionsJsonCodeBlockAndTrailingMyRequestLineInOrder() throws Exception {
        String pack = mockMvc.perform(get("/api/concept-io/ai-pack"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("text/plain")))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("UTF-8")))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        String expectedInstructions = new ClassPathResource(ConceptExportService.INSTRUCTIONS_RESOURCE_PATH)
                .getContentAsString(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .stripTrailing();

        int idxInstructions = pack.indexOf(expectedInstructions);
        int idxHeader = pack.indexOf("当前的概念定义如下：");
        int idxFenceStart = pack.indexOf("```json\n");
        int idxFenceEnd = pack.lastIndexOf("\n```");
        String myRequestLine = "我的要求：（在这里写下你想让 AI 做什么）";
        int idxRequestLine = pack.lastIndexOf(myRequestLine);

        assertThat(idxInstructions).isZero();
        assertThat(idxHeader).isGreaterThan(expectedInstructions.length());
        assertThat(idxFenceStart).isGreaterThan(idxHeader);
        assertThat(idxFenceEnd).isGreaterThan(idxFenceStart);
        assertThat(idxRequestLine).isGreaterThan(idxFenceEnd);
        assertThat(pack).endsWith("\n" + myRequestLine);

        String embeddedJson = pack.substring(idxFenceStart + "```json\n".length(), idxFenceEnd);
        ConceptPackage embeddedPkg = objectMapper.readValue(embeddedJson, ConceptPackage.class);
        assertThat(embeddedPkg.format()).isEqualTo("baton-concepts/1");
        assertThat(embeddedPkg.concepts()).extracting(ConceptEntry::key).containsExactly("goal", "effect");

        // Scoped ai-pack with concept=effect only embeds effect
        String effectPack = mockMvc.perform(get("/api/concept-io/ai-pack").param("concept", "effect"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        int effStart = effectPack.indexOf("```json\n") + "```json\n".length();
        int effEnd = effectPack.lastIndexOf("\n```");
        ConceptPackage effPkg = objectMapper.readValue(effectPack.substring(effStart, effEnd), ConceptPackage.class);
        assertThat(effPkg.concepts()).extracting(ConceptEntry::key).containsExactly("effect");
    }

    @Test
    void importingExportedJsonUnchangedReportsAllUnchangedWithoutCreatingVersions() throws Exception {
        String exportedJson = exportJsonViaApi(null);

        ConceptImportResult previewResult = postImport("/api/concept-io/import/preview", exportedJson, 200);
        assertThat(previewResult.succeeded()).isTrue();
        assertThat(previewResult.issues()).isEmpty();
        assertThat(previewResult.issuesText()).isEmpty();
        assertThat(previewResult.outcomes()).hasSize(2);
        assertThat(previewResult.outcomes())
                .extracting(
                        ConceptImportOutcomeView::conceptKey,
                        ConceptImportOutcomeView::action,
                        ConceptImportOutcomeView::summary
                )
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("goal", "UNCHANGED", "无变化"),
                        org.assertj.core.groups.Tuple.tuple("effect", "UNCHANGED", "无变化")
                );

        ConceptImportResult confirmResult = postImport("/api/concept-io/import", exportedJson, 200);
        assertThat(confirmResult).isEqualTo(previewResult);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
    }

    @Test
    void modifyingEffectCriterionShowsFieldOldAndNewValuesInPreviewAndCreatesEffectV2OnConfirm() throws Exception {
        String effectJson = exportJsonViaApi("effect");
        ObjectNode root = (ObjectNode) objectMapper.readTree(effectJson);
        ObjectNode effectNode = (ObjectNode) root.withArray("concepts").get(0);
        effectNode.put("changeNote", "细化现状要素的核查判据");
        // Deliberately tamper with ignored fields to verify they are ignored
        root.put("instructions", "篡改后的说明应被忽略");
        root.put("exportedAt", "not-a-timestamp");
        effectNode.put("renderedSentence", "只读定义句应被忽略");

        ObjectNode currentStateNode = (ObjectNode) effectNode.withArray("elements").get(0);
        String oldCriterion = currentStateNode.path("criterion").asText();
        String newCriterion = "只写可核查的客观事实与基线数据，不带评价词";
        currentStateNode.put("criterion", newCriterion);

        String modifiedPayload = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);

        ConceptImportResult preview = postImport("/api/concept-io/import/preview", modifiedPayload, 200);
        assertThat(preview.succeeded()).isTrue();
        assertThat(preview.outcomes()).hasSize(1);
        ConceptImportOutcomeView previewOutcome = preview.outcomes().getFirst();
        assertThat(previewOutcome.conceptKey()).isEqualTo("effect");
        assertThat(previewOutcome.action()).isEqualTo("UPDATED");
        assertThat(previewOutcome.versionNo()).isEqualTo(2);
        assertThat(previewOutcome.summary()).isEqualTo("生成 v2");
        assertThat(previewOutcome.addedElements()).isEmpty();
        assertThat(previewOutcome.removedElements()).isEmpty();
        assertThat(previewOutcome.modifiedElements()).singleElement().satisfies(mod -> {
            assertThat(mod.elementKey()).isEqualTo("current_state");
            assertThat(mod.elementName()).isEqualTo("现状");
            assertThat(mod.changes()).containsExactly(
                    new FieldChange("criterion", oldCriterion, newCriterion)
            );
        });

        // Preview is dryRun=true: database must remain at v1
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);

        ConceptImportResult confirmed = postImport("/api/concept-io/import", modifiedPayload, 200);
        assertThat(confirmed).isEqualTo(preview);

        List<ConceptVersion> versions = repository.listVersions(ConceptFixtures.EFFECT_KEY);
        assertThat(versions).extracting(ConceptVersion::versionNo).containsExactly(1, 2);
        ConceptVersion v2 = versions.get(1);
        assertThat(v2.changeNote()).isEqualTo("细化现状要素的核查判据");
        DescribedElement currentStateV2 = (DescribedElement) v2.content()
                .findElement(new ElementKey("current_state"))
                .orElseThrow();
        assertThat(currentStateV2.criterion()).isEqualTo(newCriterion);
    }

    @Test
    void externalAiReplyWithSurroundingProseAndJsonCodeFenceParsesAccurately() throws Exception {
        String effectJson = exportJsonViaApi("effect");
        ObjectNode root = (ObjectNode) objectMapper.readTree(effectJson);
        ObjectNode effectNode = (ObjectNode) root.withArray("concepts").get(0);
        effectNode.put("changeNote", "外部 AI 优化期望要素判据");
        ObjectNode expectedStateNode = (ObjectNode) effectNode.withArray("elements").get(1);
        expectedStateNode.put("criterion", "有明确的量化目标与观测口径，且与现状口径一致");

        String aiReplyWithFence = """
                好的！我已经根据你的要求审视了「作用」(effect) 概念（注：说明文字里即使出现 {示例花括号} 也不应干扰提取）：

                ```json
                %s
                ```

                如果你还需要继续拆解下一层，我们可以再给出另一个代码块：
                ```json
                {"format": "should-not-pick-second-block"}
                ```
                """.formatted(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root));

        ConceptImportResult preview = postImport("/api/concept-io/import/preview", aiReplyWithFence, 200);
        assertThat(preview.succeeded()).isTrue();
        assertThat(preview.outcomes()).singleElement().satisfies(o -> {
            assertThat(o.conceptKey()).isEqualTo("effect");
            assertThat(o.summary()).isEqualTo("生成 v2");
        });

        // Also verify surrounding prose without markdown fence (brace-matching fallback)
        String aiReplyWithoutFence = "下面是更新后的完整定义 JSON：\n"
                + objectMapper.writeValueAsString(root)
                + "\n以上已完成修改。";
        ConceptImportResult confirm = postImport("/api/concept-io/import", aiReplyWithoutFence, 200);
        assertThat(confirm.succeeded()).isTrue();
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(2);
    }

    @Test
    void addingNewScenarioConceptAndLinkingGoalScenarioWithoutVersionCreatesScenarioV1AndGoalV2() throws Exception {
        String exportedAll = exportJsonViaApi(null);
        ObjectNode root = (ObjectNode) objectMapper.readTree(exportedAll);
        ArrayNode conceptsArray = root.withArray("concepts");

        // Update goal (concepts[0]): changeNote + switch "scenario" element to LINKED without version
        ObjectNode goalNode = (ObjectNode) conceptsArray.get(0);
        goalNode.put("changeNote", "将场景要素拆解为独立的下层概念 scenario");
        ArrayNode goalElements = goalNode.withArray("elements");
        for (int i = 0; i < goalElements.size(); i++) {
            ObjectNode elem = (ObjectNode) goalElements.get(i);
            if ("scenario".equals(elem.path("key").asText())) {
                elem.removeAll();
                elem.put("key", "scenario");
                elem.put("name", "场景");
                elem.put("kind", "LINKED");
                ObjectNode child = elem.putObject("child");
                child.put("concept", "scenario");
            }
        }

        // Append new concept scenario (baseVersion: null)
        ObjectNode scenarioNode = conceptsArray.addObject();
        scenarioNode.put("key", "scenario");
        scenarioNode.put("name", "场景");
        scenarioNode.putNull("baseVersion");
        scenarioNode.put("changeNote", "");
        scenarioNode.put("template", "在{trigger}发生时执行{activity}。");
        ArrayNode scenarioElements = scenarioNode.putArray("elements");
        ObjectNode triggerElem = scenarioElements.addObject();
        triggerElem.put("key", "trigger");
        triggerElem.put("name", "触发条件");
        triggerElem.put("kind", "DESCRIBED");
        triggerElem.put("description", "引发该情境的前置条件");
        triggerElem.put("criterion", "能够观察到何时触发");
        triggerElem.put("termination", "LEAF");
        ObjectNode activityElem = scenarioElements.addObject();
        activityElem.put("key", "activity");
        activityElem.put("name", "核心活动");
        activityElem.put("kind", "DESCRIBED");
        activityElem.put("description", "当事人在该情境下执行的动作");
        activityElem.put("criterion", "动作过程可重现");
        activityElem.put("termination", "LEAF");

        String payload = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);

        ConceptImportResult preview = postImport("/api/concept-io/import/preview", payload, 200);
        assertThat(preview.succeeded()).isTrue();
        assertThat(preview.outcomes()).hasSize(3);

        ConceptImportOutcomeView goalOutcome = preview.outcomes().get(0);
        assertThat(goalOutcome.conceptKey()).isEqualTo("goal");
        assertThat(goalOutcome.action()).isEqualTo("UPDATED");
        assertThat(goalOutcome.versionNo()).isEqualTo(2);
        assertThat(goalOutcome.summary()).isEqualTo("生成 v2");
        assertThat(goalOutcome.modifiedElements()).singleElement().satisfies(mod -> {
            assertThat(mod.elementKey()).isEqualTo("scenario");
            assertThat(mod.changes()).contains(
                    new FieldChange("kind", "DESCRIBED", "LINKED"),
                    new FieldChange("childConcept", null, "scenario"),
                    new FieldChange("childVersion", null, "1")
            );
        });

        ConceptImportOutcomeView effectOutcome = preview.outcomes().get(1);
        assertThat(effectOutcome.conceptKey()).isEqualTo("effect");
        assertThat(effectOutcome.summary()).isEqualTo("无变化");

        ConceptImportOutcomeView scenarioOutcome = preview.outcomes().get(2);
        assertThat(scenarioOutcome.conceptKey()).isEqualTo("scenario");
        assertThat(scenarioOutcome.action()).isEqualTo("CREATED");
        assertThat(scenarioOutcome.versionNo()).isEqualTo(1);
        assertThat(scenarioOutcome.summary()).isEqualTo("新建 v1");
        assertThat(scenarioOutcome.addedElements()).containsExactly("trigger", "activity");

        // Confirm import and verify DB state
        ConceptImportResult confirmed = postImport("/api/concept-io/import", payload, 200);
        assertThat(confirmed.succeeded()).isTrue();
        assertThat(repository.findVersion(new ConceptKey("scenario"), 1)).isPresent();
        ConceptVersion goalV2 = repository.findVersion(ConceptFixtures.GOAL_KEY, 2).orElseThrow();
        LinkedElement scenarioLink = (LinkedElement) goalV2.content()
                .findElement(new ElementKey("scenario"))
                .orElseThrow();
        assertThat(scenarioLink.childConcept()).isEqualTo(new ConceptKey("scenario"));
        assertThat(scenarioLink.childVersion()).isEqualTo(1);
    }

    @Test
    void invalidFormatIllegalTerminationIncompleteJsonAndMissingBaseVersionReturnLocatedIssuesWithoutWriting()
            throws Exception {
        String baseExport = exportJsonViaApi(null);

        // 1. Wrong format
        ObjectNode badFormatRoot = (ObjectNode) objectMapper.readTree(baseExport);
        badFormatRoot.put("format", "baton-concepts/99");
        String badFormatText = objectMapper.writeValueAsString(badFormatRoot);

        ConceptImportResult badFormatRes = postImport("/api/concept-io/import", badFormatText, 400);
        assertThat(badFormatRes.succeeded()).isFalse();
        assertThat(badFormatRes.issues()).anySatisfy(iss -> {
            assertThat(iss.type()).isEqualTo(ConceptImportService.TYPE_FORMAT);
            assertThat(iss.location()).isEqualTo("format");
            assertThat(iss.message()).contains("baton-concepts/1");
        });
        assertThat(badFormatRes.issuesText()).startsWith(ConceptImportService.ISSUES_TEXT_HEADER + "\n1. ");

        // 2. Illegal termination on concepts[1](effect).elements[0](current_state).termination
        ObjectNode badTermRoot = (ObjectNode) objectMapper.readTree(baseExport);
        ObjectNode effectCurrentState = (ObjectNode) badTermRoot
                .withArray("concepts")
                .get(1)
                .withArray("elements")
                .get(0);
        effectCurrentState.put("termination", "INVALID_STATUS");
        String badTermText = objectMapper.writeValueAsString(badTermRoot);

        ConceptImportResult badTermPreview = postImport("/api/concept-io/import/preview", badTermText, 200);
        assertThat(badTermPreview.succeeded()).isFalse();
        assertThat(badTermPreview.issues()).singleElement().satisfies(iss -> {
            assertThat(iss.type()).isEqualTo(ConceptImportService.TYPE_FORMAT);
            assertThat(iss.location()).isEqualTo("concepts[1](effect).elements[0](current_state).termination");
            assertThat(iss.conceptKey()).isEqualTo("effect");
            assertThat(iss.elementKey()).isEqualTo("current_state");
        });
        assertThat(badTermPreview.issuesText())
                .startsWith(ConceptImportService.ISSUES_TEXT_HEADER)
                .contains("concepts[1](effect).elements[0](current_state).termination");
        assertThat(postImport("/api/concept-io/import", badTermText, 400).succeeded()).isFalse();

        // 3. Incomplete JSON (both raw truncated braces and truncated ```json block)
        String truncatedRaw = baseExport.substring(0, baseExport.length() / 2);
        ConceptImportResult truncatedRawRes = postImport("/api/concept-io/import", truncatedRaw, 400);
        assertThat(truncatedRawRes.succeeded()).isFalse();
        assertThat(truncatedRawRes.issues()).singleElement().satisfies(iss -> {
            assertThat(iss.type()).isEqualTo(ConceptImportService.TYPE_FORMAT);
            assertThat(iss.location()).isNotBlank();
        });

        String truncatedFence = "AI 输出被截断：\n```json\n" + truncatedRaw;
        ConceptImportResult truncatedFenceRes = postImport("/api/concept-io/import/preview", truncatedFence, 200);
        assertThat(truncatedFenceRes.succeeded()).isFalse();
        assertThat(truncatedFenceRes.issues()).singleElement().satisfies(iss -> {
            assertThat(iss.type()).isEqualTo(ConceptImportService.TYPE_FORMAT);
            assertThat(iss.location()).contains("JSON(");
        });

        // 4. Existing concept (effect) missing baseVersion
        ObjectNode missingBaseRoot = (ObjectNode) objectMapper.readTree(baseExport);
        ObjectNode effectConceptNode = (ObjectNode) missingBaseRoot.withArray("concepts").get(1);
        effectConceptNode.putNull("baseVersion");
        String missingBaseText = objectMapper.writeValueAsString(missingBaseRoot);

        ConceptImportResult missingBaseRes = postImport("/api/concept-io/import", missingBaseText, 400);
        assertThat(missingBaseRes.succeeded()).isFalse();
        assertThat(missingBaseRes.issues()).singleElement().satisfies(iss -> {
            assertThat(iss.type()).isEqualTo(ConceptImportService.TYPE_MISSING_BASE_VERSION);
            assertThat(iss.location()).isEqualTo("concepts[1](effect).baseVersion");
            assertThat(iss.conceptKey()).isEqualTo("effect");
            assertThat(iss.message()).contains("baseVersion");
        });
        assertThat(missingBaseRes.issuesText())
                .startsWith(ConceptImportService.ISSUES_TEXT_HEADER)
                .contains("[缺少 baseVersion] concepts[1](effect).baseVersion");

        // Verify nothing was written across all failure cases
        assertThat(repository.listAllConcepts()).hasSize(2);
        assertThat(repository.listVersions(ConceptFixtures.GOAL_KEY)).hasSize(1);
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(1);
    }

    @Test
    void concurrentSaveBetweenPreviewAndConfirmReportsConflictOnConfirmAndWritesNothing() throws Exception {
        String effectJson = exportJsonViaApi("effect");
        ObjectNode root = (ObjectNode) objectMapper.readTree(effectJson);
        ObjectNode effectNode = (ObjectNode) root.withArray("concepts").get(0);
        effectNode.put("changeNote", "导入者的修改说明");
        ((ObjectNode) effectNode.withArray("elements").get(0))
                .put("criterion", "导入者基于 v1 修改的现状判据");
        String importText = objectMapper.writeValueAsString(root);

        // 1. Preview succeeds while effect is still at v1
        ConceptImportResult preview = postImport("/api/concept-io/import/preview", importText, 200);
        assertThat(preview.succeeded()).isTrue();
        assertThat(preview.outcomes().getFirst().summary()).isEqualTo("生成 v2");

        // 2. Someone else saves effect v2 before confirm
        ConceptDefinition baseEffect = ConceptFixtures.effectDefinition();
        DescribedElement oldCurrent = (DescribedElement) baseEffect.elements().get(0);
        ConceptSubmission concurrentSave = new ConceptSubmission(
                ConceptFixtures.EFFECT_KEY,
                baseEffect.name(),
                1,
                "他人抢先保存的 v2",
                baseEffect.template(),
                List.of(
                        new DescribedElement(
                                oldCurrent.key(),
                                oldCurrent.name(),
                                oldCurrent.description(),
                                "他人抢先写入的判据",
                                oldCurrent.termination()
                        ),
                        (DescribedElement) baseEffect.elements().get(1)
                )
        );
        assertThat(versionService.submit(List.of(concurrentSave), false).succeeded()).isTrue();
        assertThat(repository.listVersions(ConceptFixtures.EFFECT_KEY)).hasSize(2);

        // 3. Now confirm import with the stale baseVersion=1 payload -> 409 Conflict, writes nothing
        ConceptImportResult confirmConflict = postImport("/api/concept-io/import", importText, 409);
        assertThat(confirmConflict.succeeded()).isFalse();
        assertThat(confirmConflict.outcomes()).isEmpty();
        assertThat(confirmConflict.issues()).singleElement().satisfies((ImportIssueView iss) -> {
            assertThat(iss.type()).isEqualTo("CONFLICT");
            assertThat(iss.location()).isEqualTo("concepts[0](effect).baseVersion");
            assertThat(iss.conceptKey()).isEqualTo("effect");
            assertThat(iss.message()).contains("v1").contains("v2");
        });
        assertThat(confirmConflict.issuesText()).startsWith(ConceptImportService.ISSUES_TEXT_HEADER);

        List<ConceptVersion> versionsAfter = repository.listVersions(ConceptFixtures.EFFECT_KEY);
        assertThat(versionsAfter).hasSize(2);
        assertThat(versionsAfter.get(1).changeNote()).isEqualTo("他人抢先保存的 v2");
    }

    private String exportJsonViaApi(String concept) throws Exception {
        var reqBuilder = get("/api/concept-io/export");
        if (concept != null) {
            reqBuilder = reqBuilder.param("concept", concept);
        }
        return mockMvc.perform(reqBuilder)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    private ConceptImportResult postImport(String endpoint, String rawText, int expectedStatus) throws Exception {
        String requestJson = objectMapper.writeValueAsString(Map.of("text", rawText));
        String respBody = mockMvc.perform(post(endpoint)
                        .contentType(MediaType.APPLICATION_JSON)
                        .characterEncoding(StandardCharsets.UTF_8)
                        .content(requestJson))
                .andExpect(status().is(expectedStatus))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readValue(respBody, ConceptImportResult.class);
    }

    private static void assertEntryMatchesDefinition(ConceptEntry entry, ConceptDefinition dbDef) {
        assertThat(entry.key()).isEqualTo(dbDef.key().value());
        assertThat(entry.name()).isEqualTo(dbDef.name());
        assertThat(entry.template()).isEqualTo(dbDef.template());
        assertThat(entry.renderedSentence()).isEqualTo(dbDef.renderSentence());
        assertThat(entry.elements()).hasSize(dbDef.elements().size());

        for (int i = 0; i < dbDef.elements().size(); i++) {
            Element dbElem = dbDef.elements().get(i);
            ElementEntry ioElem = entry.elements().get(i);
            switch (dbElem) {
                case DescribedElement d -> assertThat(ioElem).isEqualTo(new DescribedElementEntry(
                        d.key().value(),
                        d.name(),
                        "DESCRIBED",
                        d.description(),
                        d.criterion(),
                        d.termination()
                ));
                case LinkedElement l -> assertThat(ioElem).isEqualTo(new LinkedElementEntry(
                        l.key().value(),
                        l.name(),
                        "LINKED",
                        new ChildConceptRef(l.childConcept().value(), l.childVersion())
                ));
            }
        }
    }
}
