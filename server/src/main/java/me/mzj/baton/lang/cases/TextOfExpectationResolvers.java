package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.ExpectationResolver;

import java.util.Objects;
import java.util.function.Function;

/**
 * 供 {@code model.roundtrip} 与 {@code db.roundtrip} 共用的 {@code {"ok": {"text_of": ...}}} 期望解析器：
 * 各能力只需提供“目标用例输入 → 期望规范文本”的提取函数。
 */
final class TextOfExpectationResolvers {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private TextOfExpectationResolvers() {
    }

    static ExpectationResolver forInputTextExtractor(Function<JsonNode, String> targetInputTextExtractor) {
        Objects.requireNonNull(targetInputTextExtractor, "targetInputTextExtractor");
        return (currentCaseId, currentInput, rawExpect, siblingInputLookup) -> {
            if (rawExpect == null || !rawExpect.isObject()) {
                return new ExpectationResolver.ResolvedExpectation(
                        rawExpect == null ? NF.nullNode() : rawExpect,
                        null,
                        null
                );
            }
            JsonNode okNode = rawExpect.get("ok");
            if (okNode == null || !okNode.isObject() || okNode.size() != 1 || !okNode.has("text_of")) {
                return new ExpectationResolver.ResolvedExpectation(rawExpect, null, null);
            }
            JsonNode refNode = okNode.get("text_of");
            if (refNode == null || !refNode.isTextual() || refNode.textValue().isBlank()) {
                throw new IllegalArgumentException("用例 " + currentCaseId + " 的 text_of 必须是非空字符串");
            }
            String targetRef = refNode.textValue();
            JsonNode targetInput;
            if ("input".equals(targetRef)) {
                targetInput = currentInput;
            } else {
                targetInput = siblingInputLookup.apply(targetRef)
                        .orElseThrow(() -> new IllegalStateException(
                                "用例 " + currentCaseId + " 的 text_of 引用了同一用例组中不存在的用例编号: " + targetRef
                        ));
            }

            String expectedText = targetInputTextExtractor.apply(targetInput);
            ObjectNode expectedResponse = NF.objectNode();
            expectedResponse.set("ok", NF.objectNode().put("text", expectedText));
            Function<JsonNode, String> actualFormatter = actual -> {
                if (actual != null
                        && actual.isObject()
                        && actual.size() == 1
                        && actual.has("ok")
                        && actual.get("ok").isObject()
                        && actual.get("ok").has("text")
                        && actual.get("ok").get("text").isTextual()) {
                    return actual.get("ok").get("text").textValue();
                }
                return JsonResultComparator.formatJson(actual);
            };
            return new ExpectationResolver.ResolvedExpectation(expectedResponse, expectedText, actualFormatter);
        };
    }
}
