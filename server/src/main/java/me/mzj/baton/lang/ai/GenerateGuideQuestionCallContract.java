package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.prob.ProblemHandTo;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemPhase;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 6.2 {@code "生成引导问题"}（{@link AiCallKind#GENERATE_GUIDE_QUESTION}）的固定输入、跨输入固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、13，第六部分，{@code docs/tests/README.md} 三、10（三））。
 */
public final class GenerateGuideQuestionCallContract implements AiCallContract {

    public static final GenerateGuideQuestionCallContract INSTANCE = new GenerateGuideQuestionCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "problem",
            "field",
            "asked_questions"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "problem",
            "field",
            "asked_questions"
    );

    private static final Set<String> INPUT_ALLOWED_EMPTY_LIST_KEYS = Set.of(
            "asked_questions"
    );

    private static final Set<String> FIELD_ALLOWED_KEYS = Set.of(
            "name",
            "description",
            "fill_mode",
            "type",
            "options"
    );

    private static final List<String> FIELD_REQUIRED_KEYS = List.of(
            "name",
            "fill_mode"
    );

    private static final Set<String> SELECT_FIELD_EXACT_KEYS = Set.of(
            "name",
            "description",
            "fill_mode",
            "options"
    );

    private static final List<String> SELECT_FIELD_REQUIRED_KEYS = List.of(
            "name",
            "description",
            "fill_mode",
            "options"
    );

    private static final Set<String> FIELD_TYPE_EXACT_KEYS = Set.of(
            "base"
    );

    private static final List<String> FIELD_TYPE_REQUIRED_KEYS = List.of(
            "base"
    );

    private static final Set<String> EXTRACT_OUTPUT_EXACT_KEYS = Set.of(
            "question"
    );

    private static final List<String> EXTRACT_OUTPUT_REQUIRED_KEYS = List.of(
            "question"
    );

    private static final Set<String> SELECT_OUTPUT_EXACT_KEYS = Set.of(
            "question",
            "options"
    );

    private static final List<String> SELECT_OUTPUT_REQUIRED_KEYS = List.of(
            "question",
            "options"
    );

    private GenerateGuideQuestionCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.GENERATE_GUIDE_QUESTION;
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
                "生成引导问题固定输入"
        );

        // 1. problem（支持可选 candidate_sources，且 kind 仅限填写期默认交用户的 6 类问题）
        ObjectNode canonProb = ExtractCallContract.validateAndCanonicalizePreviousProblem(
                rawInput.get("problem"),
                true
        );
        ProblemKind probKind = ProblemKind.tryFromLabel(canonProb.get("kind").textValue())
                .orElseThrow(() -> invalidInput("problem.kind 不合法"));
        if (probKind.phase() != ProblemPhase.FILLING || probKind.defaultHandTo() != ProblemHandTo.USER) {
            throw invalidInput("problem.kind 必须属于填写期交用户的 6 类问题之一: " + probKind.label());
        }

        // 2. field
        JsonNode fldNode = rawInput.get("field");
        VerifyLookbackAttributionCallContract.checkDictKeys(
                fldNode,
                FIELD_ALLOWED_KEYS,
                FIELD_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "field"
        );
        JsonNode nameNode = fldNode.get("name");
        if (nameNode == null
                || !nameNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
            throw invalidInput("field.name 必须是不含英文双引号的合法普通文本");
        }
        JsonNode fmNode = fldNode.get("fill_mode");
        if (fmNode == null || !fmNode.isTextual()) {
            throw invalidInput("field.fill_mode 必须是字符串");
        }
        String fillMode = fmNode.textValue();

        ObjectNode canonField = NF.objectNode();
        if ("抽取".equals(fillMode)) {
            if (fldNode.has("options")) {
                throw invalidInput("field.fill_mode 为 '抽取' 时禁止携带 options");
            }
            canonField.put("name", nameNode.textValue());
            if (fldNode.has("description")) {
                JsonNode descNode = fldNode.get("description");
                if (descNode == null
                        || !descNode.isTextual()
                        || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
                    throw invalidInput("field.description 必须是不含英文双引号的合法普通文本");
                }
                canonField.put("description", descNode.textValue());
            }
            canonField.put("fill_mode", "抽取");
            if (fldNode.has("type")) {
                if (!fldNode.has("description")) {
                    throw invalidInput("field.fill_mode 为 '抽取' 且携带 type 时必须同时携带 description");
                }
                JsonNode ftNode = fldNode.get("type");
                VerifyLookbackAttributionCallContract.checkDictKeys(
                        ftNode,
                        FIELD_TYPE_EXACT_KEYS,
                        FIELD_TYPE_REQUIRED_KEYS,
                        Set.of(),
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "field.type"
                );
                JsonNode baseNode = ftNode.get("base");
                if (baseNode == null
                        || !baseNode.isTextual()
                        || !InstRuntimeService.SIX_VALUE_BUILTINS.contains(baseNode.textValue())) {
                    throw invalidInput("field.type.base 必须为 6 种内置值类型之一");
                }
                ObjectNode canonType = NF.objectNode();
                canonType.put("base", baseNode.textValue());
                canonField.set("type", canonType);
            }
        } else if ("选择".equals(fillMode)) {
            VerifyLookbackAttributionCallContract.checkDictKeys(
                    fldNode,
                    SELECT_FIELD_EXACT_KEYS,
                    SELECT_FIELD_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    "field"
            );
            JsonNode descNode = fldNode.get("description");
            if (descNode == null
                    || !descNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
                throw invalidInput("field.description 必须是不含英文双引号的合法普通文本");
            }
            ArrayNode canonOpts = SelectCallContract.validateAndCanonicalizeOptions(fldNode.get("options"));
            canonField.put("name", nameNode.textValue());
            canonField.put("description", descNode.textValue());
            canonField.put("fill_mode", "选择");
            canonField.set("options", canonOpts);
        } else {
            throw invalidInput("field.fill_mode 仅允许 '抽取' 或 '选择': " + fillMode);
        }

        // 3. asked_questions（允许 []，每个元素须满足非空白且不含控制字符，允许带英文双引号）
        JsonNode aqsNode = rawInput.get("asked_questions");
        if (aqsNode == null || !aqsNode.isArray()) {
            throw invalidInput("asked_questions 必须是字符串数组");
        }
        ArrayNode canonAsked = NF.arrayNode(aqsNode.size());
        for (int i = 0; i < aqsNode.size(); i++) {
            JsonNode qNode = aqsNode.get(i);
            if (qNode == null
                    || !qNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(qNode.textValue(), true)) {
                throw invalidInput("asked_questions[" + i + "] 必须是非空白且无控制字符的字符串");
            }
            canonAsked.add(qNode.textValue());
        }

        ObjectNode out = NF.objectNode();
        out.set("problem", canonProb);
        out.set("field", canonField);
        out.set("asked_questions", canonAsked);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (!obj.isObject() || !obj.has("question")) {
            throw invalidOutput("生成引导问题输出必须是包含 question 的 JSON 对象");
        }

        String fillMode;
        if (canonicalInput != null) {
            fillMode = canonicalInput.path("field").path("fill_mode").asText("");
        } else {
            fillMode = obj.has("options") ? "选择" : "抽取";
        }

        if ("抽取".equals(fillMode)) {
            VerifyLookbackAttributionCallContract.checkDictKeys(
                    obj,
                    EXTRACT_OUTPUT_EXACT_KEYS,
                    EXTRACT_OUTPUT_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.AI_OUTPUT_INVALID,
                    "生成引导问题（抽取式）输出"
            );
            JsonNode qNode = obj.get("question");
            if (qNode == null
                    || !qNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(qNode.textValue(), true)) {
                throw invalidOutput("生成引导问题输出 question 必须是非空白且无控制字符的字符串");
            }
            ObjectNode out = NF.objectNode();
            out.put("question", qNode.textValue());
            return out;
        }

        VerifyLookbackAttributionCallContract.checkDictKeys(
                obj,
                SELECT_OUTPUT_EXACT_KEYS,
                SELECT_OUTPUT_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.AI_OUTPUT_INVALID,
                "生成引导问题（选择式）输出"
        );
        JsonNode qNode = obj.get("question");
        if (qNode == null
                || !qNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(qNode.textValue(), true)) {
            throw invalidOutput("生成引导问题输出 question 必须是非空白且无控制字符的字符串");
        }
        ArrayNode canonOutOpts;
        try {
            canonOutOpts = SelectCallContract.validateAndCanonicalizeOptions(obj.get("options"));
        } catch (AiException ex) {
            throw new AiException(AiErrorCode.AI_OUTPUT_INVALID, "生成引导问题输出 options 不合法: " + ex.getMessage(), ex);
        }
        if (canonicalInput != null && !canonOutOpts.equals(canonicalInput.path("field").path("options"))) {
            throw invalidOutput("生成引导问题选择式输出 options 必须与输入 field.options 逐项严格相等");
        }
        ObjectNode out = NF.objectNode();
        out.put("question", qNode.textValue());
        out.set("options", canonOutOpts);
        return out;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        JsonNode probNode = copied.get("problem");
        if (probNode != null && probNode.isObject()) {
            ObjectNode probObj = (ObjectNode) probNode;
            JsonNode pos = probObj.get("position");
            if (pos != null && pos.isTextual()) {
                probObj.put("position", AiCacheFingerprints.stripIdsIfPositionString(pos.textValue()));
            }
            JsonNode foundAt = probObj.get("found_at");
            if (foundAt != null && foundAt.isTextual()) {
                probObj.put("found_at", AiCacheFingerprints.stripIdsIfPositionString(foundAt.textValue()));
            }
        }
        JsonNode fldNode = copied.get("field");
        if (fldNode != null && fldNode.isObject()) {
            JsonNode optsNode = fldNode.get("options");
            if (optsNode != null && optsNode.isArray()) {
                for (JsonNode opt : optsNode) {
                    if (opt != null && opt.isObject()) {
                        ObjectNode optObj = (ObjectNode) opt;
                        JsonNode lbl = optObj.get("label");
                        if (lbl != null && lbl.isTextual()) {
                            optObj.put("label", AiCacheFingerprints.stripIdsIfPositionString(lbl.textValue()));
                        }
                    }
                }
            }
        }
        return copied;
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }

    private static AiException invalidOutput(String message) {
        return new AiException(AiErrorCode.AI_OUTPUT_INVALID, message);
    }
}
