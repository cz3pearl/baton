package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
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
 * 步骤 5.3 {@code "定位出处"}（{@link AiCallKind#LOCATE_SOURCE}）的固定输入、固定 JSON 输出校验
 * 与去实例标识指纹契约实现（规范四、1 {@code S5}，五、4，第六部分，{@code docs/tests/README.md} 三、9（四））。
 */
public final class LocateSourceCallContract implements AiCallContract {

    public static final LocateSourceCallContract INSTANCE = new LocateSourceCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_ALLOWED_KEYS = Set.of(
            "materials",
            "field",
            "target_type",
            "previous_problem"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "materials",
            "field",
            "target_type"
    );

    private static final Set<String> FIELD_ALLOWED_KEYS = Set.of(
            "name",
            "description"
    );

    private static final List<String> FIELD_REQUIRED_KEYS = List.of(
            "name"
    );

    private static final Set<String> TARGET_TYPE_ALLOWED_KEYS = Set.of(
            "name",
            "description",
            "sentence"
    );

    private static final List<String> TARGET_TYPE_REQUIRED_KEYS = List.of(
            "name",
            "sentence"
    );

    private static final Set<String> OUTPUT_FOUND_TRUE_QUOTE_KEYS = Set.of(
            "found",
            "quote"
    );

    private static final Set<String> OUTPUT_FOUND_TRUE_QUOTES_KEYS = Set.of(
            "found",
            "quotes"
    );

    private static final Set<String> OUTPUT_FOUND_FALSE_KEYS = Set.of(
            "found",
            "result"
    );

    private LocateSourceCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.LOCATE_SOURCE;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        checkDictKeys(rawInput, INPUT_ALLOWED_KEYS, INPUT_REQUIRED_KEYS, "定位出处固定输入");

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

        // 2. field（按规范 S5 复合字段的 description 可选，name 与可选 description 均不含英文双引号）
        ObjectNode canonField = validateAndCanonicalizeFieldMeta(rawInput.get("field"));

        // 3. target_type（name、sentence 必填，description 可选；sentence 复用 TemplateParser.parse 单一真源并核验槽位无重复）
        ObjectNode canonTargetType = validateAndCanonicalizeTargetType(rawInput.get("target_type"));

        ObjectNode out = NF.objectNode();
        out.set("materials", canonMats);
        out.set("field", canonField);
        out.set("target_type", canonTargetType);

        // 4. previous_problem（可选，与 ExtractCallContract 同源校验）
        if (rawInput.has("previous_problem")) {
            out.set("previous_problem", ExtractCallContract.validateAndCanonicalizePreviousProblem(
                    rawInput.get("previous_problem")
            ));
        }

        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (!obj.isObject() || !obj.has("found")) {
            throw invalidOutput("定位出处输出必须是包含布尔字段 found 的 JSON 对象");
        }
        JsonNode foundNode = obj.get("found");
        if (foundNode == null || !foundNode.isBoolean()) {
            throw invalidOutput("定位出处输出 found 字段必须是布尔值");
        }

        if (foundNode.booleanValue()) {
            if (hasExactKeys(obj, OUTPUT_FOUND_TRUE_QUOTE_KEYS)) {
                JsonNode quoteNode = obj.get("quote");
                if (quoteNode == null
                        || !quoteNode.isTextual()
                        || quoteNode.textValue().isEmpty()
                        || quoteNode.textValue().indexOf('\0') >= 0) {
                    throw invalidOutput("定位出处输出 quote 必须是长度 >= 1 且不含 NUL 的字符串");
                }
                ObjectNode canonOut = NF.objectNode();
                canonOut.put("found", true);
                canonOut.put("quote", quoteNode.textValue());
                return canonOut;
            }
            if (hasExactKeys(obj, OUTPUT_FOUND_TRUE_QUOTES_KEYS)) {
                ArrayNode canonQuotes = VerifyLookbackAttributionCallContract.validateQuotesList(
                        obj.get("quotes"),
                        AiErrorCode.AI_OUTPUT_INVALID,
                        "定位出处输出 quotes"
                );
                ObjectNode canonOut = NF.objectNode();
                canonOut.put("found", true);
                canonOut.set("quotes", canonQuotes);
                return canonOut;
            }
            throw invalidOutput("定位出处输出 found=true 分支键集合必须精确为 {found, quote} 或 {found, quotes}");
        }

        if (!hasExactKeys(obj, OUTPUT_FOUND_FALSE_KEYS)) {
            throw invalidOutput("定位出处输出 found=false 分支键集合必须精确为 {found, result}");
        }
        JsonNode resNode = obj.get("result");
        if (resNode == null || !resNode.isTextual() || !"没有".equals(resNode.textValue())) {
            throw invalidOutput("定位出处输出 found=false 分支的 result 必须固定为 '没有'");
        }
        ObjectNode canonOut = NF.objectNode();
        canonOut.put("found", false);
        canonOut.put("result", "没有");
        return canonOut;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        JsonNode ppNode = copied.get("previous_problem");
        if (ppNode != null && ppNode.isObject()) {
            ObjectNode pp = (ObjectNode) ppNode;
            JsonNode pos = pp.get("position");
            if (pos != null && pos.isTextual()) {
                pp.put("position", AiCacheFingerprints.stripIdsIfPositionString(pos.textValue()));
            }
            JsonNode foundAt = pp.get("found_at");
            if (foundAt != null && foundAt.isTextual()) {
                pp.put("found_at", AiCacheFingerprints.stripIdsIfPositionString(foundAt.textValue()));
            }
        }
        return copied;
    }

    private static ObjectNode validateAndCanonicalizeFieldMeta(JsonNode fld) {
        checkDictKeys(fld, FIELD_ALLOWED_KEYS, FIELD_REQUIRED_KEYS, "field");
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

    private static ObjectNode validateAndCanonicalizeTargetType(JsonNode tt) {
        checkDictKeys(tt, TARGET_TYPE_ALLOWED_KEYS, TARGET_TYPE_REQUIRED_KEYS, "target_type");
        JsonNode nameNode = tt.get("name");
        if (nameNode == null
                || !nameNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
            throw invalidInput("target_type.name 必须是不含英文双引号的合法普通文本");
        }
        ObjectNode out = NF.objectNode();
        out.put("name", nameNode.textValue());
        if (tt.has("description")) {
            JsonNode descNode = tt.get("description");
            if (descNode == null
                    || !descNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
                throw invalidInput("target_type.description 必须是不含英文双引号的合法普通文本");
            }
            out.put("description", descNode.textValue());
        }

        JsonNode sentenceNode = tt.get("sentence");
        if (sentenceNode == null
                || !sentenceNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(sentenceNode.textValue(), true)) {
            throw invalidInput("target_type.sentence 必须是非空白且无控制字符的字符串");
        }
        String sentence = sentenceNode.textValue();
        validateTemplateSentenceSlotsNoDuplicates(sentence);
        out.put("sentence", sentence);
        return out;
    }

    private static void validateTemplateSentenceSlotsNoDuplicates(String sentence) {
        final Template parsed;
        try {
            parsed = TemplateParser.parse(sentence);
        } catch (SyntaxException ex) {
            throw invalidInput("target_type.sentence 定义句模板不合句法: " + ex.getMessage());
        }
        Set<String> seenSlots = new HashSet<>();
        collectAndCheckUniqueSlots(parsed.parts(), seenSlots);
    }

    private static void collectAndCheckUniqueSlots(List<TemplatePart> parts, Set<String> seenSlots) {
        for (TemplatePart part : parts) {
            if (part instanceof TemplatePart.SlotPart slotPart) {
                if (!seenSlots.add(slotPart.field())) {
                    throw invalidInput("target_type.sentence 存在重复字段槽位: " + slotPart.field());
                }
            } else if (part instanceof TemplatePart.FragmentPart fragmentPart) {
                collectAndCheckUniqueSlots(fragmentPart.fragment(), seenSlots);
            }
        }
    }

    private static void checkDictKeys(
            JsonNode obj,
            Set<String> allowedKeys,
            List<String> requiredKeys,
            String label
    ) {
        if (obj == null || !obj.isObject() || obj.isEmpty()) {
            throw invalidInput(label + " 必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : obj.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw invalidInput(label + "." + key + " 不能为 null、空对象或空数组");
            }
        }
        for (Iterator<String> it = obj.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowedKeys.contains(key)) {
                throw invalidInput(label + " 含未声明的键: " + key);
            }
        }
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                throw invalidInput(label + " 缺少必填键: " + req);
            }
        }
    }

    private static boolean hasExactKeys(JsonNode obj, Set<String> expectedKeys) {
        if (obj.size() != expectedKeys.size()) {
            return false;
        }
        for (String key : expectedKeys) {
            if (!obj.has(key)) {
                return false;
            }
        }
        return true;
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }

    private static AiException invalidOutput(String message) {
        return new AiException(AiErrorCode.AI_OUTPUT_INVALID, message);
    }
}
