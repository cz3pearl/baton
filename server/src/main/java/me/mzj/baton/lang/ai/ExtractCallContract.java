package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.eval.EvalEnvironment;
import me.mzj.baton.lang.eval.EvalResult;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.syntax.SyntaxSymbols;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 步骤 4.5 唯一示例调用 {@code "抽取"} 的完整固定输入与固定 JSON 输出契约实现（规范第六部分，{@code docs/tests/README.md} 三、8（九）2）。
 */
public final class ExtractCallContract implements AiCallContract {

    public static final ExtractCallContract INSTANCE = new ExtractCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_ALLOWED_KEYS = Set.of(
            "materials",
            "field",
            "params",
            "prior_fields",
            "previous_problem"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "materials",
            "field",
            "params",
            "prior_fields"
    );

    private static final Set<String> FIELD_EXACT_KEYS = Set.of(
            "name",
            "description",
            "type"
    );

    private static final Set<String> FIELD_TYPE_ALLOWED_KEYS = Set.of(
            "base",
            "options",
            "options_ordered",
            "min_value",
            "max_value"
    );

    private static final Set<String> NAMED_VALUE_EXACT_KEYS = Set.of(
            "name",
            "value"
    );

    private static final Set<String> PREVIOUS_PROBLEM_EXACT_KEYS = Set.of(
            "kind",
            "position",
            "found_at",
            "reason"
    );

    private static final Set<String> PREVIOUS_PROBLEM_WITH_CANDIDATES_ALLOWED_KEYS = Set.of(
            "kind",
            "position",
            "candidate_sources",
            "found_at",
            "reason"
    );

    private static final List<String> PREVIOUS_PROBLEM_REQUIRED_KEYS = List.of(
            "kind",
            "position",
            "found_at",
            "reason"
    );

    private static final Set<String> OUTPUT_FOUND_TRUE_KEYS = Set.of(
            "found",
            "value",
            "quote"
    );

    private static final Set<String> OUTPUT_FOUND_FALSE_KEYS = Set.of(
            "found",
            "result"
    );

    private ExtractCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.EXTRACT;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        if (rawInput == null || !rawInput.isObject() || rawInput.isEmpty()) {
            throw invalidInput("抽取固定输入必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : rawInput.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null || val.isNull() || (val.isObject() && val.isEmpty())) {
                throw invalidInput("抽取固定输入字段值不能为 null 或空对象: " + key);
            }
            if (val.isArray() && val.isEmpty() && !"params".equals(key) && !"prior_fields".equals(key)) {
                throw invalidInput("抽取固定输入字段不允许为空数组: " + key);
            }
        }
        for (Iterator<String> it = rawInput.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!INPUT_ALLOWED_KEYS.contains(key)) {
                throw invalidInput("抽取固定输入含未声明的键: " + key);
            }
        }
        for (String req : INPUT_REQUIRED_KEYS) {
            if (!rawInput.has(req)) {
                throw invalidInput("抽取固定输入缺少必填键: " + req);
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

        // 2. field
        ObjectNode canonField = validateAndCanonicalizeField(rawInput.get("field"));

        // 3. params & prior_fields（数组本身及内部 value 为数组时均允许 []）
        ArrayNode canonParams = validateNamedValues(rawInput.get("params"), "params");
        ArrayNode canonPriors = validateNamedValues(rawInput.get("prior_fields"), "prior_fields");

        ObjectNode out = NF.objectNode();
        out.set("materials", canonMats);
        out.set("field", canonField);
        out.set("params", canonParams);
        out.set("prior_fields", canonPriors);

        // 4. previous_problem（可选，重试带上次的问题记录）
        if (rawInput.has("previous_problem")) {
            out.set("previous_problem", validateAndCanonicalizePreviousProblem(rawInput.get("previous_problem")));
        }

        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (!obj.isObject() || !obj.has("found")) {
            throw invalidOutput("抽取输出必须是包含布尔字段 found 的 JSON 对象");
        }
        JsonNode foundNode = obj.get("found");
        if (foundNode == null || !foundNode.isBoolean()) {
            throw invalidOutput("抽取输出 found 字段必须是布尔值");
        }

        if (foundNode.booleanValue()) {
            if (!hasExactKeys(obj, OUTPUT_FOUND_TRUE_KEYS)) {
                throw invalidOutput("抽取输出 found=true 分支键集合必须精确为 {found, value, quote}");
            }
            JsonNode valNode = obj.get("value");
            JsonNode quoteNode = obj.get("quote");
            if (valNode == null
                    || !valNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(valNode.textValue(), true)) {
                throw invalidOutput("抽取输出 value 必须是非空白且无控制字符的字符串");
            }
            if (quoteNode == null
                    || !quoteNode.isTextual()
                    || quoteNode.textValue().isEmpty()
                    || quoteNode.textValue().indexOf('\0') >= 0) {
                throw invalidOutput("抽取输出 quote 必须是长度 >= 1 且不含 NUL 的字符串");
            }
            ObjectNode canonOut = NF.objectNode();
            canonOut.put("found", true);
            canonOut.put("value", valNode.textValue());
            canonOut.put("quote", quoteNode.textValue());
            return canonOut;
        }

        if (!hasExactKeys(obj, OUTPUT_FOUND_FALSE_KEYS)) {
            throw invalidOutput("抽取输出 found=false 分支键集合必须精确为 {found, result}");
        }
        JsonNode resNode = obj.get("result");
        if (resNode == null || !resNode.isTextual() || !"没有".equals(resNode.textValue())) {
            throw invalidOutput("抽取输出 found=false 分支的 result 必须固定为 '没有'");
        }
        ObjectNode canonOut = NF.objectNode();
        canonOut.put("found", false);
        canonOut.put("result", "没有");
        return canonOut;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        return AiCacheFingerprints.stripExtractInputInstanceIds(canonicalInput);
    }

    private static ObjectNode validateAndCanonicalizeField(JsonNode fld) {
        if (fld == null || !fld.isObject() || !hasExactKeys(fld, FIELD_EXACT_KEYS)) {
            throw invalidInput("field 必须是键集合精确为 {name, description, type} 的 JSON 对象");
        }
        JsonNode nameNode = fld.get("name");
        JsonNode descNode = fld.get("description");
        if (nameNode == null
                || !nameNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)
                || descNode == null
                || !descNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(descNode.textValue(), false)) {
            throw invalidInput("field.name 与 field.description 必须为合法普通文本");
        }

        JsonNode ft = fld.get("type");
        if (ft == null || !ft.isObject() || ft.isEmpty()) {
            throw invalidInput("field.type 必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : ft.properties()) {
            JsonNode tv = entry.getValue();
            if (tv == null
                    || tv.isNull()
                    || (tv.isObject() && tv.isEmpty())
                    || (tv.isArray() && tv.isEmpty())) {
                throw invalidInput("field.type 属性值不能为 null、空对象或空数组: " + entry.getKey());
            }
        }
        for (Iterator<String> it = ft.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!FIELD_TYPE_ALLOWED_KEYS.contains(key)) {
                throw invalidInput("field.type 含未声明的键: " + key);
            }
        }
        if (!ft.has("base")) {
            throw invalidInput("field.type 缺少必填键 base");
        }

        JsonNode baseNode = ft.get("base");
        if (!baseNode.isTextual() || !InstRuntimeService.SIX_VALUE_BUILTINS.contains(baseNode.textValue())) {
            throw invalidInput("field.type.base 必须为 6 种内置值类型之一");
        }
        String baseTy = baseNode.textValue();

        ObjectNode canonFt = NF.objectNode();
        canonFt.put("base", baseTy);

        List<String> optsList = null;
        if (ft.has("options")) {
            JsonNode optsNode = ft.get("options");
            if (!optsNode.isArray() || optsNode.isEmpty()) {
                throw invalidInput("field.type.options 必须是非空数组");
            }
            optsList = new ArrayList<>(optsNode.size());
            ArrayNode canonOpts = NF.arrayNode(optsNode.size());
            for (int i = 0; i < optsNode.size(); i++) {
                JsonNode opt = optsNode.get(i);
                if (opt == null || !opt.isTextual() || !isValidExtractLiteral(baseTy, opt.textValue())) {
                    throw invalidInput("field.type.options[" + i + "] 不符合 " + baseTy + " 规范字面量");
                }
                optsList.add(opt.textValue());
                canonOpts.add(opt.textValue());
            }
            canonFt.set("options", canonOpts);
        }

        if (ft.has("options_ordered")) {
            JsonNode ooNode = ft.get("options_ordered");
            if (!ooNode.isBoolean()) {
                throw invalidInput("field.type.options_ordered 必须是布尔值");
            }
            boolean oo = ooNode.booleanValue();
            if (oo) {
                if (StaticChecker.isOrderedBuiltinValueType(baseTy)
                        || optsList == null
                        || optsList.isEmpty()
                        || new HashSet<>(optsList).size() != optsList.size()) {
                    throw invalidInput("options_ordered=true 仅允许无序基础值类型且须提供不重复的非空 options");
                }
            }
            canonFt.put("options_ordered", oo);
        }

        String minVal = null;
        if (ft.has("min_value")) {
            JsonNode minNode = ft.get("min_value");
            if (!StaticChecker.isOrderedBuiltinValueType(baseTy)
                    || !minNode.isTextual()
                    || !isValidExtractLiteral(baseTy, minNode.textValue())) {
                throw invalidInput("field.type.min_value 不合法或基础类型不支持上下界");
            }
            minVal = minNode.textValue();
            canonFt.put("min_value", minVal);
        }

        String maxVal = null;
        if (ft.has("max_value")) {
            JsonNode maxNode = ft.get("max_value");
            if (!StaticChecker.isOrderedBuiltinValueType(baseTy)
                    || !maxNode.isTextual()
                    || !isValidExtractLiteral(baseTy, maxNode.textValue())) {
                throw invalidInput("field.type.max_value 不合法或基础类型不支持上下界");
            }
            maxVal = maxNode.textValue();
            canonFt.put("max_value", maxVal);
        }

        if (minVal != null && maxVal != null) {
            EvalResult orderCmp = EvalEnvironment.compareOrderValues(
                    SyntaxSymbols.BinaryOp.LTE,
                    baseTy,
                    minVal,
                    maxVal,
                    null
            );
            if (orderCmp != EvalResult.TRUE) {
                throw invalidInput("field.type.min_value 必须恒不高于 max_value");
            }
        }

        ObjectNode canonField = NF.objectNode();
        canonField.put("name", nameNode.textValue());
        canonField.put("description", descNode.textValue());
        canonField.set("type", canonFt);
        return canonField;
    }

    private static ArrayNode validateNamedValues(JsonNode arrNode, String label) {
        if (arrNode == null || !arrNode.isArray()) {
            throw invalidInput(label + " 必须是数组");
        }
        ArrayNode out = NF.arrayNode(arrNode.size());
        for (int i = 0; i < arrNode.size(); i++) {
            JsonNode item = arrNode.get(i);
            if (item == null || !item.isObject() || !hasExactKeys(item, NAMED_VALUE_EXACT_KEYS)) {
                throw invalidInput(label + "[" + i + "] 必须是键集合精确为 {name, value} 的对象");
            }
            JsonNode nameNode = item.get("name");
            if (nameNode == null
                    || !nameNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(nameNode.textValue(), false)) {
                throw invalidInput(label + "[" + i + "].name 必须是合法普通文本");
            }
            JsonNode vNode = item.get("value");
            if (vNode == null || vNode.isNull()) {
                throw invalidInput(label + "[" + i + "].value 不能为 null");
            }
            JsonNode canonVal;
            if (vNode.isTextual()) {
                if (!InstRuntimeService.isPlainTextValid(vNode.textValue(), true)) {
                    throw invalidInput(label + "[" + i + "].value 必须是非空白且无控制字符的字符串");
                }
                canonVal = NF.textNode(vNode.textValue());
            } else if (vNode.isArray()) {
                ArrayNode valArr = NF.arrayNode(vNode.size());
                for (int j = 0; j < vNode.size(); j++) {
                    JsonNode el = vNode.get(j);
                    if (el == null
                            || !el.isTextual()
                            || !InstRuntimeService.isPlainTextValid(el.textValue(), true)) {
                        throw invalidInput(label + "[" + i + "].value[" + j + "] 必须是非空白且无控制字符的字符串");
                    }
                    valArr.add(el.textValue());
                }
                canonVal = valArr;
            } else {
                throw invalidInput(label + "[" + i + "].value 必须是单个字符串或字符串数组");
            }

            ObjectNode entry = NF.objectNode();
            entry.put("name", nameNode.textValue());
            entry.set("value", canonVal);
            out.add(entry);
        }
        return out;
    }

    static ObjectNode validateAndCanonicalizePreviousProblem(JsonNode pp) {
        return validateAndCanonicalizePreviousProblem(pp, false);
    }

    static ObjectNode validateAndCanonicalizePreviousProblem(JsonNode pp, boolean allowCandidateSources) {
        if (pp == null || !pp.isObject() || pp.isEmpty()) {
            throw invalidInput("previous_problem 必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : pp.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw invalidInput("previous_problem." + key + " 不能为 null、空对象或空数组");
            }
        }
        Set<String> allowedKeys = allowCandidateSources
                ? PREVIOUS_PROBLEM_WITH_CANDIDATES_ALLOWED_KEYS
                : PREVIOUS_PROBLEM_EXACT_KEYS;
        for (Iterator<String> it = pp.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowedKeys.contains(key)) {
                throw invalidInput("previous_problem 含未声明的键: " + key);
            }
        }
        for (String req : PREVIOUS_PROBLEM_REQUIRED_KEYS) {
            if (!pp.has(req)) {
                throw invalidInput("previous_problem 缺少必填键: " + req);
            }
        }

        JsonNode kindNode = pp.get("kind");
        if (kindNode == null || !kindNode.isTextual() || ProblemKind.tryFromLabel(kindNode.textValue()).isEmpty()) {
            throw invalidInput("previous_problem.kind 不属于规范问题表的 14 种问题之一");
        }
        JsonNode posNode = pp.get("position");
        if (posNode == null || !posNode.isTextual()) {
            throw invalidInput("previous_problem.position 必须是实例位置字符串");
        }
        try {
            InstancePosition.parse(posNode.textValue());
        } catch (LexException | IllegalArgumentException ex) {
            throw invalidInput("previous_problem.position 不是合法的实例位置: " + posNode.textValue());
        }

        ArrayNode canonCandidateSources = null;
        if (allowCandidateSources && pp.has("candidate_sources")) {
            JsonNode csNode = pp.get("candidate_sources");
            if (csNode == null || !csNode.isArray() || csNode.isEmpty()) {
                throw invalidInput("previous_problem.candidate_sources 必须是非空素材位置字符串数组");
            }
            canonCandidateSources = NF.arrayNode(csNode.size());
            for (int i = 0; i < csNode.size(); i++) {
                JsonNode mp = csNode.get(i);
                if (mp == null || !mp.isTextual()) {
                    throw invalidInput("previous_problem.candidate_sources[" + i + "] 必须是素材位置字符串");
                }
                try {
                    MaterialPosition.parse(mp.textValue());
                } catch (LexException | IllegalArgumentException ex) {
                    throw invalidInput(
                            "previous_problem.candidate_sources[" + i + "] 不是合法的素材位置: " + mp.textValue()
                    );
                }
                canonCandidateSources.add(mp.textValue());
            }
        }

        JsonNode foundAtNode = pp.get("found_at");
        JsonNode reasonNode = pp.get("reason");
        if (foundAtNode == null
                || !foundAtNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(foundAtNode.textValue(), true)
                || reasonNode == null
                || !reasonNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), true)) {
            throw invalidInput("previous_problem.found_at 与 reason 必须为非空白且无控制字符的字符串");
        }

        ObjectNode out = NF.objectNode();
        out.put("kind", kindNode.textValue());
        out.put("position", posNode.textValue());
        if (canonCandidateSources != null) {
            out.set("candidate_sources", canonCandidateSources);
        }
        out.put("found_at", foundAtNode.textValue());
        out.put("reason", reasonNode.textValue());
        return out;
    }

    private static boolean isValidExtractLiteral(String baseType, String val) {
        if (val == null) {
            return false;
        }
        if ("def/core/text".equals(baseType)) {
            return InstRuntimeService.isPlainTextValid(val, false);
        }
        if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(baseType)) {
            String wireName = baseType.substring("def/core/".length());
            try {
                Literals.parse(LiteralKind.fromWireName(wireName), val);
                return true;
            } catch (LexException ex) {
                return false;
            }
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
