package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * baton-cases/1 用例运行器：按能力名分派、严格比较结果并自动执行正例往返检查。
 * 供 JUnit 5 动态测试与后续验证台（计划 1.2）共用同一套执行与比较逻辑。
 */
public final class CaseRunner {

    private final Map<String, Function<JsonNode, JsonNode>> capabilities;
    private final Map<String, RoundtripCheck> roundtrips;

    public CaseRunner(
            Map<String, Function<JsonNode, JsonNode>> capabilities,
            Map<String, RoundtripCheck> roundtrips
    ) {
        this.capabilities = Collections.unmodifiableMap(new LinkedHashMap<>(
                Objects.requireNonNull(capabilities, "capabilities")
        ));
        this.roundtrips = Collections.unmodifiableMap(new LinkedHashMap<>(
                Objects.requireNonNull(roundtrips, "roundtrips")
        ));
    }

    /**
     * 创建包含当前已实现能力（计划 1.1：词法层六个能力）的默认运行器。
     */
    public static CaseRunner createDefault() {
        return new CaseRunner(LexCapabilities.functions(), LexCapabilities.roundtrips());
    }

    public CaseRunResult runCase(CaseGroupFile.CaseItem item) {
        Objects.requireNonNull(item, "item");
        String cap = item.capability();
        Function<JsonNode, JsonNode> fn = capabilities.get(cap);
        if (fn == null) {
            return new CaseRunResult(
                    item.id(),
                    cap,
                    item.title(),
                    false,
                    "未实现的能力: " + cap,
                    JsonResultComparator.formatJson(item.expect()),
                    "<未实现能力: " + cap + ">",
                    null
            );
        }

        JsonNode actual = fn.apply(item.input());
        if (!JsonResultComparator.equalsStrict(item.expect(), actual)) {
            return new CaseRunResult(
                    item.id(),
                    cap,
                    item.title(),
                    false,
                    "结果与期望不一致",
                    JsonResultComparator.formatJson(item.expect()),
                    JsonResultComparator.formatJson(actual),
                    actual
            );
        }

        JsonNode expectedOk = item.expect().get("ok");
        RoundtripCheck rt = roundtrips.get(cap);
        if (expectedOk != null && rt != null) {
            String sourceText = rt.sourceExtractor().apply(item.input());
            String regenerated = rt.regenerator().apply(item.input(), actual.get("ok"));
            if (!Objects.equals(sourceText, regenerated)) {
                return new CaseRunResult(
                        item.id(),
                        cap,
                        item.title(),
                        false,
                        "往返检查失败：由结果重新生成的字符串与输入不同",
                        sourceText,
                        regenerated,
                        actual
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
                actual
        );
    }

    public record RoundtripCheck(
            Function<JsonNode, String> sourceExtractor,
            BiFunction<JsonNode, JsonNode, String> regenerator
    ) {
        public RoundtripCheck {
            Objects.requireNonNull(sourceExtractor, "sourceExtractor");
            Objects.requireNonNull(regenerator, "regenerator");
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
            JsonNode actualResponse
    ) {
    }
}
