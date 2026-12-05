package me.mzj.baton.web;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AiControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CliExecutor cliExecutor;

    @Test
    void seededInstancesFilterAvailableAccuratelyAndDefaultCallWorks() throws Exception {
        mockMvc.perform(get("/api/ai/instances").param("onlyAvailable", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(greaterThanOrEqualTo(6)))
                .andExpect(jsonPath("$[*].instanceKey", hasItem("agy-gemini-4-carbon-high")))
                .andExpect(jsonPath("$[*].instanceKey", not(hasItem("openai-http-gpt-4o"))));

        when(cliExecutor.execute(
                argThat(cmd -> cmd != null
                        && !cmd.isEmpty()
                        && cmd.getFirst().endsWith("agy")
                        && cmd.contains("--model=gemini-4-carbon-high")
                        && cmd.contains("--prompt=Hello Carbon")
                        && cmd.contains("--disable-slash-commands")),
                any(),
                any()
        )).thenReturn(new CliResult(0, """
                {"status":"SUCCESS","response":"Carbon reply\\n"}
                """, ""));

        mockMvc.perform(post("/api/ai/call")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"prompt":"Hello Carbon"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.instanceKey").value("agy-gemini-4-carbon-high"))
                .andExpect(jsonPath("$.provider").value("agy-cli"))
                .andExpect(jsonPath("$.model").value("gemini-4-carbon-high"))
                .andExpect(jsonPath("$.reply").value("Carbon reply"));
    }

    @Test
    void configuringProviderApiKeyMasksSecretAndEnablesLinkedInstance() throws Exception {
        String providersJson = mockMvc.perform(get("/api/ai/providers"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Long openAiProviderId = null;
        for (JsonNode node : objectMapper.readTree(providersJson)) {
            if ("openai-http".equals(node.path("configKey").asText())) {
                openAiProviderId = node.path("id").asLong();
                break;
            }
        }

        mockMvc.perform(put("/api/ai/providers/{id}", openAiProviderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "apiKey": "sk-proj-1234567890abcdef",
                                  "enabled": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasApiKey").value(true))
                .andExpect(jsonPath("$.apiKeyMasked").value("sk-p...cdef"))
                .andExpect(jsonPath("$.apiKey").doesNotExist())
                .andExpect(jsonPath("$.enabled").value(true));

        mockMvc.perform(get("/api/ai/instances").param("onlyAvailable", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].instanceKey", hasItem("openai-http-gpt-4o")));

        mockMvc.perform(delete("/api/ai/providers/{id}", openAiProviderId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void instanceCrudAndSwitchDefault() throws Exception {
        String providersJson = mockMvc.perform(get("/api/ai/providers"))
                .andReturn().getResponse().getContentAsString();
        long localAgyId = 0L;
        for (JsonNode node : objectMapper.readTree(providersJson)) {
            if ("local-agy".equals(node.path("configKey").asText())) {
                localAgyId = node.path("id").asLong();
                break;
            }
        }

        String createdJson = mockMvc.perform(post("/api/ai/instances")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "instanceKey": "agy-gemini-4-carbon-low",
                                  "name": "Gemini 4 Carbon (Low)",
                                  "providerConfigId": %d,
                                  "modelId": "gemini-4-carbon-low",
                                  "enabled": true,
                                  "description": "Fast low-effort carbon"
                                }
                                """.formatted(localAgyId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.available").value(true))
                .andReturn().getResponse().getContentAsString();

        long createdId = objectMapper.readTree(createdJson).path("id").asLong();

        mockMvc.perform(post("/api/ai/instances/{id}/default", createdId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isDefault").value(true));

        mockMvc.perform(delete("/api/ai/instances/{id}", createdId))
                .andExpect(status().isNoContent());
    }

    @Test
    void callingUnavailableInstanceReturnsBadGatewayWithReason() throws Exception {
        mockMvc.perform(post("/api/ai/call")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"instanceKey":"gemini-http-carbon","prompt":"Hello"}
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").exists());
    }
}
