package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * 能力自定义期望解析器（例如将 {@code {"ok": {"text_of": "input" | 用例编号}}} 解析为目标输入原文并逐字比对，
 * 供 {@code model.roundtrip} 及后续 {@code db.roundtrip} 共用）。
 */
@FunctionalInterface
public interface ExpectationResolver {

    ResolvedExpectation resolve(
            String currentCaseId,
            JsonNode currentInput,
            JsonNode rawExpect,
            Function<String, Optional<JsonNode>> siblingInputLookup
    );

    record ResolvedExpectation(
            JsonNode expectedResponse,
            String expectedDisplayOverride,
            Function<JsonNode, String> actualDisplayFormatter
    ) {
        public ResolvedExpectation {
            Objects.requireNonNull(expectedResponse, "expectedResponse");
        }
    }
}
