package me.mzj.baton.lang.ai;

import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 按 {@link AiCallKind} 注册和查找具体 AI 调用契约的注册表（计划 4.5、5.2、5.3、5.4、5.5、5.6、6.1、6.2、6.3）：
 * <ul>
 *   <li>{@link #withDefaultContracts()} 返回不可变的默认单例，按枚举顺序预注册 {@link ExtractCallContract}（{@code "抽取"}）、
 *       {@link SelectCallContract}（{@code "选择"}）、{@link LocateSourceCallContract}（{@code "定位出处"}）、
 *       {@link ListItemsCallContract}（{@code "列项"}）、{@link InferCallContract}（{@code "推断"}）、
 *       {@link GenerateGuideQuestionCallContract}（{@code "生成引导问题"}）、
 *       {@link FieldCheckNlCallContract}（{@code "字段校验（自然语言）"}）、
 *       {@link TypeCheckNlCallContract}（{@code "类型校验（自然语言）"}）、
 *       {@link VerifyInferenceCallContract}（{@code "推断核验"}）、
 *       {@link VerifyLookbackAttributionCallContract}（{@code "回查核验（归属）"}）、
 *       {@link VerifyListCompletenessCallContract}（{@code "列全核验"}）、
 *       {@link VerifyReconstructionCallContract}（{@code "还原检查"}）与
 *       {@link DetermineImpactScopeCallContract}（{@code "影响范围判定"}）；</li>
 *   <li>{@link #createMutable()} 与 {@link #createMutableWithDefaults()} 创建独立可变注册表，供后续步骤扩展具体调用及单测注入扩展契约。</li>
 * </ul>
 */
public final class AiCallContractRegistry {

    private static final AiCallContractRegistry DEFAULT_INSTANCE = createMutableWithDefaults()
            .freeze();

    private static final AiCallContractRegistry EMPTY_INSTANCE = new AiCallContractRegistry(true);

    private final EnumMap<AiCallKind, AiCallContract> contracts = new EnumMap<>(AiCallKind.class);
    private boolean frozen;

    private AiCallContractRegistry(boolean frozen) {
        this.frozen = frozen;
    }

    public static AiCallContractRegistry withDefaultContracts() {
        return DEFAULT_INSTANCE;
    }

    public static AiCallContractRegistry empty() {
        return EMPTY_INSTANCE;
    }

    public static AiCallContractRegistry createMutable() {
        return new AiCallContractRegistry(false);
    }

    public static AiCallContractRegistry createMutableWithDefaults() {
        return createMutable()
                .register(ExtractCallContract.INSTANCE)
                .register(SelectCallContract.INSTANCE)
                .register(LocateSourceCallContract.INSTANCE)
                .register(ListItemsCallContract.INSTANCE)
                .register(InferCallContract.INSTANCE)
                .register(GenerateGuideQuestionCallContract.INSTANCE)
                .register(FieldCheckNlCallContract.INSTANCE)
                .register(TypeCheckNlCallContract.INSTANCE)
                .register(VerifyInferenceCallContract.INSTANCE)
                .register(VerifyLookbackAttributionCallContract.INSTANCE)
                .register(VerifyListCompletenessCallContract.INSTANCE)
                .register(VerifyReconstructionCallContract.INSTANCE)
                .register(DetermineImpactScopeCallContract.INSTANCE);
    }

    public synchronized AiCallContractRegistry register(AiCallContract contract) {
        Objects.requireNonNull(contract, "contract");
        AiCallKind kind = Objects.requireNonNull(contract.kind(), "contract.kind()");
        if (frozen) {
            throw new IllegalStateException("AI 调用契约注册表已冻结，禁止修改: " + kind.label());
        }
        if (contracts.containsKey(kind)) {
            throw new IllegalStateException("AI 调用契约已注册，禁止重复覆盖: " + kind.label());
        }
        contracts.put(kind, contract);
        return this;
    }

    public synchronized AiCallContractRegistry freeze() {
        this.frozen = true;
        return this;
    }

    public synchronized boolean isFrozen() {
        return frozen;
    }

    public synchronized boolean isRegistered(AiCallKind kind) {
        Objects.requireNonNull(kind, "kind");
        return contracts.containsKey(kind);
    }

    public synchronized Optional<AiCallContract> find(AiCallKind kind) {
        Objects.requireNonNull(kind, "kind");
        return Optional.ofNullable(contracts.get(kind));
    }

    public synchronized Optional<AiCallContract> findByLabel(String callKindLabel) {
        return AiCallKind.tryFromLabel(callKindLabel).flatMap(this::find);
    }

    public synchronized AiCallContract requireSupported(String callKindLabel) {
        if (callKindLabel == null) {
            throw new AiException(AiErrorCode.AI_CALL_KIND_UNSUPPORTED, "call_kind 不能为空");
        }
        return findByLabel(callKindLabel)
                .orElseThrow(() -> new AiException(
                        AiErrorCode.AI_CALL_KIND_UNSUPPORTED,
                        "当前未支持或未注册的 AI 调用种类: " + callKindLabel
                ));
    }

    public synchronized List<AiCallKind> registeredKinds() {
        return List.copyOf(contracts.keySet());
    }
}
