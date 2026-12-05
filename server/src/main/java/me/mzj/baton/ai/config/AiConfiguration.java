package me.mzj.baton.ai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.ProcessCliExecutor;
import me.mzj.baton.ai.http.HttpJsonSupport;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@EnableConfigurationProperties(BatonAiProperties.class)
public class AiConfiguration implements WebMvcConfigurer {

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

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns("http://localhost:*", "http://127.0.0.1:*", "null")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*");
    }
}
