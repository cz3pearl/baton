package me.mzj.baton.ai;

import me.mzj.baton.ai.AiCapabilityProvider.ConfigField;
import me.mzj.baton.ai.AiCapabilityProvider.PingResult;
import me.mzj.baton.model.Models.RuntimeConfig;
import me.mzj.baton.store.FileTaskStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可插拔 AI 能力提供方注册表（Open-Closed Provider Registry）。
 *
 * 符合开闭原则：新增任意 AI 能力（新模型厂商、新 CLI Agent、MCP 运行时）只需注册新实例，
 * 无需修改注册表、编排引擎或存储层代码。
 */
public final class AiProviderRegistry {

    public static final String AUTO_MODE = "auto";

    private final FileTaskStore store;
    private final Map<String, AiCapabilityProvider> providers = new LinkedHashMap<>();
    private volatile RuntimeConfig config;

    public AiProviderRegistry(FileTaskStore store) {
        this.store = store;
        this.config = store.loadRuntimeConfig();
    }

    /**
     * 按优先级顺序注册 AI 能力提供方（在 auto 模式下，排在前面且 isReady() 为 true 的优先被选中）。
     */
    public synchronized AiProviderRegistry register(AiCapabilityProvider provider) {
        providers.put(provider.id(), provider);
        Map<String, String> saved = config.providerSettings.getOrDefault(provider.id(), Map.of());
        provider.applyConfig(saved);
        return this;
    }

    public RuntimeConfig getConfig() {
        return config;
    }

    @SuppressWarnings("unchecked")
    public synchronized RuntimeConfig updateConfig(Map<String, Object> patch) throws IOException {
        if (patch.containsKey("activeProvider")) {
            String p = String.valueOf(patch.get("activeProvider")).trim();
            if (!p.isBlank()) {
                if (!AUTO_MODE.equalsIgnoreCase(p) && !providers.containsKey(p)) {
                    throw new IllegalArgumentException("未知的 AI 提供方 ID: " + p);
                }
                config.activeProvider = AUTO_MODE.equalsIgnoreCase(p) ? AUTO_MODE : p;
            }
        }
        if (patch.containsKey("defaultModel")) {
            String m = String.valueOf(patch.get("defaultModel")).trim();
            if (!m.isBlank()) {
                config.defaultModel = m;
            }
        }
        if (patch.get("providerSettings") instanceof Map<?, ?> allSettings) {
            for (Map.Entry<?, ?> entry : allSettings.entrySet()) {
                String providerId = String.valueOf(entry.getKey());
                if (entry.getValue() instanceof Map<?, ?> kvMap) {
                    mergeProviderSettings(providerId, (Map<Object, Object>) kvMap);
                }
            }
        }
        // 便捷单提供方配置更新：{ "providerId": "...", "settings": { ... } }
        if (patch.containsKey("providerId") && patch.get("settings") instanceof Map<?, ?> singleSettings) {
            String providerId = String.valueOf(patch.get("providerId")).trim();
            mergeProviderSettings(providerId, (Map<Object, Object>) singleSettings);
        }

        store.saveRuntimeConfig(config);
        return config;
    }

    private void mergeProviderSettings(String providerId, Map<Object, Object> incoming) {
        AiCapabilityProvider provider = providers.get(providerId);
        if (provider == null) {
            throw new IllegalArgumentException("未知的 AI 提供方 ID: " + providerId);
        }
        Map<String, String> target = config.providerSettings.computeIfAbsent(providerId, k -> new LinkedHashMap<>());
        for (Map.Entry<Object, Object> e : incoming.entrySet()) {
            String k = String.valueOf(e.getKey()).trim();
            String v = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
            // 若是敏感字段且前端传空字符串，保留内存中已有凭据不覆盖
            if (RuntimeConfig.isSecretKey(k) && v.isBlank()) {
                continue;
            }
            target.put(k, v);
        }
        provider.applyConfig(target);
    }

    public AiCapabilityProvider resolveActiveProvider() {
        String selected = config.activeProvider;
        if (selected != null && !selected.isBlank() && !AUTO_MODE.equalsIgnoreCase(selected)) {
            AiCapabilityProvider explicit = providers.get(selected);
            if (explicit != null) {
                return explicit;
            }
        }
        // auto 模式：按注册顺序选取第一个已就绪的提供方
        for (AiCapabilityProvider p : providers.values()) {
            if (p.isReady()) {
                return p;
            }
        }
        throw new IllegalStateException("没有已就绪的 AI 能力提供方");
    }

    public PingResult pingProvider(String providerId) {
        AiCapabilityProvider target = (providerId == null || providerId.isBlank() || AUTO_MODE.equalsIgnoreCase(providerId))
                ? resolveActiveProvider()
                : providers.get(providerId);
        if (target == null) {
            return new PingResult(false, "未注册的 AI 提供方: " + providerId);
        }
        return target.ping();
    }

    public Map<String, Object> buildStatusSnapshot() {
        AiCapabilityProvider active = resolveActiveProvider();
        List<Map<String, Object>> providerList = new ArrayList<>();
        for (AiCapabilityProvider p : providers.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.id());
            item.put("displayName", p.displayName());
            item.put("kind", p.kind().name());
            item.put("ready", p.isReady());
            item.put("detail", p.statusDetail());
            List<Map<String, Object>> schema = new ArrayList<>();
            Map<String, String> currentVals = config.providerSettings.getOrDefault(p.id(), Map.of());
            for (ConfigField f : p.configSchema()) {
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("key", f.key());
                fm.put("label", f.label());
                fm.put("placeholder", f.placeholder());
                fm.put("secret", f.secret());
                fm.put("value", f.secret() ? "" : currentVals.getOrDefault(f.key(), ""));
                fm.put("hasSecretValue", f.secret() && !currentVals.getOrDefault(f.key(), "").isBlank());
                schema.add(fm);
            }
            item.put("configSchema", schema);
            providerList.add(item);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configuredProvider", config.activeProvider);
        m.put("defaultModel", config.defaultModel);
        m.put("activeProviderId", active.id());
        m.put("activeProviderName", active.displayName());
        m.put("activeProviderKind", active.kind().name());
        m.put("activeReady", active.isReady());
        m.put("providers", providerList);
        return m;
    }
}
