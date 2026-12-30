package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.4 {@code "列全核验"}（{@link AiCallKind#VERIFY_LIST_COMPLETENESS}）的固定输入、跨输入固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、9，五、12 {@code G1}，第六部分，{@code docs/tests/README.md} 三、9（四））。
 */
public final class VerifyListCompletenessCallContract implements AiCallContract {

    public static final VerifyListCompletenessCallContract INSTANCE = new VerifyListCompletenessCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "materials",
            "field",
            "items"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "materials",
            "field",
            "items"
    );

    private static final Set<String> FIELD_ALLOWED_KEYS = Set.of(
            "name",
            "description"
    );

    private static final List<String> FIELD_REQUIRED_KEYS = List.of(
            "name"
    );

    private static final Set<String> INPUT_ITEM_ALLOWED_KEYS = Set.of(
            "index",
            "quote",
            "quotes"
    );

    private static final List<String> INPUT_ITEM_REQUIRED_KEYS = List.of(
            "index"
    );

    private static final Set<String> OUTPUT_ALLOWED_KEYS = Set.of(
            "complete",
            "missing_items",
            "explicit_more_quote",
            "has_duplicate",
            "duplicate_groups",
            "reason"
    );

    private static final List<String> OUTPUT_REQUIRED_KEYS = List.of(
            "complete",
            "has_duplicate",
            "reason"
    );

    private static final Set<String> MISSING_ITEM_EXACT_KEYS = Set.of(
            "description",
            "quote"
    );

    private static final List<String> MISSING_ITEM_REQUIRED_KEYS = List.of(
            "description",
            "quote"
    );

    private VerifyListCompletenessCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.VERIFY_LIST_COMPLETENESS;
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
                Set.of("items"),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "列全核验固定输入"
        );

        // 1. materials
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

        // 2. field
        ObjectNode canonField = validateAndCanonicalizeFieldMeta(rawInput.get("field"));

        // 3. items（允许空数组 []；非空时 index 须为从 1 连续递增至 items.size() 的非布尔整数）
        JsonNode itemsNode = rawInput.get("items");
        if (itemsNode == null || !itemsNode.isArray()) {
            throw invalidInput("items 必须是 JSON 数组");
        }
        ArrayNode canonItems = NF.arrayNode(itemsNode.size());
        for (int i = 0; i < itemsNode.size(); i++) {
            int expectedIdx = i + 1;
            JsonNode it = itemsNode.get(i);
            String where = "items[" + i + "]";
            checkDictKeys(
                    it,
                    INPUT_ITEM_ALLOWED_KEYS,
                    INPUT_ITEM_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );

            boolean hasQuote = it.has("quote");
            boolean hasQuotes = it.has("quotes");
            if (hasQuote == hasQuotes) {
                throw invalidInput(where + " 必须且仅能包含 quote 或 quotes 之一");
            }

            JsonNode idxNode = it.get("index");
            if (!isNonBooleanInt(idxNode) || idxNode.intValue() != expectedIdx) {
                throw invalidInput(where + ".index 必须是精确等于 " + expectedIdx + " 的连续正整数");
            }

            ObjectNode canonItem = NF.objectNode();
            canonItem.put("index", expectedIdx);
            if (hasQuote) {
                JsonNode quoteNode = it.get("quote");
                if (quoteNode == null || !quoteNode.isTextual() || !isValidQuoteString(quoteNode.textValue())) {
                    throw invalidInput(where + ".quote 必须是长度 >= 1 且不含 NUL 的字符串");
                }
                canonItem.put("quote", quoteNode.textValue());
            } else {
                ArrayNode canonQuotes = VerifyLookbackAttributionCallContract.validateQuotesList(
                        it.get("quotes"),
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        where + ".quotes"
                );
                canonItem.set("quotes", canonQuotes);
            }
            canonItems.add(canonItem);
        }

        ObjectNode out = NF.objectNode();
        out.set("materials", canonMats);
        out.set("field", canonField);
        out.set("items", canonItems);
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
                OUTPUT_ALLOWED_KEYS,
                OUTPUT_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.AI_OUTPUT_INVALID,
                "列全核验输出"
        );

        JsonNode compNode = obj.get("complete");
        JsonNode hasDupNode = obj.get("has_duplicate");
        JsonNode reasonNode = obj.get("reason");
        if (compNode == null
                || !compNode.isBoolean()
                || hasDupNode == null
                || !hasDupNode.isBoolean()
                || reasonNode == null
                || !reasonNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
            throw invalidOutput("列全核验输出 complete、has_duplicate 须为布尔值，reason 须为不含英文双引号的合法普通文本");
        }

        boolean complete = compNode.booleanValue();
        boolean hasDuplicate = hasDupNode.booleanValue();

        ArrayNode canonMissing = null;
        String canonMoreQuote = null;
        if (complete) {
            if (obj.has("missing_items") || obj.has("explicit_more_quote")) {
                throw invalidOutput("complete=true 时禁止携带 missing_items 或 explicit_more_quote");
            }
        } else {
            if (!obj.has("missing_items") && !obj.has("explicit_more_quote")) {
                throw invalidOutput("complete=false 时必须至少提供 missing_items 或 explicit_more_quote 之一");
            }
            if (obj.has("missing_items")) {
                JsonNode miRaw = obj.get("missing_items");
                if (miRaw == null || !miRaw.isArray() || miRaw.isEmpty()) {
                    throw invalidOutput("missing_items 必须是非空数组");
                }
                canonMissing = NF.arrayNode(miRaw.size());
                for (int i = 0; i < miRaw.size(); i++) {
                    JsonNode mIt = miRaw.get(i);
                    String where = "missing_items[" + i + "]";
                    checkDictKeys(
                            mIt,
                            MISSING_ITEM_EXACT_KEYS,
                            MISSING_ITEM_REQUIRED_KEYS,
                            Set.of(),
                            AiErrorCode.AI_OUTPUT_INVALID,
                            where
                    );
                    JsonNode descNode = mIt.get("description");
                    JsonNode qtNode = mIt.get("quote");
                    if (descNode == null
                            || !descNode.isTextual()
                            || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)
                            || qtNode == null
                            || !qtNode.isTextual()
                            || !isValidQuoteString(qtNode.textValue())) {
                        throw invalidOutput(where + ".description 须为不含双引号的合法普通文本，quote 须为非空无 NUL 字符串");
                    }
                    ObjectNode canonMi = NF.objectNode();
                    canonMi.put("description", descNode.textValue());
                    canonMi.put("quote", qtNode.textValue());
                    canonMissing.add(canonMi);
                }
            }
            if (obj.has("explicit_more_quote")) {
                JsonNode emqNode = obj.get("explicit_more_quote");
                if (emqNode == null || !emqNode.isTextual() || !isValidQuoteString(emqNode.textValue())) {
                    throw invalidOutput("explicit_more_quote 必须是长度 >= 1 且不含 NUL 的字符串");
                }
                canonMoreQuote = emqNode.textValue();
            }
        }

        ArrayNode canonDgs = null;
        if (!hasDuplicate) {
            if (obj.has("duplicate_groups")) {
                throw invalidOutput("has_duplicate=false 时禁止携带 duplicate_groups");
            }
        } else {
            if (!obj.has("duplicate_groups")) {
                throw invalidOutput("has_duplicate=true 时必须携带非空数组 duplicate_groups");
            }
            JsonNode dgsNode = obj.get("duplicate_groups");
            if (dgsNode == null || !dgsNode.isArray() || dgsNode.isEmpty()) {
                throw invalidOutput("duplicate_groups 必须是非空数组");
            }
            int maxIdx = (canonicalInput != null
                    && canonicalInput.has("items")
                    && canonicalInput.get("items").isArray())
                    ? canonicalInput.get("items").size()
                    : Integer.MAX_VALUE;
            Set<Integer> seenDupIndices = new HashSet<>();
            canonDgs = NF.arrayNode(dgsNode.size());
            for (int g = 0; g < dgsNode.size(); g++) {
                JsonNode grp = dgsNode.get(g);
                if (grp == null || !grp.isArray() || grp.size() < 2) {
                    throw invalidOutput("duplicate_groups[" + g + "] 必须是长度 >= 2 的整数数组");
                }
                int prev = 0;
                ArrayNode canonGrp = NF.arrayNode(grp.size());
                for (int k = 0; k < grp.size(); k++) {
                    JsonNode xNode = grp.get(k);
                    if (!isNonBooleanInt(xNode)) {
                        throw invalidOutput("duplicate_groups[" + g + "][" + k + "] 必须是整数");
                    }
                    int x = xNode.intValue();
                    if (x < 1 || x > maxIdx) {
                        throw invalidOutput("duplicate_groups[" + g + "][" + k + "] 序号越界: " + x);
                    }
                    if (x <= prev || !seenDupIndices.add(x)) {
                        throw invalidOutput("duplicate_groups 序号在组内必须严格递增且跨组不重复: " + x);
                    }
                    prev = x;
                    canonGrp.add(x);
                }
                canonDgs.add(canonGrp);
            }
        }

        ObjectNode out = NF.objectNode();
        out.put("complete", complete);
        if (canonMissing != null) {
            out.set("missing_items", canonMissing);
        }
        if (canonMoreQuote != null) {
            out.put("explicit_more_quote", canonMoreQuote);
        }
        out.put("has_duplicate", hasDuplicate);
        if (canonDgs != null) {
            out.set("duplicate_groups", canonDgs);
        }
        out.put("reason", reasonNode.textValue());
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

    private static ObjectNode validateAndCanonicalizeFieldMeta(JsonNode fld) {
        checkDictKeys(
                fld,
                FIELD_ALLOWED_KEYS,
                FIELD_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "field"
        );
        JsonNode nameNode = fld.get("name");
        if (nameNode == null
                || !nameNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
            throw invalidInput("field.name 必须是不含英文双引号的合法普通文本");
        }
        ObjectNode out = NF.objectNode();
        out.put("name", nameNode.textValue());
        if (fld.has("description")) {
            JsonNode descNode = fld.get("description");
            if (descNode == null
                    || !descNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
                throw invalidInput("field.description 必须是不含英文双引号的合法普通文本");
            }
            out.put("description", descNode.textValue());
        }
        return out;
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

    private static boolean isNonBooleanInt(JsonNode node) {
        return node != null && !node.isBoolean() && node.isIntegralNumber() && node.canConvertToInt();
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
