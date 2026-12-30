package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 6.1 {@code "推断"}（{@link AiCallKind#INFER}）的双形态（抽取式与选择式）固定输入、跨输入固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范四、1 {@code S20}，五、5，第六部分，{@code docs/tests/README.md} 三、10（四））。
 */
public final class InferCallContract implements AiCallContract {

    public static final InferCallContract INSTANCE = new InferCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> SELECT_INPUT_EXACT_KEYS = Set.of(
            "materials",
            "field",
            "options",
            "params",
            "prior_fields"
    );

    private static final List<String> SELECT_INPUT_REQUIRED_KEYS = List.of(
            "materials",
            "field",
            "options",
            "params",
            "prior_fields"
    );

    private static final Set<String> EXTRACT_INPUT_EXACT_KEYS = Set.of(
            "materials",
            "field",
            "params",
            "prior_fields"
    );

    private static final List<String> EXTRACT_INPUT_REQUIRED_KEYS = List.of(
            "materials",
            "field",
            "params",
            "prior_fields"
    );

    private static final Set<String> INPUT_ALLOWED_EMPTY_LIST_KEYS = Set.of(
            "params",
            "prior_fields"
    );

    private static final Set<String> OUTPUT_FOUND_FALSE_KEYS = Set.of(
            "found",
            "result"
    );

    private InferCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.INFER;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        if (rawInput == null || !rawInput.isObject() || rawInput.isEmpty()) {
            throw invalidInput("推断固定输入必须是非空 JSON 对象");
        }

        if (rawInput.has("options")) {
            VerifyLookbackAttributionCallContract.checkDictKeys(
                    rawInput,
                    SELECT_INPUT_EXACT_KEYS,
                    SELECT_INPUT_REQUIRED_KEYS,
                    INPUT_ALLOWED_EMPTY_LIST_KEYS,
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    "推断（选择式）固定输入"
            );
            ArrayNode canonMats = validateMaterialsList(rawInput.get("materials"));
            ObjectNode canonField = VerifyLookbackAttributionCallContract.validateRequiredDescriptionFieldMeta(
                    rawInput.get("field")
            );
            ArrayNode canonOpts = SelectCallContract.validateAndCanonicalizeOptions(rawInput.get("options"));
            Set<String> sharedSeenNames = new HashSet<>();
            ArrayNode canonParams = VerifyLookbackAttributionCallContract.validateDedupNamedValues(
                    rawInput.get("params"),
                    sharedSeenNames,
                    "params"
            );
            ArrayNode canonPriors = VerifyLookbackAttributionCallContract.validateDedupNamedValues(
                    rawInput.get("prior_fields"),
                    sharedSeenNames,
                    "prior_fields"
            );

            ObjectNode out = NF.objectNode();
            out.set("materials", canonMats);
            out.set("field", canonField);
            out.set("options", canonOpts);
            out.set("params", canonParams);
            out.set("prior_fields", canonPriors);
            return out;
        }

        VerifyLookbackAttributionCallContract.checkDictKeys(
                rawInput,
                EXTRACT_INPUT_EXACT_KEYS,
                EXTRACT_INPUT_REQUIRED_KEYS,
                INPUT_ALLOWED_EMPTY_LIST_KEYS,
                AiErrorCode.FORMAT_VALUE_INVALID,
                "推断（抽取式）固定输入"
        );
        ArrayNode canonMats = validateMaterialsList(rawInput.get("materials"));
        ObjectNode canonField = ExtractCallContract.validateAndCanonicalizeField(rawInput.get("field"));
        Set<String> sharedSeenNames = new HashSet<>();
        ArrayNode canonParams = VerifyLookbackAttributionCallContract.validateDedupNamedValues(
                rawInput.get("params"),
                sharedSeenNames,
                "params"
        );
        ArrayNode canonPriors = VerifyLookbackAttributionCallContract.validateDedupNamedValues(
                rawInput.get("prior_fields"),
                sharedSeenNames,
                "prior_fields"
        );

        ObjectNode out = NF.objectNode();
        out.set("materials", canonMats);
        out.set("field", canonField);
        out.set("params", canonParams);
        out.set("prior_fields", canonPriors);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (!obj.isObject() || !obj.has("found")) {
            throw invalidOutput("推断输出必须是包含布尔字段 found 的 JSON 对象");
        }
        JsonNode foundNode = obj.get("found");
        if (foundNode == null || !foundNode.isBoolean()) {
            throw invalidOutput("推断输出 found 字段必须是布尔值");
        }

        if (!foundNode.booleanValue()) {
            if (obj.size() != OUTPUT_FOUND_FALSE_KEYS.size() || !obj.has("result")) {
                throw invalidOutput("推断输出 found=false 分支键集合必须精确为 {found, result}");
            }
            JsonNode resNode = obj.get("result");
            if (resNode == null || !resNode.isTextual() || !"没有".equals(resNode.textValue())) {
                throw invalidOutput("推断输出 found=false 分支的 result 必须固定为 '没有'");
            }
            ObjectNode canonOut = NF.objectNode();
            canonOut.put("found", false);
            canonOut.put("result", "没有");
            return canonOut;
        }

        boolean isSelect = (canonicalInput != null)
                ? canonicalInput.has("options")
                : (obj.has("selected") && !obj.has("value"));
        String valKey = isSelect ? "selected" : "value";

        Set<String> reqKeySet = Set.of("found", valKey, "basis_fields", "evidence_quotes", "reasoning");
        List<String> reqKeyList = List.of("found", valKey, "basis_fields", "evidence_quotes", "reasoning");
        VerifyLookbackAttributionCallContract.checkDictKeys(
                obj,
                reqKeySet,
                reqKeyList,
                Set.of("basis_fields"),
                AiErrorCode.AI_OUTPUT_INVALID,
                "推断输出"
        );

        JsonNode valNode = obj.get(valKey);
        if (valNode == null
                || !valNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(valNode.textValue(), true)) {
            throw invalidOutput("推断输出 " + valKey + " 必须是非空白且无控制字符的字符串");
        }
        String valStr = valNode.textValue();
        if (isSelect && canonicalInput != null && !SelectCallContract.isSelectedAllowedByOptions(valStr, canonicalInput)) {
            throw invalidOutput("推断输出 selected 不在输入 options 允许的候选集合中: " + valStr);
        }

        // basis_fields（允许 []，元素满足不含英文双引号的普通文本且互不重复；有 canonicalInput 时须属于 params ∪ prior_fields 名称集）
        JsonNode bfsRaw = obj.get("basis_fields");
        if (bfsRaw == null || !bfsRaw.isArray()) {
            throw invalidOutput("推断输出 basis_fields 必须是字符串数组");
        }
        Set<String> allowedBfNames = null;
        if (canonicalInput != null) {
            allowedBfNames = new HashSet<>();
            collectDeclaredNames(canonicalInput.get("params"), allowedBfNames);
            collectDeclaredNames(canonicalInput.get("prior_fields"), allowedBfNames);
        }
        Set<String> seenBf = new HashSet<>(bfsRaw.size());
        ArrayNode canonBfs = NF.arrayNode(bfsRaw.size());
        for (int i = 0; i < bfsRaw.size(); i++) {
            JsonNode bf = bfsRaw.get(i);
            if (bf == null
                    || !bf.isTextual()
                    || !InstRuntimeService.isPlainTextValid(bf.textValue(), false)) {
                throw invalidOutput("推断输出 basis_fields[" + i + "] 必须是不含英文双引号的合法普通文本");
            }
            String bfName = bf.textValue();
            if (!seenBf.add(bfName)) {
                throw invalidOutput("推断输出 basis_fields 存在重复字段名: " + bfName);
            }
            if (allowedBfNames != null && !allowedBfNames.contains(bfName)) {
                throw invalidOutput("推断输出 basis_fields 引用了不在 params 与 prior_fields 并集中的名称: " + bfName);
            }
            canonBfs.add(bfName);
        }

        // evidence_quotes（必填非空引文数组）
        ArrayNode canonEqs = VerifyLookbackAttributionCallContract.validateQuotesList(
                obj.get("evidence_quotes"),
                AiErrorCode.AI_OUTPUT_INVALID,
                "evidence_quotes"
        );

        // reasoning（非空白且无控制字符，允许英文双引号）
        JsonNode rsnNode = obj.get("reasoning");
        if (rsnNode == null
                || !rsnNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), true)) {
            throw invalidOutput("推断输出 reasoning 必须是非空白且无控制字符的字符串");
        }

        ObjectNode canonOut = NF.objectNode();
        canonOut.put("found", true);
        canonOut.put(valKey, valStr);
        canonOut.set("basis_fields", canonBfs);
        canonOut.set("evidence_quotes", canonEqs);
        canonOut.put("reasoning", rsnNode.textValue());
        return canonOut;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        VerifyLookbackAttributionCallContract.stripNamedValueArray(copied.get("params"));
        VerifyLookbackAttributionCallContract.stripNamedValueArray(copied.get("prior_fields"));
        JsonNode opts = copied.get("options");
        if (opts != null && opts.isArray()) {
            for (JsonNode opt : opts) {
                if (opt != null && opt.isObject()) {
                    ObjectNode optObj = (ObjectNode) opt;
                    JsonNode lbl = optObj.get("label");
                    if (lbl != null && lbl.isTextual()) {
                        optObj.put("label", AiCacheFingerprints.stripIdsIfPositionString(lbl.textValue()));
                    }
                }
            }
        }
        return copied;
    }

    private static ArrayNode validateMaterialsList(JsonNode matsNode) {
        if (matsNode == null || !matsNode.isArray() || matsNode.isEmpty()) {
            throw invalidInput("materials 必须是非空字符串数组");
        }
        ArrayNode canonMats = NF.arrayNode(matsNode.size());
        for (int i = 0; i < matsNode.size(); i++) {
            JsonNode m = matsNode.get(i);
            if (m == null || !m.isTextual()) {
                throw invalidInput("materials[" + i + "] 必须是字符串");
            }
            try {
                SrcRuntimeService.validateAndCountCodePoints(m.textValue());
            } catch (SrcException ex) {
                throw invalidInput("materials[" + i + "] 正文不合法: " + ex.getMessage());
            }
            canonMats.add(m.textValue());
        }
        return canonMats;
    }

    private static void collectDeclaredNames(JsonNode arrNode, Set<String> out) {
        if (arrNode == null || !arrNode.isArray()) {
            return;
        }
        for (JsonNode item : arrNode) {
            if (item != null && item.isObject()) {
                JsonNode nm = item.get("name");
                if (nm != null && nm.isTextual()) {
                    out.add(nm.textValue());
                }
            }
        }
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }

    private static AiException invalidOutput(String message) {
        return new AiException(AiErrorCode.AI_OUTPUT_INVALID, message);
    }
}
