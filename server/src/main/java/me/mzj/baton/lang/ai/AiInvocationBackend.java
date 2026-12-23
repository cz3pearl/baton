package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * 可插拔 AI 模型调用后端函数式接口（计划 4.5 与第九节）：
 * <ul>
 *   <li>{@link FakeAiScriptEngine} 作为确定性假 AI 脚本后端实现本接口；</li>
 *   <li>阶段 5–7 只需注入真实模型后端适配器即可直接复用契约校验、去实例标识缓存与五分支留痕逻辑。</li>
 * </ul>
 */
@FunctionalInterface
public interface AiInvocationBackend {

    BackendReply invoke(AiInvocationContext context);

    record AiInvocationContext(
            AiCallKind callKind,
            String modelInstance,
            String providerType,
            String modelId,
            String promptVersion,
            String executionId,
            String instancePosition,
            JsonNode canonicalInput,
            String realCompactInputJson,
            String fingerprint,
            String promptText
    ) {
        public AiInvocationContext {
            Objects.requireNonNull(callKind, "callKind");
            Objects.requireNonNull(modelInstance, "modelInstance");
            Objects.requireNonNull(providerType, "providerType");
            Objects.requireNonNull(modelId, "modelId");
            Objects.requireNonNull(promptVersion, "promptVersion");
            Objects.requireNonNull(canonicalInput, "canonicalInput");
            Objects.requireNonNull(realCompactInputJson, "realCompactInputJson");
            Objects.requireNonNull(fingerprint, "fingerprint");
            Objects.requireNonNull(promptText, "promptText");
        }
    }

    sealed interface BackendReply
            permits BackendReply.ReplyText,
                    BackendReply.InvocationFailure,
                    BackendReply.NoMatch {

        record ReplyText(String rawText) implements BackendReply {
            public ReplyText {
                Objects.requireNonNull(rawText, "rawText");
            }
        }

        record InvocationFailure(String errorMessage) implements BackendReply {
            public InvocationFailure {
                Objects.requireNonNull(errorMessage, "errorMessage");
            }
        }

        record NoMatch() implements BackendReply {
            public static final NoMatch INSTANCE = new NoMatch();
        }
    }
}
