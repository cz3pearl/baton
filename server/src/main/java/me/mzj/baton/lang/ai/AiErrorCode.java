package me.mzj.baton.lang.ai;

/**
 * 步骤 4.5 AI 调用框架能力（{@code ai.validate_script}、{@code ai.call}、{@code ai.call_sequence}）
 * 使用的全部 15 个错误码枚举（{@code docs/tests/README.md} 三、8（三））。
 */
public enum AiErrorCode {
    FORMAT_UNSUPPORTED,
    FORMAT_STRUCTURE_INVALID,
    FORMAT_KEY_UNKNOWN,
    FORMAT_KEY_MISSING,
    FORMAT_VALUE_INVALID,
    EXECUTION_ID_INVALID,
    INSTANCE_POSITION_INVALID,
    AI_CALL_KIND_UNSUPPORTED,
    FAKE_AI_SCRIPT_INVALID,
    EXECUTION_NOT_FOUND,
    MODEL_INSTANCE_NOT_FOUND,
    MODEL_INSTANCE_DISABLED,
    FAKE_AI_NO_MATCH,
    AI_INVOCATION_FAILED,
    AI_OUTPUT_INVALID;

    /**
     * 判断是否为已进入第 3 层调用期并产生 {@code ai_call_log} 失败留痕的三类调用期错误。
     */
    public boolean isInvocationPhaseError() {
        return this == FAKE_AI_NO_MATCH
                || this == AI_INVOCATION_FAILED
                || this == AI_OUTPUT_INVALID;
    }
}
