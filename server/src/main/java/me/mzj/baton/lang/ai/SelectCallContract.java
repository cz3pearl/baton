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
 * 步骤 5.2 {@code "选择"}（{@link AiCallKind#SELECT}）的固定输入、跨输入固定 JSON 输出校验与去实例标识指纹契约实现
 * （规范五、8，第六部分，{@code docs/tests/README.md} 三、9（四））。
 */
public final class SelectCallContract implements AiCallContract {

    public static final SelectCallContract INSTANCE = new SelectCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_ALLOWED_KEYS = Set.of(
            "materials",
            "field",
            "options",
            "previous_problem"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "materials",
            "field",
            "options"
    );

    private static final Set<String> FIELD_EXACT_KEYS = Set.of(
            "name",
            "description"
    );

    private static final Set<String> OPTION_OBJECT_EXACT_KEYS = Set.of(
            "key",
            "label"
    );

    private static final Set<String> OUTPUT_FOUND_TRUE_KEYS = Set.of(
            "found",
            "selected",
            "quote"
    );

    private static final Set<String> OUTPUT_FOUND_FALSE_KEYS = Set.of(
            "found",
            "result"
    );

    private SelectCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.SELECT;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        if (rawInput == null || !rawInput.isObject() || rawInput.isEmpty()) {
            throw invalidInput("选择固定输入必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : rawInput.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw invalidInput("选择固定输入字段值不能为 null、空对象或空数组: " + key);
            }
        }
        for (Iterator<String> it = rawInput.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!INPUT_ALLOWED_KEYS.contains(key)) {
                throw invalidInput("选择固定输入含未声明的键: " + key);
            }
        }
        for (String req : INPUT_REQUIRED_KEYS) {
            if (!rawInput.has(req)) {
                throw invalidInput("选择固定输入缺少必填键: " + req);
            }
        }

        // 1. materials
        JsonNode matsNode = rawInput.get("materials");
        if (!matsNode.isArray() || matsNode.isEmpty()) {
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

        // 2. field（值字段与引用字段按规范 S5 均必填 name 与 description，且均不含英文双引号）
        JsonNode fldNode = rawInput.get("field");
        if (fldNode == null || !fldNode.isObject() || !hasExactKeys(fldNode, FIELD_EXACT_KEYS)) {
            throw invalidInput("field 必须是键集合精确为 {name, description} 的 JSON 对象");
        }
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

        // 3. options（形态 A 纯字符串数组与形态 B ["key", "label"] 对象数组严禁混排，且元素/键不重复）
        JsonNode optsNode = rawInput.get("options");
        if (!optsNode.isArray() || optsNode.isEmpty()) {
            throw invalidInput("options 必须是非空数组");
        }
        ArrayNode canonOpts = validateAndCanonicalizeOptions(optsNode);

        ObjectNode out = NF.objectNode();
        out.set("materials", canonMats);
        out.set("field", canonField);
        out.set("options", canonOpts);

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
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (!obj.isObject() || !obj.has("found")) {
            throw invalidOutput("选择输出必须是包含布尔字段 found 的 JSON 对象");
        }
        JsonNode foundNode = obj.get("found");
        if (foundNode == null || !foundNode.isBoolean()) {
            throw invalidOutput("选择输出 found 字段必须是布尔值");
        }

        if (foundNode.booleanValue()) {
            if (!hasExactKeys(obj, OUTPUT_FOUND_TRUE_KEYS)) {
                throw invalidOutput("选择输出 found=true 分支键集合必须精确为 {found, selected, quote}");
            }
            JsonNode selNode = obj.get("selected");
            JsonNode quoteNode = obj.get("quote");
            if (selNode == null
                    || !selNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(selNode.textValue(), true)) {
                throw invalidOutput("选择输出 selected 必须是非空白且无控制字符的字符串");
            }
            if (quoteNode == null
                    || !quoteNode.isTextual()
                    || quoteNode.textValue().isEmpty()
                    || quoteNode.textValue().indexOf('\0') >= 0) {
                throw invalidOutput("选择输出 quote 必须是长度 >= 1 且不含 NUL 的字符串");
            }
            String selected = selNode.textValue();
            if (canonicalInput != null && !isSelectedAllowedByOptions(selected, canonicalInput)) {
                throw invalidOutput("选择输出 selected 不在输入 options 允许的候选集合中: " + selected);
            }
            ObjectNode canonOut = NF.objectNode();
            canonOut.put("found", true);
            canonOut.put("selected", selected);
            canonOut.put("quote", quoteNode.textValue());
            return canonOut;
        }

        if (!hasExactKeys(obj, OUTPUT_FOUND_FALSE_KEYS)) {
            throw invalidOutput("选择输出 found=false 分支键集合必须精确为 {found, result}");
        }
        JsonNode resNode = obj.get("result");
        if (resNode == null || !resNode.isTextual() || !"没有".equals(resNode.textValue())) {
            throw invalidOutput("选择输出 found=false 分支的 result 必须固定为 '没有'");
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

    static ArrayNode validateAndCanonicalizeOptions(JsonNode optsNode) {
        if (optsNode == null || !optsNode.isArray() || optsNode.isEmpty()) {
            throw invalidInput("options 必须是非空数组");
        }
        ArrayNode canonOpts = NF.arrayNode(optsNode.size());
        JsonNode first = optsNode.get(0);
        if (first != null && first.isTextual()) {
            Set<String> seenOpts = new HashSet<>(optsNode.size());
            for (int i = 0; i < optsNode.size(); i++) {
                JsonNode opt = optsNode.get(i);
                if (opt == null || !opt.isTextual()) {
                    throw invalidInput("options[" + i + "] 必须与首项同为字符串，禁止字符串与对象混排");
                }
                String text = opt.textValue();
                if (!InstRuntimeService.isPlainTextValid(text, true)) {
                    throw invalidInput("options[" + i + "] 必须是非空白且无控制字符的字符串");
                }
                if (!seenOpts.add(text)) {
                    throw invalidInput("options 存在重复选项: " + text);
                }
                canonOpts.add(text);
            }
            return canonOpts;
        }

        if (first != null && first.isObject()) {
            Set<String> seenKeys = new HashSet<>(optsNode.size());
            for (int i = 0; i < optsNode.size(); i++) {
                JsonNode opt = optsNode.get(i);
                if (opt == null || !opt.isObject()) {
                    throw invalidInput("options[" + i + "] 必须与首项同为 JSON 对象，禁止混排");
                }
                if (!hasExactKeys(opt, OPTION_OBJECT_EXACT_KEYS)) {
                    throw invalidInput("options[" + i + "] 键集合必须精确为 {key, label}");
                }
                JsonNode keyNode = opt.get("key");
                JsonNode labelNode = opt.get("label");
                if (keyNode == null
                        || !keyNode.isTextual()
                        || !InstRuntimeService.isPlainTextValid(keyNode.textValue(), true)
                        || labelNode == null
                        || !labelNode.isTextual()
                        || !InstRuntimeService.isPlainTextValid(labelNode.textValue(), true)) {
                    throw invalidInput("options[" + i + "] 的 key 与 label 必须是非空白且无控制字符的字符串");
                }
                String key = keyNode.textValue();
                if (!seenKeys.add(key)) {
                    throw invalidInput("options 存在重复 key: " + key);
                }
                ObjectNode canonOpt = NF.objectNode();
                canonOpt.put("key", key);
                canonOpt.put("label", labelNode.textValue());
                canonOpts.add(canonOpt);
            }
            return canonOpts;
        }

        throw invalidInput("options 元素必须是字符串或 {key, label} 对象");
    }

    static boolean isSelectedAllowedByOptions(String selected, JsonNode canonicalInput) {
        if (!canonicalInput.isObject()) {
            return false;
        }
        JsonNode opts = canonicalInput.get("options");
        if (opts == null || !opts.isArray() || opts.isEmpty()) {
            return false;
        }
        JsonNode first = opts.get(0);
        if (first != null && first.isTextual()) {
            for (JsonNode opt : opts) {
                if (opt != null && opt.isTextual() && selected.equals(opt.textValue())) {
                    return true;
                }
            }
            return false;
        }
        if (first != null && first.isObject()) {
            for (JsonNode opt : opts) {
                if (opt != null && opt.isObject()) {
                    JsonNode k = opt.get("key");
                    if (k != null && k.isTextual() && selected.equals(k.textValue())) {
                        return true;
                    }
                }
            }
            return false;
        }
        return false;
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
