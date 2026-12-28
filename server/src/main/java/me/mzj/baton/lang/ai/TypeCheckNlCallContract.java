package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.Template;
import me.mzj.baton.lang.syntax.TemplateParser;
import me.mzj.baton.lang.syntax.TemplatePart;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.5 {@code "类型校验（自然语言）"}（{@link AiCallKind#TYPE_CHECK_NL}）的固定输入、跨输入固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范五、7，五、11，第六部分，{@code docs/tests/README.md} 三、9（四））。
 */
public final class TypeCheckNlCallContract implements AiCallContract {

    public static final TypeCheckNlCallContract INSTANCE = new TypeCheckNlCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "sentence",
            "check_text",
            "bindings"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "sentence",
            "check_text",
            "bindings"
    );

    private static final Set<String> BINDING_EXACT_KEYS = Set.of(
            "ref",
            "name",
            "value"
    );

    private static final List<String> BINDING_REQUIRED_KEYS = List.of(
            "ref",
            "name",
            "value"
    );

    private static final Set<String> OUTPUT_YES_EXACT_KEYS = Set.of(
            "conclusion",
            "reason"
    );

    private static final List<String> OUTPUT_YES_REQUIRED_KEYS = List.of(
            "conclusion",
            "reason"
    );

    private static final Set<String> OUTPUT_NO_ALLOWED_KEYS = Set.of(
            "conclusion",
            "involved_fields",
            "evidence_quotes",
            "reason"
    );

    private static final List<String> OUTPUT_NO_REQUIRED_KEYS = List.of(
            "conclusion",
            "involved_fields",
            "reason"
    );

    private TypeCheckNlCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.TYPE_CHECK_NL;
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
                Set.of(),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "类型校验（自然语言）固定输入"
        );

        // 1. sentence（非空白无控制字符，允许英文双引号；满足定义句句法、槽位无重复且至少含 1 个字段槽位）
        JsonNode sentenceNode = rawInput.get("sentence");
        if (sentenceNode == null || !sentenceNode.isTextual()) {
            throw invalidInput("sentence 必须是字符串");
        }
        String sentence = sentenceNode.textValue();
        extractAndValidateSentenceSlots(sentence, AiErrorCode.FORMAT_VALUE_INVALID);

        // 2. check_text（非空白无控制字符，允许英文双引号）
        JsonNode checkTextNode = rawInput.get("check_text");
        if (checkTextNode == null
                || !checkTextNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(checkTextNode.textValue(), true)) {
            throw invalidInput("check_text 必须是非空白且无控制字符的字符串");
        }

        // 3. bindings（必须是非空数组，禁止空数组 []）
        ArrayNode canonBindings = validateAndCanonicalizeBindings(rawInput.get("bindings"));

        ObjectNode out = NF.objectNode();
        out.put("sentence", sentence);
        out.put("check_text", checkTextNode.textValue());
        out.set("bindings", canonBindings);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (obj == null || !obj.isObject() || !obj.has("conclusion")) {
            throw invalidOutput("类型校验（自然语言）输出必须是包含 conclusion 的 JSON 对象");
        }
        JsonNode concNode = obj.get("conclusion");
        if (concNode == null || !concNode.isTextual()) {
            throw invalidOutput("类型校验（自然语言）输出 conclusion 必须是字符串");
        }
        String conc = concNode.textValue();
        if (!"是".equals(conc) && !"否".equals(conc)) {
            throw invalidOutput("类型校验（自然语言）输出 conclusion 必须为 '是' 或 '否'");
        }

        if ("是".equals(conc)) {
            checkDictKeys(
                    obj,
                    OUTPUT_YES_EXACT_KEYS,
                    OUTPUT_YES_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.AI_OUTPUT_INVALID,
                    "类型校验（自然语言）输出"
            );
            JsonNode reasonNode = obj.get("reason");
            if (reasonNode == null
                    || !reasonNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
                throw invalidOutput("类型校验（自然语言）输出 reason 必须是不含英文双引号的合法普通文本");
            }
            ObjectNode out = NF.objectNode();
            out.put("conclusion", "是");
            out.put("reason", reasonNode.textValue());
            return out;
        }

        checkDictKeys(
                obj,
                OUTPUT_NO_ALLOWED_KEYS,
                OUTPUT_NO_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.AI_OUTPUT_INVALID,
                "类型校验（自然语言）输出"
        );

        JsonNode invNode = obj.get("involved_fields");
        if (invNode == null || !invNode.isArray() || invNode.isEmpty()) {
            throw invalidOutput("类型校验（自然语言）输出 involved_fields 必须是非空标识符数组");
        }

        Set<String> allowedSlots = null;
        if (canonicalInput != null) {
            if (!canonicalInput.isObject()
                    || !canonicalInput.has("sentence")
                    || !canonicalInput.get("sentence").isTextual()) {
                throw invalidOutput("canonicalInput.sentence 缺失或非字符串");
            }
            allowedSlots = extractAndValidateSentenceSlots(
                    canonicalInput.get("sentence").textValue(),
                    AiErrorCode.AI_OUTPUT_INVALID
            );
        }

        Set<String> seenFields = new HashSet<>(invNode.size());
        ArrayNode canonInv = NF.arrayNode(invNode.size());
        for (int i = 0; i < invNode.size(); i++) {
            JsonNode fNode = invNode.get(i);
            if (fNode == null || !fNode.isTextual() || !LexChars.isIdentifier(fNode.textValue())) {
                throw invalidOutput("类型校验（自然语言）输出 involved_fields[" + i + "] 不是合法字段标识符");
            }
            String fid = fNode.textValue();
            if (!seenFields.add(fid)) {
                throw invalidOutput("类型校验（自然语言）输出 involved_fields 存在重复字段: " + fid);
            }
            if (allowedSlots != null && !allowedSlots.contains(fid)) {
                throw invalidOutput("类型校验（自然语言）输出 involved_fields 越出定义句字段槽位集合: " + fid);
            }
            canonInv.add(fid);
        }

        ArrayNode canonQuotes = null;
        if (obj.has("evidence_quotes")) {
            JsonNode eqsNode = obj.get("evidence_quotes");
            if (eqsNode == null || !eqsNode.isArray() || eqsNode.isEmpty()) {
                throw invalidOutput("类型校验（自然语言）输出 evidence_quotes 给出时必须是非空字符串数组");
            }
            canonQuotes = NF.arrayNode(eqsNode.size());
            for (int i = 0; i < eqsNode.size(); i++) {
                JsonNode q = eqsNode.get(i);
                if (q == null || !q.isTextual() || !isValidQuoteString(q.textValue())) {
                    throw invalidOutput("类型校验（自然语言）输出 evidence_quotes[" + i + "] 必须是长度 >= 1 且不含 NUL 的字符串");
                }
                canonQuotes.add(q.textValue());
            }
        }

        JsonNode reasonNode = obj.get("reason");
        if (reasonNode == null
                || !reasonNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
            throw invalidOutput("类型校验（自然语言）输出 reason 必须是不含英文双引号的合法普通文本");
        }

        ObjectNode out = NF.objectNode();
        out.put("conclusion", "否");
        out.set("involved_fields", canonInv);
        if (canonQuotes != null) {
            out.set("evidence_quotes", canonQuotes);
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
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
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

    private static Set<String> extractAndValidateSentenceSlots(String sentence, AiErrorCode errorCode) {
        if (!InstRuntimeService.isPlainTextValid(sentence, true)) {
            throw new AiException(errorCode, "sentence 必须是非空白且无控制字符的字符串");
        }
        final Template parsed;
        try {
            parsed = TemplateParser.parse(sentence);
        } catch (SyntaxException ex) {
            throw new AiException(errorCode, "sentence 定义句模板不合句法: " + ex.getMessage());
        }
        Set<String> seenSlots = new HashSet<>();
        collectAndCheckUniqueSlots(parsed.parts(), seenSlots, errorCode);
        if (seenSlots.isEmpty()) {
            throw new AiException(errorCode, "sentence 定义句模板必须至少包含 1 个字段槽位");
        }
        return Set.copyOf(seenSlots);
    }

    private static void collectAndCheckUniqueSlots(
            List<TemplatePart> parts,
            Set<String> seenSlots,
            AiErrorCode errorCode
    ) {
        for (TemplatePart part : parts) {
            if (part instanceof TemplatePart.SlotPart slotPart) {
                if (!seenSlots.add(slotPart.field())) {
                    throw new AiException(errorCode, "sentence 存在重复字段槽位: " + slotPart.field());
                }
            } else if (part instanceof TemplatePart.FragmentPart fragmentPart) {
                collectAndCheckUniqueSlots(fragmentPart.fragment(), seenSlots, errorCode);
            }
        }
    }

    private static ArrayNode validateAndCanonicalizeBindings(JsonNode bindingsNode) {
        if (bindingsNode == null || !bindingsNode.isArray() || bindingsNode.isEmpty()) {
            throw invalidInput("bindings 必须是非空数组");
        }
        ArrayNode out = NF.arrayNode(bindingsNode.size());
        Set<String> seenRefs = new HashSet<>(bindingsNode.size());
        for (int i = 0; i < bindingsNode.size(); i++) {
            JsonNode item = bindingsNode.get(i);
            String where = "bindings[" + i + "]";
            checkDictKeys(
                    item,
                    BINDING_EXACT_KEYS,
                    BINDING_REQUIRED_KEYS,
                    Set.of("value"),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );

            JsonNode refNode = item.get("ref");
            if (refNode == null || !refNode.isTextual() || !FieldCheckNlCallContract.isValidBindingRef(refNode.textValue())) {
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
                if (!InstRuntimeService.isPlainTextValid(valNode.textValue(), true)) {
                    throw invalidInput(where + ".value 必须是非空白且无控制字符的字符串");
                }
                canonVal = NF.textNode(valNode.textValue());
            } else if (valNode.isArray()) {
                ArrayNode arr = NF.arrayNode(valNode.size());
                for (int j = 0; j < valNode.size(); j++) {
                    JsonNode el = valNode.get(j);
                    if (el == null
                            || !el.isTextual()
                            || !InstRuntimeService.isPlainTextValid(el.textValue(), true)) {
                        throw invalidInput(where + ".value[" + j + "] 必须是非空白且无控制字符的字符串");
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
