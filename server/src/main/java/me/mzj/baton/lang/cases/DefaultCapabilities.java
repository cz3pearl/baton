package me.mzj.baton.lang.cases;

import me.mzj.baton.lang.capability.CapabilityRegistry;

/**
 * 产品唯一的能力注册表入口（同源供 CaseRunner、LangCaseTest 与验证台共用）。
 */
public final class DefaultCapabilities {

    private static final CapabilityRegistry REGISTRY = buildRegistry();

    private DefaultCapabilities() {
    }

    public static CapabilityRegistry registry() {
        return REGISTRY;
    }

    private static CapabilityRegistry buildRegistry() {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LexCapabilities.registerAll(builder);
        SyntaxCapabilities.registerAll(builder);
        ModelCapabilities.registerAll(builder);
        CheckCapabilities.registerAll(builder);
        DbCapabilities.registerAll(builder);
        LibraryCapabilities.registerAll(builder);
        LinkCapabilities.registerAll(builder);
        SrcCapabilities.registerAll(builder);
        InstCapabilities.registerAll(builder);
        EvalCapabilities.registerAll(builder);
        ProbCapabilities.registerAll(builder);
        AiCapabilities.registerAll(builder);
        UnitCapabilities.registerAll(builder);
        RunCapabilities.registerAll(builder);
        return builder.build();
    }
}
