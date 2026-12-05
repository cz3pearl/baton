package me.mzj.baton.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import me.mzj.baton.ai.AiConfigManagementService.AvailabilityStatus;
import me.mzj.baton.ai.cli.AgyCliClient;
import me.mzj.baton.ai.cli.ClaudeCliClient;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.CodexCliClient;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;
import me.mzj.baton.ai.http.AnthropicHttpClient;
import me.mzj.baton.ai.http.GeminiHttpClient;
import me.mzj.baton.ai.http.HttpJsonSupport;
import me.mzj.baton.ai.http.OpenAiHttpClient;
import me.mzj.baton.ai.model.ModelInstanceEntity;
import me.mzj.baton.ai.model.ProviderConfigEntity;
import me.mzj.baton.ai.repository.ModelInstanceRepository;
import me.mzj.baton.ai.repository.ProviderConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);

    private final ProviderConfigRepository providerRepository;
    private final ModelInstanceRepository instanceRepository;
    private final AiConfigManagementService managementService;
    private final HttpJsonSupport httpJsonSupport;
    private final CliExecutor cliExecutor;
    private final ObjectMapper objectMapper;

    public AiService(
            ProviderConfigRepository providerRepository,
            ModelInstanceRepository instanceRepository,
            AiConfigManagementService managementService,
            HttpJsonSupport httpJsonSupport,
            CliExecutor cliExecutor,
            ObjectMapper objectMapper) {
        this.providerRepository = providerRepository;
        this.instanceRepository = instanceRepository;
        this.managementService = managementService;
        this.httpJsonSupport = httpJsonSupport;
        this.cliExecutor = cliExecutor;
        this.objectMapper = objectMapper;
    }

    public record AiCallResult(
            String instanceKey,
            AiProvider provider,
            String model,
            long durationMs,
            String reply
    ) {
    }

    public String call(String prompt) {
        return callDefaultWithMetadata(prompt).reply();
    }

    public String callInstance(String instanceKey, String prompt) {
        return callInstanceWithMetadata(instanceKey, prompt).reply();
    }

    public String call(AiProvider provider, String prompt) {
        return call(provider, null, prompt);
    }

    public String call(AiProvider provider, String model, String prompt) {
        return callProviderWithMetadata(provider, model, prompt).reply();
    }

    public AiCallResult callDefaultWithMetadata(String prompt) {
        validatePrompt(prompt);
        ModelInstanceEntity instance = instanceRepository.findDefaultInstance()
                .orElseThrow(() -> new AiException("尚未配置系统默认模型调用实例"));
        return executeInstance(instance, prompt);
    }

    public AiCallResult callInstanceWithMetadata(String instanceKey, String prompt) {
        validatePrompt(prompt);
        if (instanceKey == null || instanceKey.isBlank()) {
            throw new IllegalArgumentException("instanceKey must not be blank");
        }
        ModelInstanceEntity instance = instanceRepository.findByInstanceKey(instanceKey.trim())
                .orElseThrow(() -> new IllegalArgumentException("未找到模型调用实例: " + instanceKey));
        return executeInstance(instance, prompt);
    }

    public AiCallResult callProviderWithMetadata(AiProvider provider, String model, String prompt) {
        if (provider == null) {
            throw new IllegalArgumentException("AI provider must not be null");
        }
        validatePrompt(prompt);
        ProviderConfigEntity providerConfig = providerRepository.findFirstEnabledByType(provider)
                .orElseGet(() -> providerRepository.findAll().stream()
                        .filter(p -> p.providerType() == provider)
                        .findFirst()
                        .orElseThrow(() -> new AiException("数据库中未配置通道: " + provider.code())));

        if (!providerConfig.enabled()) {
            throw new AiException("通道 [" + providerConfig.name() + "] 当前未启用");
        }

        AiClient client = buildClient(providerConfig, model);
        String effectiveModel = client.resolveModel(model);
        log.info("Invoking AI provider={} model={} promptLen={}",
                provider.code(), effectiveModel, prompt.length());
        long startNs = System.nanoTime();
        String reply = client.call(prompt, model);
        long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
        log.info("Completed AI provider={} model={} durationMs={} replyLen={}",
                provider.code(), effectiveModel, durationMs, reply.length());
        return new AiCallResult(null, provider, effectiveModel, durationMs, reply);
    }

    private AiCallResult executeInstance(ModelInstanceEntity instance, String prompt) {
        ProviderConfigEntity providerConfig = providerRepository.findById(instance.providerConfigId())
                .orElseThrow(() -> new AiException("实例关联的通道配置不存在: " + instance.providerConfigId()));

        AvailabilityStatus status = managementService.evaluateAvailability(instance, providerConfig);
        if (!status.available()) {
            throw new AiException("模型实例 [" + instance.instanceKey() + "] 当前不可用: " + status.statusMessage());
        }

        AiClient client = buildClient(providerConfig, instance.modelId());
        String effectiveModel = client.resolveModel(instance.modelId());
        log.info("Invoking AI instance={} provider={} model={} promptLen={}",
                instance.instanceKey(), providerConfig.providerType().code(), effectiveModel, prompt.length());
        long startNs = System.nanoTime();
        String reply = client.call(prompt, instance.modelId());
        long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
        log.info("Completed AI instance={} provider={} model={} durationMs={} replyLen={}",
                instance.instanceKey(), providerConfig.providerType().code(), effectiveModel, durationMs, reply.length());
        return new AiCallResult(
                instance.instanceKey(),
                providerConfig.providerType(),
                effectiveModel,
                durationMs,
                reply
        );
    }

    private AiClient buildClient(ProviderConfigEntity config, String fallbackModel) {
        Duration timeout = Duration.ofSeconds(Math.max(1, config.timeoutSeconds()));
        String defaultModel = (fallbackModel != null && !fallbackModel.isBlank())
                ? fallbackModel.trim()
                : defaultModelForType(config.providerType());

        return switch (config.providerType()) {
            case OPENAI -> {
                HttpProviderProperties props = new HttpProviderProperties(
                        config.baseUrl(), defaultModel, timeout, config.maxTokens());
                props.setApiKey(config.apiKey());
                yield new OpenAiHttpClient(props, httpJsonSupport);
            }
            case ANTHROPIC -> {
                HttpProviderProperties props = new HttpProviderProperties(
                        config.baseUrl(), defaultModel, timeout, config.maxTokens());
                props.setApiKey(config.apiKey());
                yield new AnthropicHttpClient(props, httpJsonSupport);
            }
            case GEMINI -> {
                HttpProviderProperties props = new HttpProviderProperties(
                        config.baseUrl(), defaultModel, timeout, config.maxTokens());
                props.setApiKey(config.apiKey());
                yield new GeminiHttpClient(props, httpJsonSupport);
            }
            case AGY_CLI -> new AgyCliClient(
                    new CliProviderProperties(config.commandPath(), defaultModel, timeout),
                    cliExecutor,
                    objectMapper
            );
            case CLAUDE_CLI -> new ClaudeCliClient(
                    new CliProviderProperties(config.commandPath(), stripDefaultSentinel(defaultModel), timeout),
                    cliExecutor,
                    objectMapper
            );
            case CODEX_CLI -> new CodexCliClient(
                    new CliProviderProperties(config.commandPath(), stripDefaultSentinel(defaultModel), timeout),
                    cliExecutor
            );
        };
    }

    private static String stripDefaultSentinel(String model) {
        return "default".equalsIgnoreCase(model) ? "" : model;
    }

    private static String defaultModelForType(AiProvider provider) {
        return switch (provider) {
            case AGY_CLI -> "gemini-4-carbon-high";
            case OPENAI -> "gpt-4o";
            case ANTHROPIC -> "claude-sonnet-4-20250514";
            case GEMINI -> "gemini-4-carbon";
            case CLAUDE_CLI, CODEX_CLI -> "";
        };
    }

    private static void validatePrompt(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("prompt must not be blank");
        }
    }
}
