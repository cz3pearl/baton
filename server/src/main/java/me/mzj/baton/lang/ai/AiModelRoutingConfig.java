package me.mzj.baton.lang.ai;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 按 AI 调用种类选择模型实例的不可变路由配置（计划 4.5 与第九节“模型选择”）：
 * <p>
 * 生效优先级：单次调用显式传入的 {@code model_instance} &gt; 按 {@link AiCallKind} 配置的覆盖实例 &gt; {@link #defaultModelInstance()}。
 */
public final class AiModelRoutingConfig {

    public static final String FAKE_DEFAULT_INSTANCE = "fake-default";
    public static final String FAKE_PROVIDER_TYPE = "fake-ai";
    public static final String FAKE_MODEL_ID = "fake-script";

    public static final Pattern KEY_IDENT_64_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");

    private static final AiModelRoutingConfig FAKE_DEFAULT = new AiModelRoutingConfig(
            FAKE_DEFAULT_INSTANCE,
            Map.of()
    );

    private final String defaultModelInstance;
    private final Map<AiCallKind, String> overridesByKind;

    private AiModelRoutingConfig(String defaultModelInstance, Map<AiCallKind, String> overridesByKind) {
        if (!isValidKeyIdent64(defaultModelInstance)) {
            throw new IllegalArgumentException("非法的默认模型实例标识: " + defaultModelInstance);
        }
        Objects.requireNonNull(overridesByKind, "overridesByKind");
        EnumMap<AiCallKind, String> copy = new EnumMap<>(AiCallKind.class);
        for (Map.Entry<AiCallKind, String> entry : overridesByKind.entrySet()) {
            AiCallKind kind = Objects.requireNonNull(entry.getKey(), "override key");
            String instanceKey = entry.getValue();
            if (!isValidKeyIdent64(instanceKey)) {
                throw new IllegalArgumentException(
                        "调用种类 " + kind.label() + " 绑定的模型实例标识不合法: " + instanceKey
                );
            }
            copy.put(kind, instanceKey);
        }
        this.defaultModelInstance = defaultModelInstance;
        this.overridesByKind = Collections.unmodifiableMap(copy);
    }

    public static AiModelRoutingConfig fakeDefault() {
        return FAKE_DEFAULT;
    }

    public static AiModelRoutingConfig ofDefault(String defaultModelInstance) {
        return new AiModelRoutingConfig(defaultModelInstance, Map.of());
    }

    public static AiModelRoutingConfig of(
            String defaultModelInstance,
            Map<AiCallKind, String> overridesByKind
    ) {
        return new AiModelRoutingConfig(defaultModelInstance, overridesByKind);
    }

    public static boolean isValidKeyIdent64(String key) {
        return key != null && KEY_IDENT_64_PATTERN.matcher(key).matches();
    }

    public String defaultModelInstance() {
        return defaultModelInstance;
    }

    public Map<AiCallKind, String> overridesByKind() {
        return overridesByKind;
    }

    /**
     * 按“显式传参覆盖 &gt; 按调用种类路由 &gt; 默认模型实例”三级优先级解析最终模型实例标识。
     */
    public String resolveModelInstance(AiCallKind callKind, String explicitModelInstance) {
        Objects.requireNonNull(callKind, "callKind");
        if (explicitModelInstance != null) {
            return explicitModelInstance;
        }
        String kindOverride = overridesByKind.get(callKind);
        return kindOverride != null ? kindOverride : defaultModelInstance;
    }
}
