package me.mzj.baton.web;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class RequirementControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void seededRequirementsAreQueryableWithStatusAndKeywordFilters() throws Exception {
        mockMvc.perform(get("/api/requirements"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(greaterThanOrEqualTo(5)))
                .andExpect(jsonPath("$[*].reqCode", hasItem("REQ-20261204-001")))
                .andExpect(jsonPath("$[*].reqCode", hasItem("REQ-20261205-002")));

        mockMvc.perform(get("/api/requirements")
                        .param("status", "COMPLETED")
                        .param("keyword", "Gemini 4 Carbon"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].reqCode", hasItem("REQ-20261204-002")));
    }

    @Test
    void createUpdateByCodeAndDeleteLifecycle() throws Exception {
        String rawPrompt = "支持按标签归类需求\n并允许按标签过滤列表";

        String createdJson = mockMvc.perform(post("/api/requirements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                java.util.Map.of(
                                        "rawDescription", rawPrompt,
                                        "source", "AI_CHAT",
                                        "conversationId", "conv-test-001"
                                ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reqCode", startsWith("REQ-")))
                .andExpect(jsonPath("$.title").value("支持按标签归类需求"))
                .andExpect(jsonPath("$.rawDescription").value(rawPrompt))
                .andExpect(jsonPath("$.status").value("CAPTURED"))
                .andExpect(jsonPath("$.source").value("AI_CHAT"))
                .andReturn().getResponse().getContentAsString();

        JsonNode created = objectMapper.readTree(createdJson);
        long id = created.path("id").asLong();
        String reqCode = created.path("reqCode").asText();

        mockMvc.perform(put("/api/requirements/by-code/{reqCode}", reqCode)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clarifiedSpec": "新增 tags 字段与筛选参数",
                                  "status": "COMPLETED",
                                  "deliveryNote": "Commit: abc1234"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clarifiedSpec").value("新增 tags 字段与筛选参数"))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.deliveryNote").value("Commit: abc1234"))
                .andExpect(jsonPath("$.rawDescription").value(rawPrompt));

        mockMvc.perform(delete("/api/requirements/{id}", id))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/requirements/by-code/{reqCode}", reqCode))
                .andExpect(status().isNotFound());
    }

    @Test
    void blankRawDescriptionReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/requirements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rawDescription":"   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void unmappedApiRouteReturnsStructuredNotFoundWithPath() throws Exception {
        mockMvc.perform(get("/api/unknown-endpoint"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Not Found: /api/unknown-endpoint"));
    }
}
