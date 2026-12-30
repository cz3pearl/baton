package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 6.1 {@code "推断核验"}（{@link AiCallKind#VERIFY_INFERENCE}）的固定输入、固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、5，五、9，第六部分，{@code docs/tests/README.md} 三、10（四））。
 */
public final class VerifyInferenceCallContract implements AiCallContract {

    public static final VerifyInferenceCallContract INSTANCE = new VerifyInferenceCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "field",
            "inferred_value",
            "basis_fields",
            "evidence_quotes",
            "reasoning"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "field",
            "inferred_value",
            "basis_fields",
            "evidence_quotes",
            "reasoning"
    );

    private static final Set<String> INPUT_ALLOWED_EMPTY_LIST_KEYS = Set.of(
            "basis_fields"
    );

    private VerifyInferenceCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.VERIFY_INFERENCE;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        VerifyLookbackAttributionCallContract.checkDictKeys(
                rawInput,
                INPUT_EXACT_KEYS,
                INPUT_REQUIRED_KEYS,
                INPUT_ALLOWED_EMPTY_LIST_KEYS,
                AiErrorCode.FORMAT_VALUE_INVALID,
                "推断核验固定输入"
        );

        // 1. field（精确两键 ["name", "description"]，均不含英文双引号）
        ObjectNode canonField = VerifyLookbackAttributionCallContract.validateRequiredDescriptionFieldMeta(
                rawInput.get("field")
        );

        // 2. inferred_value（非空白且无控制字符，允许英文双引号）
        JsonNode ivNode = rawInput.get("inferred_value");
        if (ivNode == null
                || !ivNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(ivNode.textValue(), true)) {
            throw invalidInput("inferred_value 必须是非空白且无控制字符的字符串");
        }

        // 3. basis_fields（允许 []，内部 name 去重）
        ArrayNode canonBfs = VerifyLookbackAttributionCallContract.validateDedupNamedValues(
                rawInput.get("basis_fields"),
                new HashSet<>(),
                "basis_fields"
        );

        // 4. evidence_quotes（必填非空引文数组）
        ArrayNode canonEqs = VerifyLookbackAttributionCallContract.validateQuotesList(
                rawInput.get("evidence_quotes"),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "evidence_quotes"
        );

        // 5. reasoning（非空白且无控制字符，允许英文双引号）
        JsonNode rsnNode = rawInput.get("reasoning");
        if (rsnNode == null
                || !rsnNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), true)) {
            throw invalidInput("reasoning 必须是非空白且无控制字符的字符串");
        }

        ObjectNode out = NF.objectNode();
        out.set("field", canonField);
        out.put("inferred_value", ivNode.textValue());
        out.set("basis_fields", canonBfs);
        out.set("evidence_quotes", canonEqs);
        out.put("reasoning", rsnNode.textValue());
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        return VerifyLookbackAttributionCallContract.validateAndCanonicalizeConclusionReasonOutput(
                rawReplyText,
                "推断核验输出"
        );
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        JsonNode ivNode = copied.get("inferred_value");
        if (ivNode != null && ivNode.isTextual()) {
            copied.put("inferred_value", AiCacheFingerprints.stripIdsIfPositionString(ivNode.textValue()));
        }
        VerifyLookbackAttributionCallContract.stripNamedValueArray(copied.get("basis_fields"));
        return copied;
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }
}
