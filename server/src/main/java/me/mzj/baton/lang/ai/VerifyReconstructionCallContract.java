package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.6 {@code "还原检查"}（{@link AiCallKind#VERIFY_RECONSTRUCTION}）的固定输入、跨输入固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、11，五、12 {@code G1}，第六部分，{@code docs/tests/README.md} 三、9（四））。
 */
public final class VerifyReconstructionCallContract implements AiCallContract {

    public static final VerifyReconstructionCallContract INSTANCE = new VerifyReconstructionCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "rendered_sentence",
            "materials",
            "fields"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "rendered_sentence",
            "materials",
            "fields"
    );

    private static final Set<String> FIELD_ALLOWED_KEYS = Set.of(
            "identifier",
            "name",
            "description"
    );

    private static final List<String> FIELD_REQUIRED_KEYS = List.of(
            "identifier",
            "name"
    );

    private static final Set<String> OUTPUT_EXACT_KEYS = Set.of(
            "covered",
            "omitted",
            "unassigned"
    );

    private static final List<String> OUTPUT_REQUIRED_KEYS = List.of(
            "covered",
            "omitted",
            "unassigned"
    );

    private static final Set<String> COVERED_ITEM_ALLOWED_KEYS = Set.of(
            "field",
            "quote"
    );

    private static final List<String> COVERED_ITEM_REQUIRED_KEYS = List.of(
            "field"
    );

    private static final Set<String> OMITTED_ITEM_EXACT_KEYS = Set.of(
            "field",
            "quote",
            "reason"
    );

    private static final List<String> OMITTED_ITEM_REQUIRED_KEYS = List.of(
            "field",
            "quote",
            "reason"
    );

    private static final Set<String> UNASSIGNED_ITEM_EXACT_KEYS = Set.of(
            "quote",
            "reason"
    );

    private static final List<String> UNASSIGNED_ITEM_REQUIRED_KEYS = List.of(
            "quote",
            "reason"
    );

    private VerifyReconstructionCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.VERIFY_RECONSTRUCTION;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        checkDictKeys(
                rawInput,
                INPUT_EXACT_KEYS,
                INPUT_REQUIRED_KEYS,
                Set.of("fields"),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "还原检查固定输入"
        );

        // 1. rendered_sentence（非空非空白、无控制字符，允许包含英文双引号）
        JsonNode rsNode = rawInput.get("rendered_sentence");
        if (rsNode == null
                || !rsNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(rsNode.textValue(), true)) {
            throw invalidInput("rendered_sentence 必须是非空白且不含控制字符的合法文本");
        }

        // 2. materials（非空字符串数组，每项通过素材码点合法性校验）
        JsonNode matsNode = rawInput.get("materials");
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

        // 3. fields（对象数组，允许 []；identifier 须合法且在同一数组内互不重复）
        JsonNode fieldsNode = rawInput.get("fields");
        if (fieldsNode == null || !fieldsNode.isArray()) {
            throw invalidInput("fields 必须是 JSON 数组");
        }
        Set<String> seenFieldIds = new HashSet<>(fieldsNode.size());
        ArrayNode canonFields = NF.arrayNode(fieldsNode.size());
        for (int i = 0; i < fieldsNode.size(); i++) {
            JsonNode it = fieldsNode.get(i);
            String where = "fields[" + i + "]";
            checkDictKeys(
                    it,
                    FIELD_ALLOWED_KEYS,
                    FIELD_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );

            JsonNode fidNode = it.get("identifier");
            if (fidNode == null
                    || !fidNode.isTextual()
                    || !LexChars.isIdentifier(fidNode.textValue())
                    || !seenFieldIds.add(fidNode.textValue())) {
                throw invalidInput(where + ".identifier 必须是合法且数组内互不重复的字段标识符");
            }

            JsonNode nameNode = it.get("name");
            if (nameNode == null
                    || !nameNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
                throw invalidInput(where + ".name 必须是不含英文双引号的合法普通文本");
            }

            ObjectNode canonField = NF.objectNode();
            canonField.put("identifier", fidNode.textValue());
            canonField.put("name", nameNode.textValue());
            if (it.has("description")) {
                JsonNode descNode = it.get("description");
                if (descNode == null
                        || !descNode.isTextual()
                        || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
                    throw invalidInput(where + ".description 必须是不含英文双引号的合法普通文本");
                }
                canonField.put("description", descNode.textValue());
            }
            canonFields.add(canonField);
        }

        ObjectNode out = NF.objectNode();
        out.put("rendered_sentence", rsNode.textValue());
        out.set("materials", canonMats);
        out.set("fields", canonFields);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        checkDictKeys(
                obj,
                OUTPUT_EXACT_KEYS,
                OUTPUT_REQUIRED_KEYS,
                OUTPUT_EXACT_KEYS,
                AiErrorCode.AI_OUTPUT_INVALID,
                "还原检查输出"
        );

        Set<String> allowedFids = null;
        if (canonicalInput != null) {
            JsonNode inFields = canonicalInput.get("fields");
            if (inFields != null && inFields.isArray()) {
                allowedFids = new HashSet<>(inFields.size());
                for (int i = 0; i < inFields.size(); i++) {
                    JsonNode f = inFields.get(i);
                    if (f != null && f.has("identifier") && f.get("identifier").isTextual()) {
                        allowedFids.add(f.get("identifier").textValue());
                    }
                }
            } else {
                allowedFids = Set.of();
            }
        }

        // 1. covered
        JsonNode coveredRaw = obj.get("covered");
        if (coveredRaw == null || !coveredRaw.isArray()) {
            throw invalidOutput("covered 必须是 JSON 数组");
        }
        ArrayNode canonCovered = NF.arrayNode(coveredRaw.size());
        for (int i = 0; i < coveredRaw.size(); i++) {
            JsonNode c = coveredRaw.get(i);
            String where = "covered[" + i + "]";
            checkDictKeys(
                    c,
                    COVERED_ITEM_ALLOWED_KEYS,
                    COVERED_ITEM_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.AI_OUTPUT_INVALID,
                    where
            );
            JsonNode fNode = c.get("field");
            if (fNode == null || !fNode.isTextual() || !LexChars.isIdentifier(fNode.textValue())) {
                throw invalidOutput(where + ".field 必须是合法字段标识符");
            }
            if (allowedFids != null && !allowedFids.contains(fNode.textValue())) {
                throw invalidOutput(where + ".field 不在输入 fields 声明清单内: " + fNode.textValue());
            }
            ObjectNode canonItem = NF.objectNode();
            canonItem.put("field", fNode.textValue());
            if (c.has("quote")) {
                JsonNode qtNode = c.get("quote");
                if (qtNode == null || !qtNode.isTextual() || !isValidQuoteString(qtNode.textValue())) {
                    throw invalidOutput(where + ".quote 必须是长度 >= 1 且不含 NUL 的字符串");
                }
                canonItem.put("quote", qtNode.textValue());
            }
            canonCovered.add(canonItem);
        }

        // 2. omitted
        JsonNode omittedRaw = obj.get("omitted");
        if (omittedRaw == null || !omittedRaw.isArray()) {
            throw invalidOutput("omitted 必须是 JSON 数组");
        }
        ArrayNode canonOmitted = NF.arrayNode(omittedRaw.size());
        for (int i = 0; i < omittedRaw.size(); i++) {
            JsonNode o = omittedRaw.get(i);
            String where = "omitted[" + i + "]";
            checkDictKeys(
                    o,
                    OMITTED_ITEM_EXACT_KEYS,
                    OMITTED_ITEM_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.AI_OUTPUT_INVALID,
                    where
            );
            JsonNode fNode = o.get("field");
            if (fNode == null || !fNode.isTextual() || !LexChars.isIdentifier(fNode.textValue())) {
                throw invalidOutput(where + ".field 必须是合法字段标识符");
            }
            if (allowedFids != null && !allowedFids.contains(fNode.textValue())) {
                throw invalidOutput(where + ".field 不在输入 fields 声明清单内: " + fNode.textValue());
            }
            JsonNode qtNode = o.get("quote");
            JsonNode rsnNode = o.get("reason");
            if (qtNode == null
                    || !qtNode.isTextual()
                    || !isValidQuoteString(qtNode.textValue())
                    || rsnNode == null
                    || !rsnNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), false)) {
                throw invalidOutput(where + ".quote 须为非空无 NUL 字符串，reason 须为不含双引号的合法普通文本");
            }
            ObjectNode canonItem = NF.objectNode();
            canonItem.put("field", fNode.textValue());
            canonItem.put("quote", qtNode.textValue());
            canonItem.put("reason", rsnNode.textValue());
            canonOmitted.add(canonItem);
        }

        // 3. unassigned
        JsonNode unassignedRaw = obj.get("unassigned");
        if (unassignedRaw == null || !unassignedRaw.isArray()) {
            throw invalidOutput("unassigned 必须是 JSON 数组");
        }
        ArrayNode canonUnassigned = NF.arrayNode(unassignedRaw.size());
        for (int i = 0; i < unassignedRaw.size(); i++) {
            JsonNode u = unassignedRaw.get(i);
            String where = "unassigned[" + i + "]";
            checkDictKeys(
                    u,
                    UNASSIGNED_ITEM_EXACT_KEYS,
                    UNASSIGNED_ITEM_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.AI_OUTPUT_INVALID,
                    where
            );
            JsonNode qtNode = u.get("quote");
            JsonNode rsnNode = u.get("reason");
            if (qtNode == null
                    || !qtNode.isTextual()
                    || !isValidQuoteString(qtNode.textValue())
                    || rsnNode == null
                    || !rsnNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(rsnNode.textValue(), false)) {
                throw invalidOutput(where + ".quote 须为非空无 NUL 字符串，reason 须为不含双引号的合法普通文本");
            }
            ObjectNode canonItem = NF.objectNode();
            canonItem.put("quote", qtNode.textValue());
            canonItem.put("reason", rsnNode.textValue());
            canonUnassigned.add(canonItem);
        }

        ObjectNode out = NF.objectNode();
        out.set("covered", canonCovered);
        out.set("omitted", canonOmitted);
        out.set("unassigned", canonUnassigned);
        return out;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        return ((ObjectNode) canonicalInput).deepCopy();
    }

    private static void checkDictKeys(
            JsonNode obj,
            Set<String> allowedKeys,
            List<String> requiredKeys,
            Set<String> allowedEmptyListKeys,
            AiErrorCode errorCode,
            String label
    ) {
        if (obj == null || !obj.isObject() || obj.isEmpty()) {
            throw new AiException(errorCode, label + " 必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : obj.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null || val.isNull() || (val.isObject() && val.isEmpty())) {
                throw new AiException(errorCode, label + "." + key + " 不能为 null 或空对象");
            }
            if (val.isArray() && val.isEmpty() && !allowedEmptyListKeys.contains(key)) {
                throw new AiException(errorCode, label + "." + key + " 不允许为空数组");
            }
        }
        for (Iterator<String> it = obj.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowedKeys.contains(key)) {
                throw new AiException(errorCode, label + " 含未声明的键: " + key);
            }
        }
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                throw new AiException(errorCode, label + " 缺少必填键: " + req);
            }
        }
    }

    private static boolean isValidQuoteString(String qt) {
        return qt != null && !qt.isEmpty() && qt.indexOf('\0') < 0;
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }

    private static AiException invalidOutput(String message) {
        return new AiException(AiErrorCode.AI_OUTPUT_INVALID, message);
    }
}
