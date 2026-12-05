package me.mzj.baton.ai.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "baton.ai")
public class BatonAiProperties {

    private Duration connectTimeout = Duration.ofSeconds(10);

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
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
