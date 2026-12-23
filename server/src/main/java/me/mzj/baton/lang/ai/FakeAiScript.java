package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Objects;

/**
 * 假 AI 脚本格式 {@code baton-fake-ai/1} 的不可变内存模型（{@code docs/tests/README.md} 三、8（九）1）。
 */
public record FakeAiScript(
        String format,
        int stepCount,
        int totalSlots,
        List<FakeAiStep> steps
) {
    public static final String FORMAT_VERSION = "baton-fake-ai/1";
    public static final int MAX_STEP_TIMES = 1000;

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public FakeAiScript {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(steps, "steps");
        steps = List.copyOf(steps);
        if (stepCount != steps.size()) {
            throw new IllegalArgumentException("stepCount 与 steps.size() 不一致");
        }
        if (totalSlots < 0) {
            throw new IllegalArgumentException("totalSlots 不能为负数");
        }
    }

    /**
     * 按 {@code ai.validate_script} 规范固定键序 {@code ["format", "step_count", "total_slots", "steps"]} 输出 JSON。
     */
    public ObjectNode toCanonicalJson() {
        ObjectNode root = NF.objectNode();
        root.put("format", format);
        root.put("step_count", stepCount);
        root.put("total_slots", totalSlots);
        ArrayNode stepsArr = NF.arrayNode(steps.size());
        for (FakeAiStep step : steps) {
            stepsArr.add(step.toCanonicalJson());
        }
        root.set("steps", stepsArr);
        return root;
    }

    public record FakeAiStep(
            AiCallKind callKind,
            FakeAiMatch match,
            int times,
            FakeAiAction action
    ) {
        public FakeAiStep {
            Objects.requireNonNull(callKind, "callKind");
            Objects.requireNonNull(action, "action");
            if (times < 1 || times > MAX_STEP_TIMES) {
                throw new IllegalArgumentException("times 必须在 1.." + MAX_STEP_TIMES + " 范围内: " + times);
            }
        }

        /**
         * 单步规范化固定键序：{@code ["call_kind", "match"?, "times", "reply_json"? | "reply_raw"? | "throw_error"?]}。
         */
        public ObjectNode toCanonicalJson() {
            ObjectNode out = NF.objectNode();
            out.put("call_kind", callKind.label());
            if (match != null) {
                out.set("match", match.toCanonicalJson());
            }
            out.put("times", times);
            switch (action) {
                case FakeAiAction.ReplyJson rj -> out.set("reply_json", rj.value().deepCopy());
                case FakeAiAction.ReplyRaw rr -> out.put("reply_raw", rr.rawText());
                case FakeAiAction.ThrowError te -> out.put("throw_error", te.message());
            }
            return out;
        }
    }

    public record FakeAiMatch(
            String fieldName,
            Boolean isRetry,
            String inputContains
    ) {
        public FakeAiMatch {
            if (fieldName == null && isRetry == null && inputContains == null) {
                throw new IllegalArgumentException("FakeAiMatch 至少包含一个匹配条件");
            }
        }

        /**
         * 匹配条件固定键序：{@code ["field_name"?, "is_retry"?, "input_contains"?]}。
         */
        public ObjectNode toCanonicalJson() {
            ObjectNode out = NF.objectNode();
            if (fieldName != null) {
                out.put("field_name", fieldName);
            }
            if (isRetry != null) {
                out.put("is_retry", isRetry);
            }
            if (inputContains != null) {
                out.put("input_contains", inputContains);
            }
            return out;
        }
    }

    public sealed interface FakeAiAction
            permits FakeAiAction.ReplyJson,
                    FakeAiAction.ReplyRaw,
                    FakeAiAction.ThrowError {

        record ReplyJson(JsonNode value) implements FakeAiAction {
            public ReplyJson {
                Objects.requireNonNull(value, "value");
                if (value.isNull() || value.isMissingNode()) {
                    throw new IllegalArgumentException("reply_json 自身不能为 null");
                }
                value = value.deepCopy();
            }
        }

        record ReplyRaw(String rawText) implements FakeAiAction {
            public ReplyRaw {
                Objects.requireNonNull(rawText, "rawText");
                if (rawText.isEmpty()) {
                    throw new IllegalArgumentException("reply_raw 不能为空字符串");
                }
            }
        }

        record ThrowError(String message) implements FakeAiAction {
            public ThrowError {
                Objects.requireNonNull(message, "message");
            }
        }
    }
}
