package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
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
import me.mzj.baton.ai.repository.ProviderConfigRepository;
import me.mzj.baton.security.ApiKeyCryptoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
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

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private ProviderConfigRepository providerConfigRepository;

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

        String storedRawColumn = jdbcClient.sql("SELECT api_key FROM ai_provider_config WHERE id = :id")
                .param("id", openAiProviderId)
                .query(String.class)
                .single();
        assertThat(storedRawColumn)
                .startsWith(ApiKeyCryptoService.CIPHERTEXT_PREFIX)
                .doesNotContain("sk-proj-1234567890abcdef");
        assertThat(providerConfigRepository.findById(openAiProviderId).orElseThrow().apiKey())
                .isEqualTo("sk-proj-1234567890abcdef");

        // Verify legacy plaintext migration encrypts in-place while preserving decrypted read
        jdbcClient.sql("UPDATE ai_provider_config SET api_key = 'sk-legacy-plaintext-9999' WHERE id = :id")
                .param("id", openAiProviderId)
                .update();
        assertThat(providerConfigRepository.migratePlaintextApiKeys()).isEqualTo(1);
        String migratedColumn = jdbcClient.sql("SELECT api_key FROM ai_provider_config WHERE id = :id")
                .param("id", openAiProviderId)
                .query(String.class)
                .single();
        assertThat(migratedColumn).startsWith(ApiKeyCryptoService.CIPHERTEXT_PREFIX);
        assertThat(providerConfigRepository.findById(openAiProviderId).orElseThrow().apiKey())
                .isEqualTo("sk-legacy-plaintext-9999");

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
    void callingUnavailableInstanceReturnsBadGatewayWithReasonAndPersistsFailedCallLog() throws Exception {
        mockMvc.perform(post("/api/ai/call")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-call-fail-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"instanceKey":"gemini-http-carbon","prompt":"Hello fail test"}
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(get("/api/ai/call-logs")
                        .param("status", "FAILED")
                        .param("instanceKey", "gemini-http-carbon"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(RequirementController.HEADER_TOTAL_COUNT, "1"))
                .andExpect(jsonPath("$[0].requestId").value("req-call-fail-01"))
                .andExpect(jsonPath("$[0].instanceKey").value("gemini-http-carbon"))
                .andExpect(jsonPath("$[0].providerType").value("gemini"))
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].promptPreview").value("Hello fail test"))
                .andExpect(jsonPath("$[0].promptLength").value(15))
                .andExpect(jsonPath("$[0].prompt").doesNotExist())
                .andExpect(jsonPath("$[0].reply").doesNotExist())
                .andExpect(jsonPath("$[0].errorMessage").exists());
    }

    @Test
    void successfulCallPersistsFullPromptReplyWithLightweightListSummaryAndOnDemandDetail() throws Exception {
        String longPrompt = "P".repeat(260);
        String longReply = "R".repeat(500);
        when(cliExecutor.execute(any(), any(), any()))
                .thenReturn(new CliResult(0, """
                        {"status":"SUCCESS","response":"%s\\n"}
                        """.formatted(longReply), ""));

        mockMvc.perform(post("/api/ai/call")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-call-ok-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                java.util.Map.of("instanceKey", "agy-gemini-4-carbon-high", "prompt", longPrompt))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").value(longReply));

        String logsJson = mockMvc.perform(get("/api/ai/call-logs")
                        .param("status", "SUCCESS")
                        .param("instanceKey", "agy-gemini-4-carbon-high")
                        .param("limit", "1")
                        .param("offset", "0"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(RequirementController.HEADER_TOTAL_COUNT, "1"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].requestId").value("req-call-ok-01"))
                .andExpect(jsonPath("$[0].instanceKey").value("agy-gemini-4-carbon-high"))
                .andExpect(jsonPath("$[0].providerType").value("agy-cli"))
                .andExpect(jsonPath("$[0].modelId").value("gemini-4-carbon-high"))
                .andExpect(jsonPath("$[0].promptPreview").value("P".repeat(200) + "..."))
                .andExpect(jsonPath("$[0].promptLength").value(260))
                .andExpect(jsonPath("$[0].replyLength").value(500))
                .andExpect(jsonPath("$[0].prompt").doesNotExist())
                .andExpect(jsonPath("$[0].reply").doesNotExist())
                .andExpect(jsonPath("$[0].status").value("SUCCESS"))
                .andReturn().getResponse().getContentAsString();

        long logId = objectMapper.readTree(logsJson).get(0).path("id").asLong();
        mockMvc.perform(get("/api/ai/call-logs/{id}", logId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(logId))
                .andExpect(jsonPath("$.prompt").value(longPrompt))
                .andExpect(jsonPath("$.reply").value(longReply));

        mockMvc.perform(get("/api/ai/call-logs").param("status", "UNKNOWN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(get("/api/ai/call-logs").param("offset", "-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void cliProviderRejectsArbitraryOrTraversalCommandPaths() throws Exception {
        for (String unsafeCmd : new String[]{"/bin/sh", "/usr/bin/curl", "./agy", "/opt/../bin/agy", "agy;id"}) {
            mockMvc.perform(post("/api/ai/providers")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "configKey": "unsafe-cli-test",
                                      "name": "Unsafe CLI",
                                      "providerType": "agy-cli",
                                      "commandPath": "%s",
                                      "enabled": false
                                    }
                                    """.formatted(unsafeCmd)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").exists());
        }

        mockMvc.perform(post("/api/ai/providers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "configKey": "valid-custom-agy",
                                  "name": "Valid Custom AGY Path",
                                  "providerType": "agy-cli",
                                  "commandPath": "/opt/baton/bin/agy",
                                  "enabled": false
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.commandPath").value("/opt/baton/bin/agy"));
    }

    @Test
    void seededStandaloneGeminiCliProviderAndInstancesCallGeminiWithoutAntigravity() throws Exception {
        mockMvc.perform(get("/api/ai/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].configKey", hasItem("local-gemini-cli")))
                .andExpect(jsonPath("$[*].providerType", hasItem("gemini-cli")));

        mockMvc.perform(get("/api/ai/instances").param("onlyAvailable", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].instanceKey", hasItem("gemini-cli-pro")))
                .andExpect(jsonPath("$[*].instanceKey", hasItem("gemini-cli-flash")));

        when(cliExecutor.execute(
                argThat(cmd -> cmd != null
                        && !cmd.isEmpty()
                        && cmd.getFirst().endsWith("gemini")
                        && !cmd.getFirst().endsWith("agy")
                        && cmd.contains("--prompt=Ping standalone Gemini")
                        && cmd.contains("--model=pro")
                        && cmd.contains("--output-format=json")),
                any(),
                any()
        )).thenReturn(new CliResult(0, """
                {"response":"Standalone Gemini Pro reply\\n","error":null}
                """, ""));

        mockMvc.perform(post("/api/ai/call")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"instanceKey":"gemini-cli-pro","prompt":"Ping standalone Gemini"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.instanceKey").value("gemini-cli-pro"))
                .andExpect(jsonPath("$.provider").value("gemini-cli"))
                .andExpect(jsonPath("$.model").value("pro"))
                .andExpect(jsonPath("$.reply").value("Standalone Gemini Pro reply"));
    }
}
