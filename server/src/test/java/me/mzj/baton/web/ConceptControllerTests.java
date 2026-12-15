package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import me.mzj.baton.concept.ConceptCatalog;
import me.mzj.baton.concept.ConceptDefinitionRepository;
import me.mzj.baton.concept.ConceptKey;
import me.mzj.baton.concept.ConceptQueryService.ConceptTreeNodeView;
import me.mzj.baton.concept.ConceptQueryService.ConceptTreeView;
import me.mzj.baton.concept.TerminationStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ConceptControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConceptDefinitionRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void listConceptsReturnsSeededGoalAndEffectSummaries() throws Exception {
        mockMvc.perform(get("/api/concepts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].conceptKey").value("goal"))
                .andExpect(jsonPath("$[0].name").value("目标"))
                .andExpect(jsonPath("$[0].latestVersionNo").value(1))
                .andExpect(jsonPath("$[0].elementCount").value(7))
                .andExpect(jsonPath("$[0].validationIssueCount").value(0))
                .andExpect(jsonPath("$[0].createdAt").isNotEmpty())
                .andExpect(jsonPath("$[1].conceptKey").value("effect"))
                .andExpect(jsonPath("$[1].name").value("作用"))
                .andExpect(jsonPath("$[1].latestVersionNo").value(1))
                .andExpect(jsonPath("$[1].elementCount").value(2))
                .andExpect(jsonPath("$[1].validationIssueCount").value(0))
                .andExpect(jsonPath("$[1].createdAt").isNotEmpty());
    }

    @Test
    void listVersionsReturnsVersionHistoryInDescendingOrder() throws Exception {
        long effectId = jdbcClient.sql("SELECT id FROM concept_definition WHERE concept_key = 'effect'")
                .query(Long.class)
                .single();
        jdbcClient.sql("""
                INSERT INTO concept_version (concept_id, version_no, template, change_note)
                VALUES (:conceptId, 2, '从{current_state}到{expected_state}的可度量变化。', '升级为可度量变化')
                """)
                .param("conceptId", effectId)
                .update();

        mockMvc.perform(get("/api/concepts/effect/versions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].versionNo").value(2))
                .andExpect(jsonPath("$[0].changeNote").value("升级为可度量变化"))
                .andExpect(jsonPath("$[0].createdAt").isNotEmpty())
                .andExpect(jsonPath("$[1].versionNo").value(1))
                .andExpect(jsonPath("$[1].changeNote").doesNotExist())
                .andExpect(jsonPath("$[1].createdAt").isNotEmpty());
    }

    @Test
    void goalV1DetailContainsLinkedEffectV1WithDerivedDescriptionAndCriterion() throws Exception {
        mockMvc.perform(get("/api/concepts/goal/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conceptKey").value("goal"))
                .andExpect(jsonPath("$.name").value("目标"))
                .andExpect(jsonPath("$.versionNo").value(1))
                .andExpect(jsonPath("$.renderedSentence")
                        .value("受益者在某场景下产生某种作用；在限制和资源之内，通过某个方案实现，并且能判定是否达成。"))
                .andExpect(jsonPath("$.validationIssues.length()").value(0))
                .andExpect(jsonPath("$.referencedBy.length()").value(0))
                .andExpect(jsonPath("$.elements.length()").value(7))
                .andExpect(jsonPath("$.elements[2].elementKey").value("effect"))
                .andExpect(jsonPath("$.elements[2].name").value("作用"))
                .andExpect(jsonPath("$.elements[2].kind").value("LINKED"))
                .andExpect(jsonPath("$.elements[2].childConceptKey").value("effect"))
                .andExpect(jsonPath("$.elements[2].childConceptName").value("作用"))
                .andExpect(jsonPath("$.elements[2].childVersionNo").value(1))
                .andExpect(jsonPath("$.elements[2].description").value("从现状到期望的可观察变化。"))
                .andExpect(jsonPath("$.elements[2].criterion").value("下一层「作用」的各个要素都写清楚"))
                .andExpect(jsonPath("$.elements[2].termination").doesNotExist());
    }

    @Test
    void effectV1DetailIncludesGoalV1InReferencedBy() throws Exception {
        mockMvc.perform(get("/api/concepts/effect/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conceptKey").value("effect"))
                .andExpect(jsonPath("$.name").value("作用"))
                .andExpect(jsonPath("$.versionNo").value(1))
                .andExpect(jsonPath("$.referencedBy.length()").value(1))
                .andExpect(jsonPath("$.referencedBy[0].conceptKey").value("goal"))
                .andExpect(jsonPath("$.referencedBy[0].conceptName").value("目标"))
                .andExpect(jsonPath("$.referencedBy[0].versionNo").value(1));
    }

    @Test
    void goalV1TreeMatchesExpandTreeResult() throws Exception {
        String treeJson = mockMvc.perform(get("/api/concepts/goal/versions/1/tree"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conceptKey").value("goal"))
                .andExpect(jsonPath("$.name").value("目标"))
                .andExpect(jsonPath("$.versionNo").value(1))
                .andExpect(jsonPath("$.children.length()").value(7))
                .andExpect(jsonPath("$.children[2].name").value("作用"))
                .andExpect(jsonPath("$.children[2].termination").doesNotExist())
                .andExpect(jsonPath("$.children[2].childConceptKey").value("effect"))
                .andExpect(jsonPath("$.children[2].childVersionNo").value(1))
                .andExpect(jsonPath("$.children[2].children.length()").value(2))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        ConceptTreeView treeView = objectMapper.readValue(treeJson, ConceptTreeView.class);
        ConceptCatalog catalog = repository.loadCatalog();

        assertThat(renderTreeViewAsText(treeView))
                .isEqualTo(catalog.expandTree(new ConceptKey("goal"), 1));
    }

    @Test
    void nonExistentConceptsAndVersionsReturnNotFound() throws Exception {
        mockMvc.perform(get("/api/concepts/unknown_concept/versions"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        mockMvc.perform(get("/api/concepts/unknown_concept/versions/1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        mockMvc.perform(get("/api/concepts/goal/versions/99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        mockMvc.perform(get("/api/concepts/goal/versions/0"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        mockMvc.perform(get("/api/concepts/unknown_concept/versions/1/tree"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        mockMvc.perform(get("/api/concepts/goal/versions/99/tree"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void staticConsoleIncludesConceptTabAndStandaloneConceptsScript() throws Exception {
        String indexHtml = mockMvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Cache-Control", "no-cache"))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(indexHtml)
                .contains("data-tab=\"concepts\"")
                .contains("概念定义")
                .contains("data-tab=\"legacy-concepts\"")
                .contains("旧概念（只读）")
                .contains("旧模块只读，新定义请在“概念定义”中进行。")
                .contains("./concepts.js?v=")
                .doesNotContain("data-tab=\"type-library\"")
                .doesNotContain("id=\"btn-concept-import\"")
                .doesNotContain("id=\"btn-concept-copy-ai-all\"")
                .doesNotContain("id=\"btn-concept-copy-ai-one\"")
                .doesNotContain("id=\"concept-import-modal\"");

        String conceptsJs = mockMvc.perform(get("/concepts.js"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Cache-Control", "no-cache"))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(conceptsJs).contains("window.BatonConcepts");
    }

    private static String renderTreeViewAsText(ConceptTreeView treeView) {
        List<String> lines = new ArrayList<>();
        lines.add(treeView.name());
        appendNodeLines(treeView.children(), 1, lines);
        return String.join("\n", lines);
    }

    private static void appendNodeLines(List<ConceptTreeNodeView> nodes, int depth, List<String> lines) {
        String indent = "  ".repeat(depth);
        for (ConceptTreeNodeView node : nodes) {
            if (node.childConceptKey() != null) {
                lines.add(indent + node.name());
                appendNodeLines(node.children(), depth + 1, lines);
            } else {
                TerminationStatus status = TerminationStatus.valueOf(node.termination());
                String suffix = switch (status) {
                    case LEAF -> "";
                    case SPLIT -> "（要拆，尚未建立下一层）";
                    case DEFERRED -> "（本阶段不拆）";
                    case UNDECIDED -> "（待定）";
                };
                lines.add(indent + node.name() + suffix);
            }
        }
    }
}
