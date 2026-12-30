package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 6.1 {@code "回查核验（归属）"}（{@link AiCallKind#VERIFY_LOOKBACK_ATTRIBUTION}）的固定输入、固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、5，五、9，第六部分，{@code docs/tests/README.md} 三、10（四））。
 */
public final class VerifyLookbackAttributionCallContract implements AiCallContract {

    public static final VerifyLookbackAttributionCallContract INSTANCE = new VerifyLookbackAttributionCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "filled_fields",
            "candidate_quote",
            "sibling_items"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "filled_fields",
            "candidate_quote",
            "sibling_items"
    );

    private static final Set<String> INPUT_ALLOWED_EMPTY_LIST_KEYS = Set.of(
            "filled_fields",
            "sibling_items"
    );

    private static final Set<String> SIBLING_ITEM_EXACT_KEYS = Set.of(
            "fields"
    );

    private static final List<String> SIBLING_ITEM_REQUIRED_KEYS = List.of(
            "fields"
    );

    private static final Set<String> NAMED_VALUE_EXACT_KEYS = Set.of(
            "name",
            "value"
    );

    private static final List<String> NAMED_VALUE_REQUIRED_KEYS = List.of(
            "name",
            "value"
    );

    private static final Set<String> OUTPUT_EXACT_KEYS = Set.of(
            "conclusion",
            "reason"
    );

    private static final List<String> OUTPUT_REQUIRED_KEYS = List.of(
            "conclusion",
            "reason"
    );

    private VerifyLookbackAttributionCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION;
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
                INPUT_ALLOWED_EMPTY_LIST_KEYS,
                AiErrorCode.FORMAT_VALUE_INVALID,
                "回查核验（归属）固定输入"
        );

        // 1. filled_fields（允许 []，内部 name 唯一）
        ArrayNode canonFilled = validateDedupNamedValues(
                rawInput.get("filled_fields"),
                new HashSet<>(),
                "filled_fields"
        );

        // 2. candidate_quote（非空且不含 NUL）
        JsonNode cqNode = rawInput.get("candidate_quote");
        if (cqNode == null || !cqNode.isTextual() || !isValidQuoteString(cqNode.textValue())) {
            throw invalidInput("candidate_quote 必须是长度 >= 1 且不含 NUL 的字符串");
        }

        // 3. sibling_items（允许 []，每项精确含 fields 且各兄弟项内部独立去重校验 name）
        JsonNode sibsRaw = rawInput.get("sibling_items");
        if (sibsRaw == null || !sibsRaw.isArray()) {
            throw invalidInput("sibling_items 必须是 JSON 数组");
        }
        ArrayNode canonSibs = NF.arrayNode(sibsRaw.size());
        for (int i = 0; i < sibsRaw.size(); i++) {
            JsonNode sib = sibsRaw.get(i);
            String where = "sibling_items[" + i + "]";
            checkDictKeys(
                    sib,
                    SIBLING_ITEM_EXACT_KEYS,
                    SIBLING_ITEM_REQUIRED_KEYS,
                    SIBLING_ITEM_EXACT_KEYS,
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );
            ArrayNode canonSibFields = validateDedupNamedValues(
                    sib.get("fields"),
                    new HashSet<>(),
                    where + ".fields"
            );
            ObjectNode canonSib = NF.objectNode();
            canonSib.set("fields", canonSibFields);
            canonSibs.add(canonSib);
        }

        ObjectNode out = NF.objectNode();
        out.set("filled_fields", canonFilled);
        out.put("candidate_quote", cqNode.textValue());
        out.set("sibling_items", canonSibs);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        return validateAndCanonicalizeConclusionReasonOutput(rawReplyText, "回查核验（归属）输出");
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        stripNamedValueArray(copied.get("filled_fields"));
        JsonNode sibs = copied.get("sibling_items");
        if (sibs != null && sibs.isArray()) {
            for (JsonNode sib : sibs) {
                if (sib != null && sib.isObject()) {
                    stripNamedValueArray(sib.get("fields"));
                }
            }
        }
        return copied;
    }

    static ObjectNode validateAndCanonicalizeConclusionReasonOutput(String rawReplyText, String label) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        checkDictKeys(
                obj,
                OUTPUT_EXACT_KEYS,
                OUTPUT_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.AI_OUTPUT_INVALID,
                label
        );
        JsonNode concNode = obj.get("conclusion");
        JsonNode reasonNode = obj.get("reason");
        if (concNode == null || !concNode.isTextual()) {
            throw new AiException(AiErrorCode.AI_OUTPUT_INVALID, label + " conclusion 必须是字符串");
        }
        String conc = concNode.textValue();
        if (!"是".equals(conc) && !"否".equals(conc)) {
            throw new AiException(AiErrorCode.AI_OUTPUT_INVALID, label + " conclusion 必须为 '是' 或 '否'");
        }
        if (reasonNode == null
                || !reasonNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
            throw new AiException(
                    AiErrorCode.AI_OUTPUT_INVALID,
                    label + " reason 必须是不含英文双引号的合法普通文本"
            );
        }
        ObjectNode out = NF.objectNode();
        out.put("conclusion", conc);
        out.put("reason", reasonNode.textValue());
        return out;
    }

    static ArrayNode validateDedupNamedValues(JsonNode arrNode, Set<String> seenNames, String label) {
        if (arrNode == null || !arrNode.isArray()) {
            throw invalidInput(label + " 必须是 JSON 数组");
        }
        ArrayNode out = NF.arrayNode(arrNode.size());
        for (int i = 0; i < arrNode.size(); i++) {
            JsonNode item = arrNode.get(i);
            String where = label + "[" + i + "]";
            checkDictKeys(
                    item,
                    NAMED_VALUE_EXACT_KEYS,
                    NAMED_VALUE_REQUIRED_KEYS,
                    Set.of("value"),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );
            JsonNode nameNode = item.get("name");
            if (nameNode == null
                    || !nameNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
                throw invalidInput(where + ".name 必须是不含英文双引号的合法普通文本");
            }
            String nm = nameNode.textValue();
            if (!seenNames.add(nm)) {
                throw invalidInput(where + ".name 存在重复名称: " + nm);
            }

            JsonNode vNode = item.get("value");
            JsonNode canonVal;
            if (vNode != null && vNode.isTextual()) {
                if (!InstRuntimeService.isPlainTextValid(vNode.textValue(), true)) {
                    throw invalidInput(where + ".value 必须是非空白且无控制字符的字符串");
                }
                canonVal = NF.textNode(vNode.textValue());
            } else if (vNode != null && vNode.isArray()) {
                ArrayNode valArr = NF.arrayNode(vNode.size());
                for (int j = 0; j < vNode.size(); j++) {
                    JsonNode el = vNode.get(j);
                    if (el == null
                            || !el.isTextual()
                            || !InstRuntimeService.isPlainTextValid(el.textValue(), true)) {
                        throw invalidInput(where + ".value[" + j + "] 必须是非空白且无控制字符的字符串");
                    }
                    valArr.add(el.textValue());
                }
                canonVal = valArr;
            } else {
                throw invalidInput(where + ".value 必须是单个字符串或字符串数组");
            }

            ObjectNode entry = NF.objectNode();
            entry.put("name", nm);
            entry.set("value", canonVal);
            out.add(entry);
        }
        return out;
    }

    static ObjectNode validateRequiredDescriptionFieldMeta(JsonNode fldNode) {
        checkDictKeys(
                fldNode,
                Set.of("name", "description"),
                List.of("name", "description"),
                Set.of(),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "field"
        );
        JsonNode nameNode = fldNode.get("name");
        JsonNode descNode = fldNode.get("description");
        if (nameNode == null
                || !nameNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)
                || descNode == null
                || !descNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
            throw invalidInput("field.name 与 field.description 必须为不含英文双引号的合法普通文本");
        }
        ObjectNode canonField = NF.objectNode();
        canonField.put("name", nameNode.textValue());
        canonField.put("description", descNode.textValue());
        return canonField;
    }

    static ArrayNode validateQuotesList(JsonNode qtsNode, AiErrorCode errorCode, String label) {
        if (qtsNode == null || !qtsNode.isArray() || qtsNode.isEmpty()) {
            throw new AiException(errorCode, label + " 必须是非空字符串数组");
        }
        ArrayNode out = NF.arrayNode(qtsNode.size());
        for (int i = 0; i < qtsNode.size(); i++) {
            JsonNode q = qtsNode.get(i);
            if (q == null || !q.isTextual() || !isValidQuoteString(q.textValue())) {
                throw new AiException(errorCode, label + "[" + i + "] 必须是长度 >= 1 且不含 NUL 的字符串");
            }
            out.add(q.textValue());
        }
        return out;
    }

    static void checkDictKeys(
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

    static void stripNamedValueArray(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return;
        }
        for (JsonNode item : arrayNode) {
            if (item != null && item.isObject()) {
                ObjectNode obj = (ObjectNode) item;
                JsonNode val = obj.get("value");
                if (val != null) {
                    obj.set("value", stripNamedValueField(val));
                }
            }
        }
    }

    private static JsonNode stripNamedValueField(JsonNode val) {
        if (val.isTextual()) {
            return NF.textNode(AiCacheFingerprints.stripIdsIfPositionString(val.textValue()));
        }
        if (val.isArray()) {
            ArrayNode out = NF.arrayNode(val.size());
            for (JsonNode el : val) {
                if (el != null && el.isTextual()) {
                    out.add(AiCacheFingerprints.stripIdsIfPositionString(el.textValue()));
                } else {
                    out.add(el == null ? NF.nullNode() : el.deepCopy());
                }
            }
            return out;
        }
        return val.deepCopy();
    }

    static boolean isValidQuoteString(String qt) {
        return qt != null && !qt.isEmpty() && qt.indexOf('\0') < 0;
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }
}
