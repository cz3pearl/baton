package me.mzj.baton.ai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.cli.AgyCliClient;
import me.mzj.baton.ai.cli.ClaudeCliClient;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.CodexCliClient;
import me.mzj.baton.ai.cli.ProcessCliExecutor;
import me.mzj.baton.ai.http.AnthropicHttpClient;
import me.mzj.baton.ai.http.GeminiHttpClient;
import me.mzj.baton.ai.http.HttpJsonSupport;
import me.mzj.baton.ai.http.OpenAiHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(BatonAiProperties.class)
public class AiConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public HttpClient aiHttpClient(BatonAiProperties properties) {
        Duration connectTimeout = properties.getConnectTimeout();
        Duration effective = (connectTimeout != null && !connectTimeout.isNegative() && !connectTimeout.isZero())
                ? connectTimeout
                : Duration.ofSeconds(10);
        return HttpClient.newBuilder()
                .connectTimeout(effective)
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public CliExecutor cliExecutor() {
        return new ProcessCliExecutor();
    }

    @Bean
    public HttpJsonSupport httpJsonSupport(HttpClient aiHttpClient, ObjectMapper objectMapper) {
        return new HttpJsonSupport(aiHttpClient, objectMapper);
    }

    @Bean
    public AiClient openAiHttpClient(BatonAiProperties properties, HttpJsonSupport httpJsonSupport) {
        return new OpenAiHttpClient(properties.getOpenai(), httpJsonSupport);
    }

    @Bean
    public AiClient anthropicHttpClient(BatonAiProperties properties, HttpJsonSupport httpJsonSupport) {
        return new AnthropicHttpClient(properties.getAnthropic(), httpJsonSupport);
    }

    @Bean
    public AiClient geminiHttpClient(BatonAiProperties properties, HttpJsonSupport httpJsonSupport) {
        return new GeminiHttpClient(properties.getGemini(), httpJsonSupport);
    }

    @Bean
    public AiClient agyCliClient(BatonAiProperties properties, CliExecutor cliExecutor, ObjectMapper objectMapper) {
        return new AgyCliClient(properties.getAgyCli(), cliExecutor, objectMapper);
    }

    @Bean
    public AiClient claudeCliClient(BatonAiProperties properties, CliExecutor cliExecutor, ObjectMapper objectMapper) {
        return new ClaudeCliClient(properties.getClaudeCli(), cliExecutor, objectMapper);
    }

    @Bean
    public AiClient codexCliClient(BatonAiProperties properties, CliExecutor cliExecutor) {
        return new CodexCliClient(properties.getCodexCli(), cliExecutor);
    }
}
