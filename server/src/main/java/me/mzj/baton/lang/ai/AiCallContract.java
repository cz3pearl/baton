package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 单个 AI 调用种类的固定输入与固定 JSON 输出契约接口（规范第六部分原则 1–3、6，计划 4.5 与第九节）。
 */
public interface AiCallContract {

    /**
     * 契约对应的规范 AI 调用种类。
     */
    AiCallKind kind();

    /**
     * 该调用种类的默认提示词模板版本（如 {@code "v1"}）。
     */
    String defaultPromptVersion();

    /**
     * 校验固定输入并按规范固定键序重排返回；不合要求抛出 {@link AiErrorCode#FORMAT_VALUE_INVALID}。
     */
    JsonNode validateAndCanonicalizeInput(JsonNode rawInput);

    /**
     * 严格解析并白名单校验模型原始回复文本，按规范固定键序重排返回；不合格抛出 {@link AiErrorCode#AI_OUTPUT_INVALID}。
     */
    JsonNode validateAndCanonicalizeOutput(String rawReplyText);

    /**
     * 严格解析并白名单校验模型原始回复文本（支持依赖规范化输入的跨输入输出契约校验），按规范固定键序重排返回；
     * 不合格抛出 {@link AiErrorCode#AI_OUTPUT_INVALID}。
     */
    default JsonNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        return validateAndCanonicalizeOutput(rawReplyText);
    }

    /**
     * 复制规范化固定输入，并剥离其中位置路径内的实例标识（将 {@code [<id>]} 抹为 {@code [*]}）以用于缓存指纹计算。
     */
    JsonNode stripInstanceIdsForFingerprint(JsonNode canonicalInput);

    /**
     * 跨执行命中 {@code ai_cache} 时，按当次真实规范化输入对缓存输出执行实例标识重绑定
     * （{@code ai_cache} 原缓存记录保持只读不改；无需重绑定的调用种类直接原样返回 {@code cachedOutput}）。
     */
    default JsonNode rebindCachedOutput(JsonNode cachedOutput, JsonNode realCanonicalInput) {
        return cachedOutput;
    }
}
