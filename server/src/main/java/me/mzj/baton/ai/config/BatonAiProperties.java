package me.mzj.baton.ai.config;

import java.time.Duration;
import me.mzj.baton.ai.AiProvider;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "baton.ai")
public class BatonAiProperties {

    private AiProvider defaultProvider = AiProvider.AGY_CLI;
    private Duration connectTimeout = Duration.ofSeconds(10);

    private final HttpProviderProperties openai = new HttpProviderProperties(
            "https://api.openai.com", "gpt-4o", Duration.ofSeconds(120), null);
    private final HttpProviderProperties anthropic = new HttpProviderProperties(
            "https://api.anthropic.com", "claude-sonnet-4-20250514", Duration.ofSeconds(120), 4096);
    private final HttpProviderProperties gemini = new HttpProviderProperties(
            "https://generativelanguage.googleapis.com", "gemini-4-carbon", Duration.ofSeconds(120), null);

    private final CliProviderProperties agyCli = new CliProviderProperties(
            "agy", "gemini-4-carbon-high", Duration.ofSeconds(180));
    private final CliProviderProperties claudeCli = new CliProviderProperties(
            "claude", "", Duration.ofSeconds(180));
    private final CliProviderProperties codexCli = new CliProviderProperties(
            "codex", "", Duration.ofSeconds(180));

    public AiProvider getDefaultProvider() {
        return defaultProvider;
    }

    public void setDefaultProvider(AiProvider defaultProvider) {
        this.defaultProvider = defaultProvider;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public HttpProviderProperties getOpenai() {
        return openai;
    }

    public HttpProviderProperties getAnthropic() {
        return anthropic;
    }

    public HttpProviderProperties getGemini() {
        return gemini;
    }

    public CliProviderProperties getAgyCli() {
        return agyCli;
    }

    public CliProviderProperties getClaudeCli() {
        return claudeCli;
    }

    public CliProviderProperties getCodexCli() {
        return codexCli;
    }

    public static class HttpProviderProperties {
        private String baseUrl;
        private String apiKey = "";
        private String model;
        private Duration timeout;
        private Integer maxTokens;

        public HttpProviderProperties() {
        }

        public HttpProviderProperties(String baseUrl, String model, Duration timeout, Integer maxTokens) {
            this.baseUrl = baseUrl;
            this.model = model;
            this.timeout = timeout;
            this.maxTokens = maxTokens;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        public Integer getMaxTokens() {
            return maxTokens;
        }

        public void setMaxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
        }
    }

    public static class CliProviderProperties {
        private String command;
        private String model;
        private Duration timeout;

        public CliProviderProperties() {
        }

        public CliProviderProperties(String command, String model, Duration timeout) {
            this.command = command;
            this.model = model;
            this.timeout = timeout;
        }

        public String getCommand() {
            return command;
        }

        public void setCommand(String command) {
            this.command = command;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }
    }
}
