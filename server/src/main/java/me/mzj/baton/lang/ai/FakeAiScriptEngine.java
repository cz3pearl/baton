package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.ai.FakeAiScript.FakeAiAction;
import me.mzj.baton.lang.ai.FakeAiScript.FakeAiMatch;
import me.mzj.baton.lang.ai.FakeAiScript.FakeAiStep;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import java.util.List;
import java.util.Objects;

/**
 * 假 AI 脚本按序剩余槽位扣减消费引擎（实现 {@link AiInvocationBackend}，{@code docs/tests/README.md} 三、8（九）1）：
 * <ul>
 *   <li>当且仅当 {@code ai_cache} 未命中时被调用；</li>
 *   <li>按 {@code steps} 顺序寻找首个 {@code remaining > 0}、{@code callKind} 相同且满足 {@code match}
 *       全部条件（{@code field_name}、{@code is_retry}、{@code input_contains} 匹配未剥离实例标识的紧凑真实输入 JSON 子串）的步骤；</li>
 *   <li>命中后扣减 {@code remaining -= 1} 并返回对应动作响应，无匹配则返回 {@link BackendReply.NoMatch#INSTANCE}。</li>
 * </ul>
 */
public final class FakeAiScriptEngine implements AiInvocationBackend {

    private final List<FakeAiStep> steps;
    private final int[] remaining;

    public FakeAiScriptEngine(FakeAiScript script) {
        Objects.requireNonNull(script, "script");
        this.steps = script.steps();
        this.remaining = new int[this.steps.size()];
        for (int i = 0; i < this.steps.size(); i++) {
            this.remaining[i] = this.steps.get(i).times();
        }
    }

    @Override
    public synchronized BackendReply invoke(AiInvocationContext context) {
        Objects.requireNonNull(context, "context");
        for (int i = 0; i < steps.size(); i++) {
            if (remaining[i] <= 0) {
                continue;
            }
            FakeAiStep step = steps.get(i);
            if (step.callKind() != context.callKind()) {
                continue;
            }
            if (!matches(step.match(), context.canonicalInput(), context.realCompactInputJson())) {
                continue;
            }

            remaining[i]--;
            return switch (step.action()) {
                case FakeAiAction.ThrowError te -> new BackendReply.InvocationFailure(te.message());
                case FakeAiAction.ReplyRaw rr -> new BackendReply.ReplyText(rr.rawText());
                case FakeAiAction.ReplyJson rj ->
                        new BackendReply.ReplyText(CanonicalJsonPrinter.printCompactJsonNode(rj.value()));
            };
        }
        return BackendReply.NoMatch.INSTANCE;
    }

    public synchronized int remainingSlotsAt(int stepIndex) {
        return remaining[stepIndex];
    }

    public synchronized int totalRemainingSlots() {
        int sum = 0;
        for (int r : remaining) {
            sum += r;
        }
        return sum;
    }

    public static boolean matches(FakeAiMatch match, JsonNode realCanonInput, String realCompactJson) {
        if (match == null) {
            return true;
        }
        if (match.fieldName() != null) {
            JsonNode fieldNode = realCanonInput != null && realCanonInput.isObject()
                    ? realCanonInput.get("field")
                    : null;
            JsonNode nameNode = fieldNode != null && fieldNode.isObject()
                    ? fieldNode.get("name")
                    : null;
            String actualName = nameNode != null && nameNode.isTextual() ? nameNode.textValue() : null;
            if (!match.fieldName().equals(actualName)) {
                return false;
            }
        }
        if (match.isRetry() != null) {
            boolean hasPrev = realCanonInput != null
                    && realCanonInput.isObject()
                    && realCanonInput.has("previous_problem");
            if (hasPrev != match.isRetry().booleanValue()) {
                return false;
            }
        }
        if (match.inputContains() != null) {
            if (realCompactJson == null || !realCompactJson.contains(match.inputContains())) {
                return false;
            }
        }
        return true;
    }
}
