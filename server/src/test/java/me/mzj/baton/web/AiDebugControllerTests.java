package me.mzj.baton.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class AiDebugControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CliExecutor cliExecutor;

    @Test
    void defaultProviderCallsAgyCliWithGemini4CarbonHigh() throws Exception {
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
                .andExpect(jsonPath("$.provider").value("agy-cli"))
                .andExpect(jsonPath("$.model").value("gemini-4-carbon-high"))
                .andExpect(jsonPath("$.reply").value("Carbon reply"));
    }

    @Test
    void agyShorthandModelAliasResolvesToHighTier() throws Exception {
        when(cliExecutor.execute(
                argThat(cmd -> cmd != null && cmd.contains("--model=gemini-4-carbon-high")),
                any(),
                any()
        )).thenReturn(new CliResult(0, """
                {"status":"SUCCESS","response":"Alias reply"}
                """, ""));

        mockMvc.perform(post("/api/ai/call")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"provider":"agy-cli","model":"gemini-4-carbon","prompt":"Alias check"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("agy-cli"))
                .andExpect(jsonPath("$.model").value("gemini-4-carbon-high"))
                .andExpect(jsonPath("$.reply").value("Alias reply"));
    }

    @Test
    void blankPromptReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/ai/call")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"prompt":"   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("prompt must not be blank"));
    }

    @Test
    void unconfiguredApiKeyReturnsBadGatewayWithErrorDetail() throws Exception {
        mockMvc.perform(post("/api/ai/call")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"provider":"openai","prompt":"Hello"}
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("OpenAI API key is not configured"));
    }
}
