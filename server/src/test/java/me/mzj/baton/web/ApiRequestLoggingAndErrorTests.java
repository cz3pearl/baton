package me.mzj.baton.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@ExtendWith(OutputCaptureExtension.class)
class ApiRequestLoggingAndErrorTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void requestIdGeneratedPropagatedAndIncludedInLogs(CapturedOutput output) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(header().string(ApiRequestLoggingFilter.REQUEST_ID_HEADER, not(blankOrNullString())))
                .andReturn();

        String generatedId = result.getResponse().getHeader(ApiRequestLoggingFilter.REQUEST_ID_HEADER);
        assertThat(generatedId).matches("^[a-f0-9]{12}$");
        assertThat(output.getOut()).contains("req=" + generatedId);
        assertThat(output.getOut()).contains("HTTP GET /api/health -> 200");
        assertThat(output.getOut()).contains("respBody={\"status\":\"ok\",\"database\":\"up\"}");

        mockMvc.perform(get("/api/health").header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "trace-custom-001"))
                .andExpect(status().isOk())
                .andExpect(header().string(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "trace-custom-001"));
        assertThat(output.getOut()).contains("req=trace-custom-001");

        MvcResult invalidHeaderRes = mockMvc.perform(get("/api/health")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "bad\nid\r\ninjected"))
                .andExpect(status().isOk())
                .andReturn();
        String replacedId = invalidHeaderRes.getResponse().getHeader(ApiRequestLoggingFilter.REQUEST_ID_HEADER);
        assertThat(replacedId).matches("^[a-f0-9]{12}$");
    }

    @Test
    void requestAndResponseBodiesLoggedWithSensitiveFieldsMaskedAndTruncated(CapturedOutput output) throws Exception {
        String providersJson = mockMvc.perform(get("/api/ai/providers"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Long openAiId = null;
        for (JsonNode node : objectMapper.readTree(providersJson)) {
            if ("openai-http".equals(node.path("configKey").asText())) {
                openAiId = node.path("id").asLong();
                break;
            }
        }
        assertThat(openAiId).isNotNull();

        String secretKey = "sk-super-secret-value-999999";
        mockMvc.perform(put("/api/ai/providers/{id}", openAiId)
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-mask-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "apiKey": "%s",
                                  "enabled": true
                                }
                                """.formatted(secretKey)))
                .andExpect(status().isOk())
                .andExpect(header().string(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-mask-test"));

        String logs = output.getOut();
        assertThat(logs).contains("req=req-mask-test");
        assertThat(logs).contains("\"apiKey\":\"***\"");
        assertThat(logs).doesNotContain(secretKey);

        String longText = "A".repeat(1500);
        mockMvc.perform(post("/api/requirements")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-truncate-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("rawDescription", longText))))
                .andExpect(status().isCreated());

        assertThat(output.getOut()).contains("req=req-truncate-test");
        assertThat(output.getOut()).contains("...(truncated, total ");
    }

    @Test
    void webClientErrorsReturnAccurate4xxStatusWithRequestIdAndMaskMalformedSecret(CapturedOutput output) throws Exception {
        mockMvc.perform(delete("/api/health").header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-405"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.path").value("/api/health"))
                .andExpect(jsonPath("$.requestId").value("req-405"));

        mockMvc.perform(post("/api/requirements")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-415")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text payload"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(415))
                .andExpect(jsonPath("$.requestId").value("req-415"));

        mockMvc.perform(get("/api/requirements/not-a-number")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-type-mismatch"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.requestId").value("req-type-mismatch"));

        String malformedSecret = "sk-malformed-secret-777";
        mockMvc.perform(post("/api/ai/providers")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-bad-json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\": \"" + malformedSecret + "\", broken"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.requestId").value("req-bad-json"));

        String logs = output.getOut();
        assertThat(logs).contains("HTTP DELETE /api/health -> 405");
        assertThat(logs).contains("HTTP POST /api/requirements -> 415");
        assertThat(logs).contains("HTTP GET /api/requirements/not-a-number -> 400");
        assertThat(logs).contains("HTTP POST /api/ai/providers -> 400");
        assertThat(logs).doesNotContain(malformedSecret);
    }

    @Test
    void fallbackErrorControllerLogsAndReturnsStructuredErrorJson(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/error")
                        .header(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-fallback-500")
                        .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 500)
                        .requestAttr(RequestDispatcher.ERROR_REQUEST_URI, "/internal/crash")
                        .requestAttr(RequestDispatcher.ERROR_MESSAGE, "Container failure")
                        .requestAttr(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException("Boom")))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(ApiRequestLoggingFilter.REQUEST_ID_HEADER, "req-fallback-500"))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.path").value("/internal/crash"))
                .andExpect(jsonPath("$.error").value("Container failure"))
                .andExpect(jsonPath("$.requestId").value("req-fallback-500"));

        String logs = output.getOut();
        assertThat(logs).contains("req=req-fallback-500");
        assertThat(logs).contains("Fallback /error dispatch: GET /internal/crash -> 500");
        assertThat(logs).contains("java.lang.IllegalStateException: Boom");
    }
}
