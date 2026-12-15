package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import me.mzj.baton.concept.ConceptCatalog;
import me.mzj.baton.concept.ConceptDefinition;
import me.mzj.baton.concept.ConceptDefinitionRepository;
import me.mzj.baton.concept.ConceptFixtures;
import me.mzj.baton.concept.ConceptKey;
import me.mzj.baton.concept.ConceptSubmission;
import me.mzj.baton.concept.ConceptVersionService;
import me.mzj.baton.concept.DescribedElement;
import me.mzj.baton.concept.Element;
import me.mzj.baton.concept.LinkedElement;
import me.mzj.baton.concept.io.ChildConceptRef;
import me.mzj.baton.concept.io.ConceptEntry;
import me.mzj.baton.concept.io.ConceptExportService;
import me.mzj.baton.concept.io.ConceptImportService;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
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

    @Autowired
    private JdbcClient jdbcClient;

    @MockitoSpyBean
    private ConceptExportService conceptExportService;

    @MockitoSpyBean
    private ConceptImportService conceptImportService;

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
    void disabledAiPackAndImportEndpointsReturn410GoneAndKeepConceptTablesUnchanged() throws Exception {
        String exportedEffect = mockMvc.perform(get("/api/concept-io/export").param("concept", "effect"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        ObjectNode modifiedRoot = (ObjectNode) objectMapper.readTree(exportedEffect);
        ObjectNode effectNode = (ObjectNode) modifiedRoot.withArray("concepts").get(0);
        effectNode.put("changeNote", "尝试通过已关闭导入接口升版");
        ((ObjectNode) effectNode.withArray("elements").get(0))
                .put("criterion", "尝试修改判据");
        String validImportPayload = objectMapper.writeValueAsString(
                Map.of("text", objectMapper.writeValueAsString(modifiedRoot))
        );

        long defBefore = countTable("concept_definition");
        long verBefore = countTable("concept_version");
        long elemBefore = countTable("concept_element");

        // 1. GET /api/concept-io/ai-pack (with & without concept query param)
        JsonNode aiAllErr = assertRejectedWith410(
                get("/api/concept-io/ai-pack").header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-210-aipack"),
                "/api/concept-io/ai-pack"
        );
        assertThat(aiAllErr.get("requestId").asText()).isEqualTo("req-210-aipack");

        assertRejectedWith410(
                get("/api/concept-io/ai-pack").param("concept", "effect"),
                "/api/concept-io/ai-pack"
        );

        // 2. POST /api/concept-io/import/preview (valid payload, empty body, malformed JSON)
        assertRejectedWith410(
                post("/api/concept-io/import/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .characterEncoding(StandardCharsets.UTF_8)
                        .content(validImportPayload),
                "/api/concept-io/import/preview"
        );
        assertRejectedWith410(
                post("/api/concept-io/import/preview"),
                "/api/concept-io/import/preview"
        );
        assertRejectedWith410(
                post("/api/concept-io/import/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"),
                "/api/concept-io/import/preview"
        );

        // 3. POST /api/concept-io/import (valid payload, empty body, malformed JSON)
        assertRejectedWith410(
                post("/api/concept-io/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .characterEncoding(StandardCharsets.UTF_8)
                        .content(validImportPayload),
                "/api/concept-io/import"
        );
        assertRejectedWith410(
                post("/api/concept-io/import"),
                "/api/concept-io/import"
        );
        assertRejectedWith410(
                post("/api/concept-io/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"),
                "/api/concept-io/import"
        );

        // Old import service & buildAiPromptPack must never be invoked
        verifyNoInteractions(conceptImportService);
        verify(conceptExportService, never()).buildAiPromptPack(any());

        // All three concept_* table counts must remain strictly unchanged
        assertThat(countTable("concept_definition")).isEqualTo(defBefore);
        assertThat(countTable("concept_version")).isEqualTo(verBefore);
        assertThat(countTable("concept_element")).isEqualTo(elemBefore);
    }

    private long countTable(String tableName) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + tableName)
                .query(Long.class)
                .single();
    }

    private JsonNode assertRejectedWith410(RequestBuilder requestBuilder, String expectedPath) throws Exception {
        String bodyText = mockMvc.perform(requestBuilder)
                .andExpect(status().isGone())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("application/json")))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("UTF-8")))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonNode json = objectMapper.readTree(bodyText);
        List<String> keys = new ArrayList<>();
        json.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("code", "error", "status", "path", "requestId");
        assertThat(json.get("code").asText()).isEqualTo(ConceptIoController.READ_ONLY_ERROR_CODE);
        assertThat(json.get("error").asText()).isEqualTo(ConceptIoController.READ_ONLY_ERROR_MESSAGE);
        assertThat(json.get("status").asInt()).isEqualTo(410);
        assertThat(json.get("path").asText()).isEqualTo(expectedPath);
        assertThat(json.get("requestId").asText()).isNotBlank();
        return json;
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
