package me.mzj.baton.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import me.mzj.baton.ai.AiConfigManagementService.AvailabilityStatus;
import me.mzj.baton.ai.cli.AgyCliClient;
import me.mzj.baton.ai.cli.ClaudeCliClient;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.CodexCliClient;
import me.mzj.baton.ai.cli.GeminiCliClient;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;
import me.mzj.baton.ai.config.BatonAiProperties.HttpProviderProperties;
import me.mzj.baton.ai.http.AnthropicHttpClient;
import me.mzj.baton.ai.http.GeminiHttpClient;
import me.mzj.baton.ai.http.HttpJsonSupport;
import me.mzj.baton.ai.http.OpenAiHttpClient;
import me.mzj.baton.ai.model.AiCallLogEntity;
import me.mzj.baton.ai.model.AiCallLogSummaryView;
import me.mzj.baton.ai.model.ModelInstanceEntity;
import me.mzj.baton.ai.model.ProviderConfigEntity;
import me.mzj.baton.ai.repository.AiCallLogRepository;
import me.mzj.baton.ai.repository.ModelInstanceRepository;
import me.mzj.baton.ai.repository.ProviderConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

@Service
public class AiService {

    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    private static final String MDC_REQUEST_ID_KEY = "requestId";
    private static final int DEFAULT_LOG_LIMIT = 50;
    private static final int MAX_LOG_LIMIT = 200;

    private static final Logger log = LoggerFactory.getLogger(AiService.class);

    private final ProviderConfigRepository providerRepository;
    private final ModelInstanceRepository instanceRepository;
    private final AiCallLogRepository callLogRepository;
    private final AiConfigManagementService managementService;
    private final HttpJsonSupport httpJsonSupport;
    private final CliExecutor cliExecutor;
    private final ObjectMapper objectMapper;

    public AiService(
            ProviderConfigRepository providerRepository,
            ModelInstanceRepository instanceRepository,
            AiCallLogRepository callLogRepository,
            AiConfigManagementService managementService,
            HttpJsonSupport httpJsonSupport,
            CliExecutor cliExecutor,
            ObjectMapper objectMapper) {
        this.providerRepository = providerRepository;
        this.instanceRepository = instanceRepository;
        this.callLogRepository = callLogRepository;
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

    public record AiCallLogPage(List<AiCallLogSummaryView> items, long total, int limit, int offset) {
    }

    public AiCallLogPage listCallLogs(String status, String instanceKey, Integer limit, Integer offset) {
        String normalizedStatus = null;
        if (status != null && !status.isBlank()) {
            normalizedStatus = status.trim().toUpperCase(Locale.ROOT);
            if (!STATUS_SUCCESS.equals(normalizedStatus) && !STATUS_FAILED.equals(normalizedStatus)) {
                throw new IllegalArgumentException("不支持的调用状态筛选: " + status);
            }
        }
        int effectiveLimit = normalizeLimit(limit, DEFAULT_LOG_LIMIT, MAX_LOG_LIMIT);
        int effectiveOffset = normalizeOffset(offset);
        long total = callLogRepository.count(normalizedStatus, instanceKey);
        List<AiCallLogSummaryView> items = callLogRepository.findSummaries(
                normalizedStatus, instanceKey, effectiveLimit, effectiveOffset);
        return new AiCallLogPage(items, total, effectiveLimit, effectiveOffset);
    }

    private static int normalizeLimit(Integer limit, int defaultLimit, int maxLimit) {
        if (limit == null) {
            return defaultLimit;
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit 必须大于等于 1");
        }
        return Math.min(limit, maxLimit);
    }

    private static int normalizeOffset(Integer offset) {
        if (offset == null) {
            return 0;
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset 不能为负数");
        }
        return offset;
    }

    public AiCallLogEntity getCallLog(Long id) {
        return callLogRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("AI call log not found: " + id));
    }

    public AiCallResult callDefaultWithMetadata(String prompt) {
        validatePrompt(prompt);
        ModelInstanceEntity instance = instanceRepository.findDefaultInstance()
                .orElseGet(() -> {
                    String msg = "尚未配置系统默认模型调用实例";
                    persistCallLog(null, null, null, prompt, null, STATUS_FAILED, msg, 0L);
                    throw new AiException(msg);
                });
        return executeInstance(instance, prompt);
    }

    public AiCallResult callInstanceWithMetadata(String instanceKey, String prompt) {
        validatePrompt(prompt);
        if (instanceKey == null || instanceKey.isBlank()) {
            throw new IllegalArgumentException("instanceKey must not be blank");
        }
        String trimmedKey = instanceKey.trim();
        ModelInstanceEntity instance = instanceRepository.findByInstanceKey(trimmedKey)
                .orElseGet(() -> {
                    String msg = "未找到模型调用实例: " + trimmedKey;
                    persistCallLog(trimmedKey, null, null, prompt, null, STATUS_FAILED, msg, 0L);
                    throw new IllegalArgumentException(msg);
                });
        return executeInstance(instance, prompt);
    }

    /**
     * 供语言内核 AI 调用框架适配器专用的无直调日志执行入口：
     * 校验参数、实例与通道可用性后直接调用底层 {@link AiClient} 返回模型原始回复文本，
     * 全程不调用 {@code persistCallLog}（由框架层 {@code AiRuntimeService} 在同一事务内统一写入带调用元数据的框架日志）。
     */
    public String invokeInstanceRawForFramework(String instanceKey, String prompt) {
        validatePrompt(prompt);
        if (instanceKey == null || instanceKey.isBlank()) {
            throw new IllegalArgumentException("instanceKey must not be blank");
        }
        String trimmedKey = instanceKey.trim();
        ModelInstanceEntity instance = instanceRepository.findByInstanceKey(trimmedKey)
                .orElseThrow(() -> new IllegalArgumentException("未找到模型调用实例: " + trimmedKey));
        ProviderConfigEntity providerConfig = providerRepository.findById(instance.providerConfigId())
                .orElseThrow(() -> new AiException("实例关联的通道配置不存在: " + instance.providerConfigId()));

        AvailabilityStatus status = managementService.evaluateAvailability(instance, providerConfig);
        if (!status.available()) {
            throw new AiException("模型实例 [" + instance.instanceKey() + "] 当前不可用: " + status.statusMessage());
        }

        AiClient client = buildClient(providerConfig, instance.modelId());
        String providerType = providerConfig.providerType().code();
        String effectiveModel = client.resolveModel(instance.modelId());
        long startNs = System.nanoTime();
        log.info("Invoking framework AI instance={} provider={} model={} promptLen={}",
                instance.instanceKey(), providerType, effectiveModel, prompt.length());
        String reply = client.call(prompt, instance.modelId());
        if (reply == null) {
            throw new AiException("模型实例 [" + instance.instanceKey() + "] 返回了空响应 (null)");
        }
        long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
        log.info("Completed framework AI instance={} provider={} model={} durationMs={} replyLen={}",
                instance.instanceKey(), providerType, effectiveModel, durationMs, reply.length());
        return reply;
    }

    public AiCallResult callProviderWithMetadata(AiProvider provider, String model, String prompt) {
        if (provider == null) {
            throw new IllegalArgumentException("AI provider must not be null");
        }
        validatePrompt(prompt);

        long startNs = System.nanoTime();
        String effectiveModel = model;
        try {
            ProviderConfigEntity providerConfig = providerRepository.findFirstEnabledByType(provider)
                    .orElseGet(() -> providerRepository.findAll().stream()
                            .filter(p -> p.providerType() == provider)
                            .findFirst()
                            .orElseThrow(() -> new AiException("数据库中未配置通道: " + provider.code())));

            if (!providerConfig.enabled()) {
                throw new AiException("通道 [" + providerConfig.name() + "] 当前未启用");
            }

            AiClient client = buildClient(providerConfig, model);
            effectiveModel = client.resolveModel(model);
            log.info("Invoking AI provider={} model={} promptLen={}",
                    provider.code(), effectiveModel, prompt.length());
            String reply = client.call(prompt, model);
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("Completed AI provider={} model={} durationMs={} replyLen={}",
                    provider.code(), effectiveModel, durationMs, reply.length());
            persistCallLog(null, provider.code(), effectiveModel, prompt, reply, STATUS_SUCCESS, null, durationMs);
            return new AiCallResult(null, provider, effectiveModel, durationMs, reply);
        } catch (RuntimeException ex) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            persistCallLog(null, provider.code(), effectiveModel, prompt, null, STATUS_FAILED, ex.getMessage(), durationMs);
            throw ex;
        }
    }

    private AiCallResult executeInstance(ModelInstanceEntity instance, String prompt) {
        long startNs = System.nanoTime();
        String providerType = null;
        String effectiveModel = instance.modelId();
        try {
            ProviderConfigEntity providerConfig = providerRepository.findById(instance.providerConfigId())
                    .orElseThrow(() -> new AiException("实例关联的通道配置不存在: " + instance.providerConfigId()));
            providerType = providerConfig.providerType().code();

            AvailabilityStatus status = managementService.evaluateAvailability(instance, providerConfig);
            if (!status.available()) {
                throw new AiException("模型实例 [" + instance.instanceKey() + "] 当前不可用: " + status.statusMessage());
            }

            AiClient client = buildClient(providerConfig, instance.modelId());
            effectiveModel = client.resolveModel(instance.modelId());
            log.info("Invoking AI instance={} provider={} model={} promptLen={}",
                    instance.instanceKey(), providerType, effectiveModel, prompt.length());
            String reply = client.call(prompt, instance.modelId());
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("Completed AI instance={} provider={} model={} durationMs={} replyLen={}",
                    instance.instanceKey(), providerType, effectiveModel, durationMs, reply.length());
            persistCallLog(instance.instanceKey(), providerType, effectiveModel, prompt, reply, STATUS_SUCCESS, null, durationMs);
            return new AiCallResult(
                    instance.instanceKey(),
                    providerConfig.providerType(),
                    effectiveModel,
                    durationMs,
                    reply
            );
        } catch (RuntimeException ex) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            persistCallLog(instance.instanceKey(), providerType, effectiveModel, prompt, null, STATUS_FAILED, ex.getMessage(), durationMs);
            throw ex;
        }
    }

    private void persistCallLog(
            String instanceKey,
            String providerType,
            String modelId,
            String prompt,
            String reply,
            String status,
            String errorMessage,
            long durationMs) {
        try {
            String requestId = MDC.get(MDC_REQUEST_ID_KEY);
            callLogRepository.insert(new AiCallLogEntity(
                    null,
                    requestId,
                    instanceKey,
                    providerType,
                    modelId,
                    prompt,
                    reply,
                    status,
                    errorMessage,
                    durationMs,
                    null
            ));
        } catch (Exception ex) {
            log.error("Failed to persist AI call log (instance={} provider={} status={}): {}",
                    instanceKey, providerType, status, ex.getMessage(), ex);
        }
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
                    new CliProviderProperties(
                            validateOptionalCliCommand(AiProvider.AGY_CLI, config.commandPath()),
                            defaultModel,
                            timeout
                    ),
                    cliExecutor,
                    objectMapper
            );
            case GEMINI_CLI -> new GeminiCliClient(
                    new CliProviderProperties(
                            validateOptionalCliCommand(AiProvider.GEMINI_CLI, config.commandPath()),
                            stripDefaultSentinel(defaultModel),
                            timeout
                    ),
                    cliExecutor,
                    objectMapper
            );
            case CLAUDE_CLI -> new ClaudeCliClient(
                    new CliProviderProperties(
                            validateOptionalCliCommand(AiProvider.CLAUDE_CLI, config.commandPath()),
                            stripDefaultSentinel(defaultModel),
                            timeout
                    ),
                    cliExecutor,
                    objectMapper
            );
            case CODEX_CLI -> new CodexCliClient(
                    new CliProviderProperties(
                            validateOptionalCliCommand(AiProvider.CODEX_CLI, config.commandPath()),
                            stripDefaultSentinel(defaultModel),
                            timeout
                    ),
                    cliExecutor
            );
        };
    }

    private static String validateOptionalCliCommand(AiProvider provider, String commandPath) {
        if (commandPath == null || commandPath.isBlank()) {
            return "";
        }
        return CliExecutor.validateCliCommandPath(provider, commandPath);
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
            case CLAUDE_CLI, CODEX_CLI, GEMINI_CLI -> "";
        };
    }

    private static void validatePrompt(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("prompt must not be blank");
        }
    }
}
