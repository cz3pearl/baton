package me.mzj.baton.ai.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpAiClientsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpJsonSupport httpSupport = new HttpJsonSupport(HttpClient.newHttpClient(), objectMapper);

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void openAiClientSendsChatCompletionAndExtractsReply() throws Exception {
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<JsonNode> requestJson = new AtomicReference<>();

        server.createContext("/v1/chat/completions", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestJson.set(readBodyJson(exchange));
            writeJson(exchange, 200, """
                    {"choices":[{"message":{"role":"assistant","content":"Hello from OpenAI"}}]}
                    """);
        });

        HttpProviderProperties props = new HttpProviderProperties(baseUrl + "/v1/", "gpt-4o", Duration.ofSeconds(5), null);
        props.setApiKey("sk-openai-test");
        OpenAiHttpClient client = new OpenAiHttpClient(props, httpSupport);

        String reply = client.call("Ping OpenAI");

        assertThat(reply).isEqualTo("Hello from OpenAI");
        assertThat(authHeader.get()).isEqualTo("Bearer sk-openai-test");
        assertThat(requestJson.get().path("model").asText()).isEqualTo("gpt-4o");
        assertThat(requestJson.get().path("messages").path(0).path("content").asText()).isEqualTo("Ping OpenAI");
    }

    @Test
    void anthropicClientSkipsThinkingBlocksAndExtractsText() throws Exception {
        AtomicReference<String> apiKeyHeader = new AtomicReference<>();
        AtomicReference<String> versionHeader = new AtomicReference<>();
        AtomicReference<JsonNode> requestJson = new AtomicReference<>();

        server.createContext("/v1/messages", exchange -> {
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            versionHeader.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            requestJson.set(readBodyJson(exchange));
            writeJson(exchange, 200, """
                    {
                      "content": [
                        {"type": "thinking", "thinking": "internal reasoning"},
                        {"type": "text", "text": "Hello from Claude"}
                      ]
                    }
                    """);
        });

        HttpProviderProperties props = new HttpProviderProperties(baseUrl, "claude-sonnet-4-20250514", Duration.ofSeconds(5), 2048);
        props.setApiKey("sk-ant-test");
        AnthropicHttpClient client = new AnthropicHttpClient(props, httpSupport);

        String reply = client.call("Ping Claude");

        assertThat(reply).isEqualTo("Hello from Claude");
        assertThat(apiKeyHeader.get()).isEqualTo("sk-ant-test");
        assertThat(versionHeader.get()).isEqualTo("2023-06-01");
        assertThat(requestJson.get().path("max_tokens").asInt()).isEqualTo(2048);
    }

    @Test
    void geminiClientUsesInteractionsApiWithGemini4AndMapsThinkingLevel() throws Exception {
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> apiKeyHeader = new AtomicReference<>();
        AtomicReference<JsonNode> requestJson = new AtomicReference<>();

        server.createContext("/v1beta/interactions", exchange -> {
            requestPath.set(exchange.getRequestURI().getRawPath());
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            requestJson.set(readBodyJson(exchange));
            writeJson(exchange, 200, """
                    {
                      "object": "interaction",
                      "model": "gemini-4-carbon",
                      "status": "completed",
                      "steps": [
                        {"type": "thought", "signature": "sig_123"},
                        {
                          "type": "model_output",
                          "content": [
                            {"type": "text", "text": "Hello from Gemini 4 Carbon"}
                          ]
                        }
                      ]
                    }
                    """);
        });

        HttpProviderProperties props = new HttpProviderProperties(baseUrl, "gemini-4-carbon", Duration.ofSeconds(5), null);
        props.setApiKey("goog-test-key");
        GeminiHttpClient client = new GeminiHttpClient(props, httpSupport);

        String reply = client.call("Ping Gemini", "models/gemini-4-carbon-high");

        assertThat(reply).isEqualTo("Hello from Gemini 4 Carbon");
        assertThat(requestPath.get()).isEqualTo("/v1beta/interactions");
        assertThat(apiKeyHeader.get()).isEqualTo("goog-test-key");
        assertThat(requestJson.get().path("model").asText()).isEqualTo("gemini-4-carbon");
        assertThat(requestJson.get().path("input").asText()).isEqualTo("Ping Gemini");
        assertThat(requestJson.get().path("generation_config").path("thinking_level").asText()).isEqualTo("high");
    }

    @Test
    void non2xxStatusThrowsAiException() {
        server.createContext("/v1/chat/completions", exchange ->
                writeJson(exchange, 401, "{\"error\":{\"message\":\"invalid_api_key\"}}"));

        HttpProviderProperties props = new HttpProviderProperties(baseUrl, "gpt-4o", Duration.ofSeconds(5), null);
        props.setApiKey("bad-key");
        OpenAiHttpClient client = new OpenAiHttpClient(props, httpSupport);

        assertThatThrownBy(() -> client.call("test"))
                .isInstanceOf(AiException.class)
                .hasMessageContaining("HTTP 401");
    }

    private JsonNode readBodyJson(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        return objectMapper.readTree(bytes);
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
