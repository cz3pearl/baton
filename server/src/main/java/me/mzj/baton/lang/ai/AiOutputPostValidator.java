package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 第 7/8 层运行单元在连接级 AI 调用中注入的输出后置校验钩子（如 {@code src.locate_quote} 原文引文唯一定位校验）：
 * <ul>
 *   <li>未命中缓存（{@code cache_hit == false}）时在写入 {@code ai_cache} 之前执行；</li>
 *   <li>命中缓存（{@code cache_hit == true}）时在当前实例绑定的素材范围上复核；</li>
 *   <li>核验不通过时抛出 {@link AiException}（错误码为 {@link AiErrorCode#AI_OUTPUT_INVALID}）。</li>
 * </ul>
 */
@FunctionalInterface
public interface AiOutputPostValidator {

    AiOutputPostValidator NOOP = canonicalOutput -> {
    };

    void validate(JsonNode canonicalOutput);
}
