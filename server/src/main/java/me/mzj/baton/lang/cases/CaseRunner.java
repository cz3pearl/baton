package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CallTraceNode;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.ExpectationResolver;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.capability.RoundtripCheck;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * baton-cases/1 用例运行器：按能力注册表分派、记录调用链、严格比较结果并自动执行正例往返检查。
 * 供 JUnit 5 动态测试与验证台（计划 1.2）共用同一套执行与比较逻辑。
 */
public final class CaseRunner {

    private final CapabilityRegistry registry;

    public CaseRunner(CapabilityRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * 创建基于产品默认能力注册表的运行器。
     */
    public static CaseRunner createDefault() {
        return new CaseRunner(DefaultCapabilities.registry());
    }

    public CapabilityRegistry registry() {
        return registry;
    }

    public CaseRunResult runCase(CaseGroupFile.CaseItem item) {
        return runCase(item, Map.of());
    }

    public CaseRunResult runCase(
            CaseGroupFile.CaseItem item,
            Map<String, CaseGroupFile.CaseItem> groupCasesById
    ) {
        Objects.requireNonNull(item, "item");
        Map<String, CaseGroupFile.CaseItem> safeGroupMap =
                groupCasesById == null ? Map.of() : groupCasesById;
        String cap = item.capability();
        Optional<RegisteredCapability> regOpt = registry.find(cap);
        if (regOpt.isEmpty()) {
            return new CaseRunResult(
                    item.id(),
                    cap,
                    item.title(),
                    false,
                    "未实现的能力: " + cap,
                    JsonResultComparator.formatJson(item.expect()),
                    "<未实现能力: " + cap + ">",
                    null,
                    null,
                    null,
                    null
            );
        }

        RegisteredCapability registered = regOpt.get();
        CallContext ctx = registry.newCallContext();
        JsonNode actual = null;
        try {
            actual = ctx.call(cap, item.input());

            JsonNode expectedNode = item.expect();
            String customExpectedDisplay = null;
            Function<JsonNode, String> customActualFormatter = null;
            ExpectationResolver resolver = registered.expectationResolver();
            if (resolver != null) {
                ExpectationResolver.ResolvedExpectation resolved = resolver.resolve(
                        item.id(),
                        item.input(),
                        item.expect(),
                        refId -> Optional.ofNullable(safeGroupMap.get(refId)).map(CaseGroupFile.CaseItem::input)
                );
                expectedNode = resolved.expectedResponse();
                customExpectedDisplay = resolved.expectedDisplayOverride();
                customActualFormatter = resolved.actualDisplayFormatter();
            }

            if (!JsonResultComparator.equalsStrict(expectedNode, actual)) {
                String expectedDisp = customExpectedDisplay != null
                        ? customExpectedDisplay
                        : JsonResultComparator.formatJson(expectedNode);
                String actualDisp = customActualFormatter != null
                        ? customActualFormatter.apply(actual)
                        : JsonResultComparator.formatJson(actual);
                return new CaseRunResult(
                        item.id(),
                        cap,
                        item.title(),
                        false,
                        "结果与期望不一致",
                        expectedDisp,
                        actualDisp,
                        actual,
                        null,
                        null,
                        ctx.rootTrace()
                );
            }

            PostStateVerifier postStateVerifier = registered.postStateVerifier();
            if (postStateVerifier != null) {
                Optional<PostStateVerifier.PostStateMismatch> mismatch =
                        postStateVerifier.verify(item.input(), actual, ctx.attachments());
                if (mismatch.isPresent()) {
                    PostStateVerifier.PostStateMismatch m = mismatch.get();
                    return new CaseRunResult(
                            item.id(),
                            cap,
                            item.title(),
                            false,
                            "类型库后状态核对失败：" + m.summary(),
                            m.expectedDisplay(),
                            m.actualDisplay(),
                            actual,
                            null,
                            null,
                            ctx.rootTrace()
                    );
                }
            }

            String regeneratedText = null;
            Boolean roundtripMatched = null;
            JsonNode expectedOk = item.expect().get("ok");
            RoundtripCheck rt = registered.roundtrip();
            if (expectedOk != null && rt != null) {
                String sourceText = rt.sourceExtractor().apply(item.input());
                regeneratedText = rt.regenerator().apply(item.input(), actual.get("ok"));
                roundtripMatched = Objects.equals(sourceText, regeneratedText);
                if (!roundtripMatched) {
                    return new CaseRunResult(
                            item.id(),
                            cap,
                            item.title(),
                            false,
                            "往返检查失败：由结果重新生成的字符串与输入不同",
                            sourceText,
                            regeneratedText,
                            actual,
                            regeneratedText,
                            false,
                            ctx.rootTrace()
                    );
                }
            }

            return new CaseRunResult(
                    item.id(),
                    cap,
                    item.title(),
                    true,
                    null,
                    null,
                    null,
                    actual,
                    regeneratedText,
                    roundtripMatched,
                    ctx.rootTrace()
            );
        } catch (RuntimeException ex) {
            String reason = "运行异常：" + ex.getClass().getSimpleName() + ": " + ex.getMessage();
            return new CaseRunResult(
                    item.id(),
                    cap,
                    item.title(),
                    false,
                    reason,
                    JsonResultComparator.formatJson(item.expect()),
                    actual != null ? JsonResultComparator.formatJson(actual) : "<" + reason + ">",
                    actual,
                    null,
                    null,
                    ctx.rootTrace()
            );
        }
    }

    public record CaseRunResult(
            String caseId,
            String capability,
            String title,
            boolean passed,
            String failureReason,
            String expectedDisplay,
            String actualDisplay,
            JsonNode actualResponse,
            String regeneratedText,
            Boolean roundtripMatched,
            CallTraceNode trace
    ) {
    }
}
