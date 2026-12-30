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
import java.util.regex.Pattern;

/**
 * 步骤 5.2 {@code "字段校验（自然语言）"}（{@link AiCallKind#FIELD_CHECK_NL}）的固定输入、固定三键 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、7，第六部分，{@code docs/tests/README.md} 三、9（四））。
 */
public final class FieldCheckNlCallContract implements AiCallContract {

    public static final FieldCheckNlCallContract INSTANCE = new FieldCheckNlCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Pattern BINDING_REF_PATTERN =
            Pattern.compile("^\\$?[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$");

    private static final Set<String> INPUT_ALLOWED_KEYS = Set.of(
            "field",
            "scope",
            "check_text",
            "current",
            "bindings"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "field",
            "scope",
            "check_text",
            "current",
            "bindings"
    );

    private static final Set<String> FIELD_ALLOWED_KEYS = Set.of(
            "name",
            "description"
    );

    private static final Set<String> ALLOWED_SCOPES = Set.of(
            "本身",
            "每项",
            "整体"
    );

    private static final Set<String> CURRENT_WITH_VALUE_EXACT_KEYS = Set.of(
            "value",
            "quote"
    );

    private static final Set<String> CURRENT_SINGLE_QUOTE_EXACT_KEYS = Set.of(
            "quote"
    );

    private static final Set<String> CURRENT_MULTI_QUOTES_EXACT_KEYS = Set.of(
            "quotes"
    );

    private static final Set<String> BINDING_EXACT_KEYS = Set.of(
            "ref",
            "name",
            "value"
    );

    private static final Set<String> OUTPUT_EXACT_KEYS = Set.of(
            "conclusion",
            "evidence_quotes",
            "reason"
    );

    private FieldCheckNlCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.FIELD_CHECK_NL;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        checkDictKeys(
                rawInput,
                INPUT_ALLOWED_KEYS,
                INPUT_REQUIRED_KEYS,
                Set.of("bindings"),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "字段校验（自然语言）固定输入"
        );

        // 1. field（name 必填，description 可选，均须为不含英文双引号的普通文本）
        ObjectNode canonField = validateAndCanonicalizeFieldMeta(rawInput.get("field"));

        // 2. scope
        JsonNode scopeNode = rawInput.get("scope");
        if (scopeNode == null || !scopeNode.isTextual() || !ALLOWED_SCOPES.contains(scopeNode.textValue())) {
            throw invalidInput("scope 必须取 '本身'、'每项' 或 '整体' 之一");
        }
        String scope = scopeNode.textValue();

        // 3. check_text
        JsonNode checkTextNode = rawInput.get("check_text");
        if (checkTextNode == null
                || !checkTextNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(checkTextNode.textValue(), true)) {
            throw invalidInput("check_text 必须是非空白且无控制字符的字符串");
        }

        // 4. current（与 scope 严格联动，并推导是否处于子实例落地前无 value 的复合校验形态）
        JsonNode curNode = rawInput.get("current");
        ObjectNode canonCurrent;
        boolean isPreChildComp;
        if ("本身".equals(scope) || "每项".equals(scope)) {
            canonCurrent = validateAndCanonicalizeCurrentSingle(curNode, "current");
            isPreChildComp = !canonCurrent.has("value");
        } else {
            checkDictKeys(
                    curNode,
                    Set.of("items"),
                    List.of("items"),
                    Set.of("items"),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    "current"
            );
            JsonNode itemsNode = curNode.get("items");
            if (itemsNode == null || !itemsNode.isArray()) {
                throw invalidInput("scope='整体' 时 current.items 必须是数组");
            }
            ArrayNode canonItems = NF.arrayNode(itemsNode.size());
            Boolean uniformHasValue = null;
            for (int i = 0; i < itemsNode.size(); i++) {
                ObjectNode canonItem = validateAndCanonicalizeCurrentSingle(
                        itemsNode.get(i),
                        "current.items[" + i + "]"
                );
                boolean itemHasValue = canonItem.has("value");
                if (uniformHasValue == null) {
                    uniformHasValue = itemHasValue;
                } else if (uniformHasValue.booleanValue() != itemHasValue) {
                    throw invalidInput("scope='整体' 时 current.items 各元素有无 value 必须全组统一");
                }
                canonItems.add(canonItem);
            }
            canonCurrent = NF.objectNode();
            canonCurrent.set("items", canonItems);
            isPreChildComp = canonItems.isEmpty() || !canonItems.get(0).has("value");
        }

        // 5. bindings（允许空数组 []；前置复合校验形态允许换行拼接的多段引文作为绑定值）
        ArrayNode canonBindings = validateAndCanonicalizeBindings(rawInput.get("bindings"), isPreChildComp);

        ObjectNode out = NF.objectNode();
        out.set("field", canonField);
        out.put("scope", scope);
        out.put("check_text", checkTextNode.textValue());
        out.set("current", canonCurrent);
        out.set("bindings", canonBindings);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        return validateAndCanonicalizeOutput(rawReplyText);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        checkDictKeys(
                obj,
                OUTPUT_EXACT_KEYS,
                List.of("conclusion", "evidence_quotes", "reason"),
                Set.of("evidence_quotes"),
                AiErrorCode.AI_OUTPUT_INVALID,
                "字段校验（自然语言）输出"
        );

        JsonNode concNode = obj.get("conclusion");
        if (concNode == null
                || !concNode.isTextual()
                || (!"是".equals(concNode.textValue()) && !"否".equals(concNode.textValue()))) {
            throw invalidOutput("字段校验（自然语言）输出 conclusion 必须为 '是' 或 '否'");
        }

        JsonNode eqsNode = obj.get("evidence_quotes");
        if (eqsNode == null || !eqsNode.isArray()) {
            throw invalidOutput("字段校验（自然语言）输出 evidence_quotes 必须是字符串数组");
        }
        ArrayNode canonQuotes = NF.arrayNode(eqsNode.size());
        for (int i = 0; i < eqsNode.size(); i++) {
            JsonNode q = eqsNode.get(i);
            if (q == null || !q.isTextual() || !isValidQuoteString(q.textValue())) {
                throw invalidOutput("字段校验（自然语言）输出 evidence_quotes[" + i + "] 必须是长度 >= 1 且不含 NUL 的字符串");
            }
            canonQuotes.add(q.textValue());
        }

        JsonNode reasonNode = obj.get("reason");
        if (reasonNode == null
                || !reasonNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
            throw invalidOutput("字段校验（自然语言）输出 reason 必须是不含英文双引号的合法普通文本");
        }

        ObjectNode canonOut = NF.objectNode();
        canonOut.put("conclusion", concNode.textValue());
        canonOut.set("evidence_quotes", canonQuotes);
        canonOut.put("reason", reasonNode.textValue());
        return canonOut;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();

        JsonNode curNode = copied.get("current");
        if (curNode != null && curNode.isObject()) {
            ObjectNode curObj = (ObjectNode) curNode;
            JsonNode valNode = curObj.get("value");
            if (valNode != null && valNode.isTextual()) {
                curObj.put("value", AiCacheFingerprints.stripIdsIfPositionString(valNode.textValue()));
            }
            JsonNode itemsNode = curObj.get("items");
            if (itemsNode != null && itemsNode.isArray()) {
                for (JsonNode ci : itemsNode) {
                    if (ci != null && ci.isObject()) {
                        ObjectNode ciObj = (ObjectNode) ci;
                        JsonNode itemVal = ciObj.get("value");
                        if (itemVal != null && itemVal.isTextual()) {
                            ciObj.put("value", AiCacheFingerprints.stripIdsIfPositionString(itemVal.textValue()));
                        }
                    }
                }
            }
        }

        JsonNode bindingsNode = copied.get("bindings");
        if (bindingsNode != null && bindingsNode.isArray()) {
            for (JsonNode b : bindingsNode) {
                if (b != null && b.isObject()) {
                    ObjectNode bObj = (ObjectNode) b;
                    JsonNode refNode = bObj.get("ref");
                    if (refNode != null && refNode.isTextual()) {
                        bObj.put("ref", AiCacheFingerprints.stripIdsIfPositionString(refNode.textValue()));
                    }
                    JsonNode valNode = bObj.get("value");
                    if (valNode != null) {
                        bObj.set("value", stripStringOrArrayValue(valNode));
                    }
                }
            }
        }

        return copied;
    }

    public static boolean isValidBindingRef(String ref) {
        if (ref == null || ref.isEmpty() || !BINDING_REF_PATTERN.matcher(ref).matches()) {
            return false;
        }
        String body = ref.charAt(0) == '$' ? ref.substring(1) : ref;
        String[] segments = body.split("\\.", -1);
        for (String seg : segments) {
            if (!LexChars.isIdentifier(seg)) {
                return false;
            }
        }
        return true;
    }

    private static ObjectNode validateAndCanonicalizeFieldMeta(JsonNode fld) {
        checkDictKeys(
                fld,
                FIELD_ALLOWED_KEYS,
                List.of("name"),
                Set.of(),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "field"
        );
        JsonNode nameNode = fld.get("name");
        if (nameNode == null
                || !nameNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
            throw invalidInput("field.name 必须为不含英文双引号的合法普通文本");
        }
        ObjectNode out = NF.objectNode();
        out.put("name", nameNode.textValue());
        if (fld.has("description")) {
            JsonNode descNode = fld.get("description");
            if (descNode == null
                    || !descNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
                throw invalidInput("field.description 必须为不含英文双引号的合法普通文本");
            }
            out.put("description", descNode.textValue());
        }
        return out;
    }

    private static ObjectNode validateAndCanonicalizeCurrentSingle(JsonNode cur, String label) {
        if (cur == null || !cur.isObject() || cur.isEmpty()) {
            throw invalidInput(label + " 必须是非空 JSON 对象");
        }
        if (cur.has("value")) {
            checkDictKeys(
                    cur,
                    CURRENT_WITH_VALUE_EXACT_KEYS,
                    List.of("value", "quote"),
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    label
            );
            JsonNode valNode = cur.get("value");
            if (valNode == null
                    || !valNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(valNode.textValue(), true)) {
                throw invalidInput(label + ".value 必须是非空白且无控制字符的字符串");
            }
            JsonNode quoteNode = cur.get("quote");
            if (quoteNode == null || !quoteNode.isTextual() || !isValidQuoteString(quoteNode.textValue())) {
                throw invalidInput(label + ".quote 必须是长度 >= 1 且不含 NUL 的字符串");
            }
            ObjectNode out = NF.objectNode();
            out.put("value", valNode.textValue());
            out.put("quote", quoteNode.textValue());
            return out;
        }
        if (cur.size() == 1 && cur.has("quote")) {
            checkDictKeys(
                    cur,
                    CURRENT_SINGLE_QUOTE_EXACT_KEYS,
                    List.of("quote"),
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    label
            );
            JsonNode quoteNode = cur.get("quote");
            if (quoteNode == null || !quoteNode.isTextual() || !isValidQuoteString(quoteNode.textValue())) {
                throw invalidInput(label + ".quote 必须是长度 >= 1 且不含 NUL 的字符串");
            }
            ObjectNode out = NF.objectNode();
            out.put("quote", quoteNode.textValue());
            return out;
        }
        if (cur.size() == 1 && cur.has("quotes")) {
            checkDictKeys(
                    cur,
                    CURRENT_MULTI_QUOTES_EXACT_KEYS,
                    List.of("quotes"),
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    label
            );
            ArrayNode canonQuotes = VerifyLookbackAttributionCallContract.validateQuotesList(
                    cur.get("quotes"),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    label + ".quotes"
            );
            ObjectNode out = NF.objectNode();
            out.set("quotes", canonQuotes);
            return out;
        }
        throw invalidInput(label + " 必须精确为 {value, quote}、{quote} 或 {quotes} 三种形态之一");
    }

    private static ArrayNode validateAndCanonicalizeBindings(JsonNode bindingsNode, boolean allowMultilineQuote) {
        if (bindingsNode == null || !bindingsNode.isArray()) {
            throw invalidInput("bindings 必须是数组");
        }
        ArrayNode out = NF.arrayNode(bindingsNode.size());
        Set<String> seenRefs = new HashSet<>(bindingsNode.size());
        for (int i = 0; i < bindingsNode.size(); i++) {
            JsonNode item = bindingsNode.get(i);
            String where = "bindings[" + i + "]";
            checkDictKeys(
                    item,
                    BINDING_EXACT_KEYS,
                    List.of("ref", "name", "value"),
                    Set.of("value"),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );

            JsonNode refNode = item.get("ref");
            if (refNode == null || !refNode.isTextual() || !isValidBindingRef(refNode.textValue())) {
                throw invalidInput(where + ".ref 不是合法的名字路径标识符");
            }
            String ref = refNode.textValue();
            if (!seenRefs.add(ref)) {
                throw invalidInput("bindings 存在重复 ref: " + ref);
            }

            JsonNode nameNode = item.get("name");
            if (nameNode == null
                    || !nameNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
                throw invalidInput(where + ".name 必须是不含英文双引号的合法普通文本");
            }

            JsonNode valNode = item.get("value");
            JsonNode canonVal;
            if (valNode.isTextual()) {
                if (!isValidBindingValueString(valNode.textValue(), allowMultilineQuote)) {
                    throw invalidInput(where + ".value 字符串不合法");
                }
                canonVal = NF.textNode(valNode.textValue());
            } else if (valNode.isArray()) {
                ArrayNode arr = NF.arrayNode(valNode.size());
                for (int j = 0; j < valNode.size(); j++) {
                    JsonNode el = valNode.get(j);
                    if (el == null
                            || !el.isTextual()
                            || !isValidBindingValueString(el.textValue(), allowMultilineQuote)) {
                        throw invalidInput(where + ".value[" + j + "] 字符串不合法");
                    }
                    arr.add(el.textValue());
                }
                canonVal = arr;
            } else {
                throw invalidInput(where + ".value 必须是单个字符串或字符串数组");
            }

            ObjectNode entry = NF.objectNode();
            entry.put("ref", ref);
            entry.put("name", nameNode.textValue());
            entry.set("value", canonVal);
            out.add(entry);
        }
        return out;
    }

    private static boolean isValidBindingValueString(String text, boolean allowMultilineQuote) {
        if (!allowMultilineQuote) {
            return InstRuntimeService.isPlainTextValid(text, true);
        }
        try {
            SrcRuntimeService.validateAndCountCodePoints(text);
            return true;
        } catch (SrcException ex) {
            return false;
        }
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

    private static JsonNode stripStringOrArrayValue(JsonNode val) {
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

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }

    private static AiException invalidOutput(String message) {
        return new AiException(AiErrorCode.AI_OUTPUT_INVALID, message);
    }
}
