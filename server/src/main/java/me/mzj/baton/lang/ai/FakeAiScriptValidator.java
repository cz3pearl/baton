package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.ai.FakeAiScript.FakeAiAction;
import me.mzj.baton.lang.ai.FakeAiScript.FakeAiMatch;
import me.mzj.baton.lang.ai.FakeAiScript.FakeAiStep;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.LexChars;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 假 AI 脚本格式 {@code baton-fake-ai/1} 的第 0–2 层白名单校验与规范化器（支撑 {@code ai.validate_script} 及调用内嵌 {@code fake_ai}）。
 */
public final class FakeAiScriptValidator {

    private static final Set<String> SCRIPT_TOP_KEYS = Set.of("format", "steps");

    private static final Set<String> STEP_ALLOWED_KEYS = Set.of(
            "call_kind",
            "match",
            "times",
            "reply_json",
            "reply_raw",
            "throw_error"
    );

    private static final List<String> ACTION_KEYS = List.of(
            "reply_json",
            "reply_raw",
            "throw_error"
    );

    private static final Set<String> MATCH_ALLOWED_KEYS = Set.of(
            "field_name",
            "is_retry",
            "input_contains"
    );

    private FakeAiScriptValidator() {
    }

    /**
     * 校验无状态能力 {@code ai.validate_script} 的完整外层请求对象（支持 {@code script} 对象或 {@code text} 严格 JSON 原文）。
     */
    public static FakeAiScript validateCapabilityInput(JsonNode input) {
        // 第 0 层：顶层非对象
        if (input == null || !input.isObject()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "顶层输入必须是 JSON 对象");
        }
        // 第 1 层：空对象、空容器/null 值、未知键（含误传 state）、互斥必填键
        if (input.isEmpty()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "顶层输入不能为空对象");
        }
        for (Map.Entry<String, JsonNode> entry : input.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "顶层属性值不能为 null、空对象或空数组: " + entry.getKey());
            }
        }
        for (Iterator<String> it = input.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!"script".equals(key) && !"text".equals(key)) {
                throw err(AiErrorCode.FORMAT_KEY_UNKNOWN, "含未声明的顶层键: " + key);
            }
        }
        boolean hasScript = input.has("script");
        boolean hasText = input.has("text");
        if (!hasScript && !hasText) {
            throw err(AiErrorCode.FORMAT_KEY_MISSING, "必须提供 script 或 text 之一");
        }
        if (hasScript && hasText) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "不能同时提供互斥键 script 与 text");
        }

        // 第 2 层
        if (hasText) {
            JsonNode textNode = input.get("text");
            if (!textNode.isTextual()) {
                throw err(AiErrorCode.FORMAT_VALUE_INVALID, "text 必须是 JSON 字符串");
            }
            JsonNode parsed = StrictJsonParser.parse(textNode.textValue(), AiErrorCode.FORMAT_STRUCTURE_INVALID);
            return validate(parsed);
        }
        return validate(input.get("script"));
    }

    /**
     * 从严格 JSON 原文解析并校验 {@code baton-fake-ai/1} 脚本。
     */
    public static FakeAiScript validateText(String scriptJsonText) {
        JsonNode parsed = StrictJsonParser.parse(scriptJsonText, AiErrorCode.FORMAT_STRUCTURE_INVALID);
        return validate(parsed);
    }

    /**
     * 按规范化逐级检查顺序校验 {@code baton-fake-ai/1} 脚本对象：
     * 显式放行 {@code "steps": []} 以及自身非 {@code null} 的 {@code reply_json}（含其自身或内部嵌套的 {@code {}}、{@code []}、{@code null}）。
     */
    public static FakeAiScript validate(JsonNode scriptObj) {
        if (scriptObj == null || !scriptObj.isObject() || scriptObj.isEmpty()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "假 AI 脚本必须是非空 JSON 对象");
        }
        for (Map.Entry<String, JsonNode> entry : scriptObj.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null || val.isNull() || (val.isObject() && val.isEmpty())) {
                throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "脚本顶层属性值不能为 null 或空对象: " + key);
            }
            if (!"steps".equals(key) && val.isArray() && val.isEmpty()) {
                throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "脚本顶层属性不允许为空数组: " + key);
            }
        }
        for (Iterator<String> it = scriptObj.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!SCRIPT_TOP_KEYS.contains(key)) {
                throw err(AiErrorCode.FORMAT_KEY_UNKNOWN, "脚本顶层含未知键: " + key);
            }
        }
        if (!scriptObj.has("format") || !scriptObj.has("steps")) {
            throw err(AiErrorCode.FORMAT_KEY_MISSING, "脚本顶层缺少必填键 format 或 steps");
        }

        JsonNode fmtNode = scriptObj.get("format");
        if (!fmtNode.isTextual()) {
            throw err(AiErrorCode.FORMAT_VALUE_INVALID, "脚本 format 必须是字符串");
        }
        if (!FakeAiScript.FORMAT_VERSION.equals(fmtNode.textValue())) {
            throw err(AiErrorCode.FORMAT_UNSUPPORTED, "不支持的假 AI 脚本格式版本: " + fmtNode.textValue());
        }

        JsonNode stepsNode = scriptObj.get("steps");
        if (!stepsNode.isArray()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "脚本 steps 必须是数组");
        }

        List<FakeAiStep> canonSteps = new ArrayList<>(stepsNode.size());
        int totalSlots = 0;

        for (int i = 0; i < stepsNode.size(); i++) {
            FakeAiStep canonStep = validateStep(stepsNode.get(i), i);
            canonSteps.add(canonStep);
            totalSlots += canonStep.times();
        }

        return new FakeAiScript(
                FakeAiScript.FORMAT_VERSION,
                canonSteps.size(),
                totalSlots,
                canonSteps
        );
    }

    private static FakeAiStep validateStep(JsonNode step, int index) {
        if (step == null || !step.isObject() || step.isEmpty()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "steps[" + index + "] 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> entry : step.properties()) {
            String sk = entry.getKey();
            JsonNode sv = entry.getValue();
            if (sv == null || sv.isNull()) {
                throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "steps[" + index + "]." + sk + " 不能为 null");
            }
            if (!"reply_json".equals(sk)
                    && ((sv.isObject() && sv.isEmpty()) || (sv.isArray() && sv.isEmpty()))) {
                throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "steps[" + index + "]." + sk + " 不能是空对象或空数组");
            }
        }
        if (step.has("match") && !step.get("match").isObject()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "steps[" + index + "].match 必须是对象");
        }
        for (Iterator<String> it = step.fieldNames(); it.hasNext(); ) {
            String sk = it.next();
            if (!STEP_ALLOWED_KEYS.contains(sk)) {
                throw err(AiErrorCode.FORMAT_KEY_UNKNOWN, "steps[" + index + "] 含未知键: " + sk);
            }
        }
        if (!step.has("call_kind")) {
            throw err(AiErrorCode.FORMAT_KEY_MISSING, "steps[" + index + "] 缺少必填键 call_kind");
        }

        String presentActionKey = null;
        int actionCount = 0;
        for (String ak : ACTION_KEYS) {
            if (step.has(ak)) {
                presentActionKey = ak;
                actionCount++;
            }
        }
        if (actionCount != 1) {
            throw err(
                    AiErrorCode.FORMAT_STRUCTURE_INVALID,
                    "steps[" + index + "] 响应动作 reply_json / reply_raw / throw_error 必须严格三选一"
            );
        }

        JsonNode ckNode = step.get("call_kind");
        if (!ckNode.isTextual()) {
            throw err(AiErrorCode.FORMAT_VALUE_INVALID, "steps[" + index + "].call_kind 必须是字符串");
        }
        AiCallKind callKind = AiCallKind.tryFromLabel(ckNode.textValue())
                .orElseThrow(() -> err(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "steps[" + index + "].call_kind 不属于规范 17 种调用之一: " + ckNode.textValue()
                ));

        FakeAiMatch canonMatch = null;
        if (step.has("match")) {
            canonMatch = validateMatch(step.get("match"), index);
        }

        int timesVal = 1;
        if (step.has("times")) {
            JsonNode tv = step.get("times");
            if (!tv.isNumber()
                    || !tv.isIntegralNumber()
                    || tv.isFloatingPointNumber()
                    || !tv.canConvertToInt()) {
                throw err(AiErrorCode.FORMAT_VALUE_INVALID, "steps[" + index + "].times 必须是整数");
            }
            timesVal = tv.intValue();
            if (timesVal < 1 || timesVal > FakeAiScript.MAX_STEP_TIMES) {
                throw err(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "steps[" + index + "].times 必须在 1.." + FakeAiScript.MAX_STEP_TIMES + " 之间: " + timesVal
                );
            }
        }

        FakeAiAction action;
        if ("reply_json".equals(presentActionKey)) {
            JsonNode rj = step.get("reply_json");
            StrictJsonParser.ensureStandardJsonValue(rj, AiErrorCode.FORMAT_VALUE_INVALID);
            action = new FakeAiAction.ReplyJson(rj);
        } else if ("reply_raw".equals(presentActionKey)) {
            JsonNode rr = step.get("reply_raw");
            if (!rr.isTextual() || rr.textValue().isEmpty()) {
                throw err(AiErrorCode.FORMAT_VALUE_INVALID, "steps[" + index + "].reply_raw 必须是长度 >= 1 的字符串");
            }
            action = new FakeAiAction.ReplyRaw(rr.textValue());
        } else {
            JsonNode te = step.get("throw_error");
            if (!te.isTextual() || !InstRuntimeService.isPlainTextValid(te.textValue(), false)) {
                throw err(AiErrorCode.FORMAT_VALUE_INVALID, "steps[" + index + "].throw_error 必须是合法普通文本");
            }
            action = new FakeAiAction.ThrowError(te.textValue());
        }

        return new FakeAiStep(callKind, canonMatch, timesVal, action);
    }

    private static FakeAiMatch validateMatch(JsonNode mRaw, int stepIndex) {
        if (mRaw == null || !mRaw.isObject() || mRaw.isEmpty()) {
            throw err(AiErrorCode.FORMAT_STRUCTURE_INVALID, "steps[" + stepIndex + "].match 必须是非空对象");
        }
        for (Map.Entry<String, JsonNode> entry : mRaw.properties()) {
            JsonNode mv = entry.getValue();
            if (mv == null
                    || mv.isNull()
                    || (mv.isObject() && mv.isEmpty())
                    || (mv.isArray() && mv.isEmpty())) {
                throw err(
                        AiErrorCode.FORMAT_STRUCTURE_INVALID,
                        "steps[" + stepIndex + "].match." + entry.getKey() + " 不能为 null、空对象或空数组"
                );
            }
        }
        for (Iterator<String> it = mRaw.fieldNames(); it.hasNext(); ) {
            String mk = it.next();
            if (!MATCH_ALLOWED_KEYS.contains(mk)) {
                throw err(AiErrorCode.FORMAT_KEY_UNKNOWN, "steps[" + stepIndex + "].match 含未知键: " + mk);
            }
        }

        String fieldName = null;
        if (mRaw.has("field_name")) {
            JsonNode fn = mRaw.get("field_name");
            if (!fn.isTextual() || !InstRuntimeService.isPlainTextValid(fn.textValue(), false)) {
                throw err(AiErrorCode.FORMAT_VALUE_INVALID, "steps[" + stepIndex + "].match.field_name 必须是合法普通文本");
            }
            fieldName = fn.textValue();
        }

        Boolean isRetry = null;
        if (mRaw.has("is_retry")) {
            JsonNode ir = mRaw.get("is_retry");
            if (!ir.isBoolean()) {
                throw err(AiErrorCode.FORMAT_VALUE_INVALID, "steps[" + stepIndex + "].match.is_retry 必须是布尔值");
            }
            isRetry = ir.booleanValue();
        }

        String inputContains = null;
        if (mRaw.has("input_contains")) {
            JsonNode ic = mRaw.get("input_contains");
            if (!ic.isTextual()
                    || ic.textValue().isEmpty()
                    || LexChars.hasControlChar(ic.textValue())) {
                throw err(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "steps[" + stepIndex + "].match.input_contains 必须是长度 >= 1 且无控制字符的字符串"
                );
            }
            inputContains = ic.textValue();
        }

        return new FakeAiMatch(fieldName, isRetry, inputContains);
    }

    private static AiException err(AiErrorCode code, String message) {
        return new AiException(code, message);
    }
}
