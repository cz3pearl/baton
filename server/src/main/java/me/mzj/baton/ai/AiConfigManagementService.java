package me.mzj.baton.ai;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.ProcessCliExecutor;
import me.mzj.baton.ai.http.HttpJsonSupport;
import me.mzj.baton.ai.model.ModelInstanceEntity;
import me.mzj.baton.ai.model.ModelInstanceView;
import me.mzj.baton.ai.model.ProviderConfigEntity;
import me.mzj.baton.ai.model.ProviderConfigView;
import me.mzj.baton.ai.repository.ModelInstanceRepository;
import me.mzj.baton.ai.repository.ProviderConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AiConfigManagementService {

    private static final Logger log = LoggerFactory.getLogger(AiConfigManagementService.class);

    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");

    private final ProviderConfigRepository providerRepository;
    private final ModelInstanceRepository instanceRepository;
    private final CliExecutor cliExecutor;

    public AiConfigManagementService(
            ProviderConfigRepository providerRepository,
            ModelInstanceRepository instanceRepository,
            CliExecutor cliExecutor) {
        this.providerRepository = providerRepository;
        this.instanceRepository = instanceRepository;
        this.cliExecutor = cliExecutor;
    }

    public record ProviderUpsertCommand(
            String configKey,
            String name,
            String providerType,
            String baseUrl,
            String apiKey,
            Boolean clearApiKey,
            String commandPath,
            Integer timeoutSeconds,
            Integer maxTokens,
            Boolean enabled,
            String description
    ) {
    }

    public record InstanceUpsertCommand(
            String instanceKey,
            String name,
            Long providerConfigId,
            String modelId,
            Boolean isDefault,
            Boolean enabled,
            String description
    ) {
    }

    public record AvailabilityStatus(boolean available, String statusMessage) {
    }

    public List<ProviderConfigView> listProviders() {
        return providerRepository.findAll().stream()
                .map(ProviderConfigView::fromEntity)
                .toList();
    }

    public ProviderConfigEntity getProviderEntity(Long id) {
        return providerRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Provider config not found: " + id));
    }

    @Transactional
    public ProviderConfigView createProvider(ProviderUpsertCommand cmd) {
        validateProviderCommand(cmd, true);
        String key = cmd.configKey().trim();
        if (providerRepository.findByConfigKey(key).isPresent()) {
            throw new IllegalArgumentException("通道标识已存在: " + key);
        }
        AiProvider type = AiProvider.fromValue(cmd.providerType());
        ProviderConfigEntity toSave = buildProviderEntity(null, key, type, cmd, null);
        Long id = providerRepository.insert(toSave);
        log.info("Created AI provider config id={} key={} type={} enabled={}",
                id, key, type.code(), toSave.enabled());
        return ProviderConfigView.fromEntity(getProviderEntity(id));
    }

    @Transactional
    public ProviderConfigView updateProvider(Long id, ProviderUpsertCommand cmd) {
        ProviderConfigEntity existing = getProviderEntity(id);
        validateProviderCommand(cmd, false);

        String key = (cmd.configKey() != null && !cmd.configKey().isBlank())
                ? cmd.configKey().trim()
                : existing.configKey();
        if (!Objects.equals(existing.configKey(), key)) {
            validateKey(key, "configKey");
            if (providerRepository.findByConfigKey(key).isPresent()) {
                throw new IllegalArgumentException("通道标识已存在: " + key);
            }
        }

        AiProvider type = (cmd.providerType() != null && !cmd.providerType().isBlank())
                ? AiProvider.fromValue(cmd.providerType())
                : existing.providerType();

        ProviderConfigEntity updated = buildProviderEntity(id, key, type, cmd, existing);
        providerRepository.update(updated);
        log.info("Updated AI provider config id={} key={} type={} enabled={} hasApiKey={}",
                id, key, type.code(), updated.enabled(), updated.hasApiKey());
        return ProviderConfigView.fromEntity(getProviderEntity(id));
    }

    @Transactional
    public void deleteProvider(Long id) {
        ProviderConfigEntity existing = getProviderEntity(id);
        long refCount = instanceRepository.countByProviderConfigId(id);
        if (refCount > 0) {
            throw new IllegalArgumentException("该通道下仍有关联的 " + refCount + " 个模型实例，请先删除或调整关联实例");
        }
        providerRepository.deleteById(id);
        log.info("Deleted AI provider config id={} key={}", id, existing.configKey());
    }

    public List<ModelInstanceView> listInstances(boolean onlyAvailable) {
        Map<Long, ProviderConfigEntity> providerMap = providerRepository.findAll().stream()
                .collect(Collectors.toMap(ProviderConfigEntity::id, Function.identity()));

        List<ModelInstanceView> views = new ArrayList<>();
        for (ModelInstanceEntity instance : instanceRepository.findAll()) {
            ProviderConfigEntity provider = providerMap.get(instance.providerConfigId());
            ModelInstanceView view = toInstanceView(instance, provider);
            if (!onlyAvailable || view.available()) {
                views.add(view);
            }
        }
        return views;
    }

    public ModelInstanceView getInstanceView(Long id) {
        ModelInstanceEntity instance = getInstanceEntity(id);
        ProviderConfigEntity provider = providerRepository.findById(instance.providerConfigId()).orElse(null);
        return toInstanceView(instance, provider);
    }

    public ModelInstanceEntity getInstanceEntity(Long id) {
        return instanceRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Model instance not found: " + id));
    }

    @Transactional
    public ModelInstanceView createInstance(InstanceUpsertCommand cmd) {
        if (cmd == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        validateKey(cmd.instanceKey(), "instanceKey");
        String key = cmd.instanceKey().trim();
        if (instanceRepository.findByInstanceKey(key).isPresent()) {
            throw new IllegalArgumentException("实例标识已存在: " + key);
        }
        if (cmd.name() == null || cmd.name().isBlank()) {
            throw new IllegalArgumentException("实例名称不能为空");
        }
        if (cmd.providerConfigId() == null) {
            throw new IllegalArgumentException("providerConfigId 不能为空");
        }
        ProviderConfigEntity provider = getProviderEntity(cmd.providerConfigId());
        String modelId = normalizeModelId(cmd.modelId());
        boolean enabled = cmd.enabled() == null || cmd.enabled();
        boolean makeDefault = Boolean.TRUE.equals(cmd.isDefault());

        if (makeDefault) {
            ensureCanBeDefault(enabled, provider);
            instanceRepository.clearAllDefaults();
        }

        ModelInstanceEntity entity = new ModelInstanceEntity(
                null,
                key,
                cmd.name().trim(),
                provider.id(),
                modelId,
                makeDefault,
                enabled,
                trimToNull(cmd.description()),
                null,
                null
        );
        Long id = instanceRepository.insert(entity);
        log.info("Created AI model instance id={} key={} model={} enabled={} default={}",
                id, key, modelId, enabled, makeDefault);
        return getInstanceView(id);
    }

    @Transactional
    public ModelInstanceView updateInstance(Long id, InstanceUpsertCommand cmd) {
        if (cmd == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        ModelInstanceEntity existing = getInstanceEntity(id);

        String key = (cmd.instanceKey() != null && !cmd.instanceKey().isBlank())
                ? cmd.instanceKey().trim()
                : existing.instanceKey();
        if (!Objects.equals(existing.instanceKey(), key)) {
            validateKey(key, "instanceKey");
            if (instanceRepository.findByInstanceKey(key).isPresent()) {
                throw new IllegalArgumentException("实例标识已存在: " + key);
            }
        }

        String name = (cmd.name() != null && !cmd.name().isBlank()) ? cmd.name().trim() : existing.name();
        Long providerId = cmd.providerConfigId() != null ? cmd.providerConfigId() : existing.providerConfigId();
        ProviderConfigEntity provider = getProviderEntity(providerId);
        String modelId = (cmd.modelId() != null && !cmd.modelId().isBlank())
                ? normalizeModelId(cmd.modelId())
                : existing.modelId();
        boolean enabled = cmd.enabled() != null ? cmd.enabled() : existing.enabled();
        boolean makeDefault = cmd.isDefault() != null ? cmd.isDefault() : existing.isDefault();

        if (!enabled && makeDefault) {
            makeDefault = false;
        }
        if (makeDefault) {
            ensureCanBeDefault(enabled, provider);
            instanceRepository.clearAllDefaults();
        }

        String description = cmd.description() != null ? trimToNull(cmd.description()) : existing.description();

        ModelInstanceEntity updated = new ModelInstanceEntity(
                id,
                key,
                name,
                providerId,
                modelId,
                makeDefault,
                enabled,
                description,
                existing.createdAt(),
                existing.updatedAt()
        );
        instanceRepository.update(updated);
        log.info("Updated AI model instance id={} key={} model={} enabled={} default={}",
                id, key, modelId, enabled, makeDefault);
        return getInstanceView(id);
    }

    @Transactional
    public ModelInstanceView setDefaultInstance(Long id) {
        ModelInstanceEntity instance = getInstanceEntity(id);
        ProviderConfigEntity provider = getProviderEntity(instance.providerConfigId());
        ensureCanBeDefault(instance.enabled(), provider);
        instanceRepository.clearAllDefaults();
        instanceRepository.setDefaultById(id);
        log.info("Switched default AI model instance to id={} key={}", id, instance.instanceKey());
        return getInstanceView(id);
    }

    @Transactional
    public void deleteInstance(Long id) {
        ModelInstanceEntity existing = getInstanceEntity(id);
        instanceRepository.deleteById(id);
        log.info("Deleted AI model instance id={} key={}", id, existing.instanceKey());
    }

    public AvailabilityStatus evaluateAvailability(ModelInstanceEntity instance, ProviderConfigEntity provider) {
        if (provider == null) {
            return new AvailabilityStatus(false, "关联的通道配置不存在");
        }
        if (!instance.enabled()) {
            return new AvailabilityStatus(false, "实例已停用");
        }
        if (!provider.enabled()) {
            return new AvailabilityStatus(false, "所属通道 [" + provider.name() + "] 未启用");
        }
        if (provider.isHttpProvider()) {
            if (provider.baseUrl() == null || provider.baseUrl().isBlank()) {
                return new AvailabilityStatus(false, "所属通道尚未配置 Base URL");
            }
            if (!provider.hasApiKey()) {
                return new AvailabilityStatus(false, "所属通道 [" + provider.name() + "] 尚未配置 API Key");
            }
            return new AvailabilityStatus(true, "就绪（HTTP 接口配置完整）");
        }

        String cmd = (provider.commandPath() != null && !provider.commandPath().isBlank())
                ? provider.commandPath().trim()
                : defaultCliCommand(provider.providerType());
        try {
            cmd = CliExecutor.validateCliCommandPath(provider.providerType(), cmd);
        } catch (IllegalArgumentException ex) {
            return new AvailabilityStatus(false, ex.getMessage());
        }
        if (cliExecutor instanceof ProcessCliExecutor && !isCliExecutableFound(provider.providerType(), cmd)) {
            return new AvailabilityStatus(false, "本机未找到可执行命令: " + cmd);
        }
        return new AvailabilityStatus(true, "就绪（本机 CLI 可用）");
    }

    private void ensureCanBeDefault(boolean instanceEnabled, ProviderConfigEntity provider) {
        if (!instanceEnabled) {
            throw new IllegalArgumentException("停用状态的实例不能设为系统默认");
        }
        ModelInstanceEntity probe = new ModelInstanceEntity(
                0L, "probe", "probe", provider.id(), "probe", false, true, null, null, null);
        AvailabilityStatus status = evaluateAvailability(probe, provider);
        if (!status.available()) {
            throw new IllegalArgumentException("当前实例不可设为默认：" + status.statusMessage());
        }
    }

    private ModelInstanceView toInstanceView(ModelInstanceEntity instance, ProviderConfigEntity provider) {
        AvailabilityStatus status = evaluateAvailability(instance, provider);
        return new ModelInstanceView(
                instance.id(),
                instance.instanceKey(),
                instance.name(),
                instance.providerConfigId(),
                provider != null ? provider.configKey() : "",
                provider != null ? provider.name() : "未知通道",
                provider != null ? provider.providerType() : null,
                instance.modelId(),
                instance.isDefault(),
                instance.enabled(),
                status.available(),
                status.statusMessage(),
                instance.description(),
                instance.createdAt(),
                instance.updatedAt()
        );
    }

    private ProviderConfigEntity buildProviderEntity(
            Long id,
            String key,
            AiProvider type,
            ProviderUpsertCommand cmd,
            ProviderConfigEntity existing) {
        String name = (cmd.name() != null && !cmd.name().isBlank())
                ? cmd.name().trim()
                : (existing != null ? existing.name() : key);

        boolean isHttp = type == AiProvider.OPENAI || type == AiProvider.ANTHROPIC || type == AiProvider.GEMINI;

        String baseUrl = null;
        String apiKey = null;
        String commandPath = null;

        if (isHttp) {
            String rawBaseUrl = cmd.baseUrl() != null
                    ? trimToNull(cmd.baseUrl())
                    : (existing != null ? existing.baseUrl() : null);
            baseUrl = rawBaseUrl != null ? rawBaseUrl : defaultBaseUrl(type);
            HttpJsonSupport.buildEndpointUri(baseUrl, "/v1", "/check");

            if (Boolean.TRUE.equals(cmd.clearApiKey())) {
                apiKey = null;
            } else if (cmd.apiKey() != null && !cmd.apiKey().isBlank()) {
                apiKey = cmd.apiKey().trim();
            } else if (existing != null) {
                apiKey = existing.apiKey();
            }
        } else {
            String rawCmd = cmd.commandPath() != null
                    ? trimToNull(cmd.commandPath())
                    : (existing != null ? existing.commandPath() : null);
            commandPath = CliExecutor.validateCliCommandPath(
                    type,
                    rawCmd != null ? rawCmd : defaultCliCommand(type)
            );
        }

        int defaultTimeout = isHttp ? 120 : 180;
        int timeoutSeconds = cmd.timeoutSeconds() != null
                ? cmd.timeoutSeconds()
                : (existing != null ? existing.timeoutSeconds() : defaultTimeout);
        if (timeoutSeconds < 1 || timeoutSeconds > 3600) {
            throw new IllegalArgumentException("timeoutSeconds 需在 1 ~ 3600 秒之间");
        }

        Integer maxTokens = cmd.maxTokens() != null
                ? cmd.maxTokens()
                : (existing != null ? existing.maxTokens() : (type == AiProvider.ANTHROPIC ? 4096 : null));
        if (maxTokens != null && maxTokens <= 0) {
            maxTokens = null;
        }

        boolean enabled = cmd.enabled() != null
                ? cmd.enabled()
                : (existing == null || existing.enabled());

        String description = cmd.description() != null
                ? trimToNull(cmd.description())
                : (existing != null ? existing.description() : null);

        return new ProviderConfigEntity(
                id,
                key,
                name,
                type,
                baseUrl,
                apiKey,
                commandPath,
                timeoutSeconds,
                maxTokens,
                enabled,
                description,
                existing != null ? existing.createdAt() : null,
                existing != null ? existing.updatedAt() : null
        );
    }

    private static void validateProviderCommand(ProviderUpsertCommand cmd, boolean create) {
        if (cmd == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        if (create) {
            validateKey(cmd.configKey(), "configKey");
            if (cmd.name() == null || cmd.name().isBlank()) {
                throw new IllegalArgumentException("通道名称不能为空");
            }
            if (cmd.providerType() == null || cmd.providerType().isBlank()) {
                throw new IllegalArgumentException("providerType 不能为空");
            }
        }
    }

    private static void validateKey(String key, String fieldName) {
        if (key == null || key.isBlank() || !KEY_PATTERN.matcher(key.trim()).matches()) {
            throw new IllegalArgumentException(fieldName + " 格式不合法（仅允许字母、数字、点、下划线、短横线，且以字母数字开头）");
        }
    }

    private static String normalizeModelId(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId 不能为空");
        }
        String trimmed = modelId.trim();
        CliExecutor.validateOptionalModelFlagValue(trimmed);
        return trimmed;
    }

    private static String defaultBaseUrl(AiProvider type) {
        return switch (type) {
            case OPENAI -> "https://api.openai.com";
            case ANTHROPIC -> "https://api.anthropic.com";
            case GEMINI -> "https://generativelanguage.googleapis.com";
            default -> null;
        };
    }

    private static String defaultCliCommand(AiProvider type) {
        return switch (type) {
            case AGY_CLI -> "agy";
            case CLAUDE_CLI -> "claude";
            case CODEX_CLI -> "codex";
            default -> "";
        };
    }

    private static boolean isCliExecutableFound(AiProvider type, String command) {
        Path direct = Path.of(command);
        if (command.contains("/") || command.contains(File.separator)) {
            return Files.isRegularFile(direct) && Files.isExecutable(direct);
        }
        if (type == AiProvider.AGY_CLI && "agy".equals(command)) {
            Path localAgy = Path.of(System.getProperty("user.home", ""), ".gemini", "bin", "agy");
            if (Files.isRegularFile(localAgy) && Files.isExecutable(localAgy)) {
                return true;
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return false;
        }
        for (String dir : pathEnv.split(Pattern.quote(File.pathSeparator))) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir, command);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
