package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 单笔 AI 调用请求规格记录（可选字段缺省时传 {@code null}）。
 */
public record AiCallSpec(
        String callKind,
        String modelInstance,
        String promptVersion,
        String executionId,
        String instancePosition,
        JsonNode input
) {
}
