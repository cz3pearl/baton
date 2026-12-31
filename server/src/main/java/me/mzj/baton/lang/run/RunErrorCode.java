package me.mzj.baton.lang.run;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 第 8 层执行能力（步骤 5.1 骨架能力 {@code run.start_skeleton}、{@code run.resume_skeleton}、{@code run.get_state}，
 * 步骤 5.8 阶段 5 闭环能力 {@code run.execute}、{@code run.resume}，以及步骤 6.2–6.3 人工引导回答能力
 * {@code run.answer_local}、{@code run.mark_missing_temp}、{@code run.answer_with_impact}）共用的错误码枚举与
 * 按能力严格隔离的白名单守卫（{@code docs/tests/README.md} 三、9–10）。
 */
public enum RunErrorCode {
    FORMAT_STRUCTURE_INVALID,
    FORMAT_KEY_UNKNOWN,
    FORMAT_KEY_MISSING,
    FORMAT_VALUE_INVALID,
    EXECUTION_ID_INVALID,
    PROBLEM_ID_INVALID,
    IDENTIFIER_INVALID,
    INSTANCE_POSITION_INVALID,
    DEF_POSITION_INVALID,
    MATERIAL_POSITION_INVALID,
    MATERIAL_CONTENT_EMPTY,
    STEP_SCRIPT_INVALID,
    EXECUTION_NOT_FOUND,
    PLAN_NOT_FOUND,
    EXECUTION_STATE_INVALID,
    ENTRY_PARAMS_UNBOUND,
    ROOT_INSTANCE_NOT_FOUND,
    NO_GUIDANCE_PENDING,
    PROBLEM_NOT_FOUND,
    PROBLEM_NOT_AWAITING_GUIDE,
    FIELD_NOT_DECLARED,
    MISSING_CONFIRMATION_STALE,
    MATERIAL_DOC_NOT_FOUND,
    MATERIAL_RANGE_OUT_OF_BOUNDS,
    STEP_SCRIPT_NO_MATCH,
    STORAGE_CONFLICT,
    FAKE_AI_SCRIPT_INVALID,
    MODEL_INSTANCE_NOT_FOUND,
    MODEL_INSTANCE_DISABLED,
    FAKE_AI_NO_MATCH,
    AI_INVOCATION_FAILED,
    AI_OUTPUT_INVALID;

    public static final String CAP_START_SKELETON = "run.start_skeleton";
    public static final String CAP_RESUME_SKELETON = "run.resume_skeleton";
    public static final String CAP_GET_STATE = "run.get_state";
    public static final String CAP_EXECUTE = "run.execute";
    public static final String CAP_RESUME = "run.resume";
    public static final String CAP_ANSWER_LOCAL = "run.answer_local";
    public static final String CAP_MARK_MISSING_TEMP = "run.mark_missing_temp";
    public static final String CAP_ANSWER_WITH_IMPACT = "run.answer_with_impact";
    public static final String CAP_CONFIRM_MISSING_TEMP = "run.confirm_missing_temp";

    /**
     * 调用期 AI 三类已留痕失败错误码（外层单连接事务须提交已写入的失败 {@code ai_call_log} 及前序合法执行轨迹）。
     */
    public static final Set<RunErrorCode> INVOCATION_AI_ERRORS = Collections.unmodifiableSet(EnumSet.of(
            FAKE_AI_NO_MATCH,
            AI_INVOCATION_FAILED,
            AI_OUTPUT_INVALID
    ));

    /** {@code run.start_skeleton} 允许返回的全部 16 项错误码白名单。 */
    public static final Set<RunErrorCode> START_SKELETON_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            FORMAT_VALUE_INVALID,
            EXECUTION_ID_INVALID,
            MATERIAL_POSITION_INVALID,
            MATERIAL_CONTENT_EMPTY,
            STEP_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ENTRY_PARAMS_UNBOUND,
            MATERIAL_DOC_NOT_FOUND,
            MATERIAL_RANGE_OUT_OF_BOUNDS,
            STEP_SCRIPT_NO_MATCH,
            STORAGE_CONFLICT
    ));

    /** {@code run.resume_skeleton} 允许返回的全部 11 项错误码白名单。 */
    public static final Set<RunErrorCode> RESUME_SKELETON_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            EXECUTION_ID_INVALID,
            STEP_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ROOT_INSTANCE_NOT_FOUND,
            STEP_SCRIPT_NO_MATCH,
            STORAGE_CONFLICT
    ));

    /** {@code run.get_state} 允许返回的全部 5 项错误码白名单。 */
    public static final Set<RunErrorCode> GET_STATE_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            EXECUTION_ID_INVALID,
            EXECUTION_NOT_FOUND
    ));

    /** {@code run.execute} 允许返回的全部 20 项错误码白名单。 */
    public static final Set<RunErrorCode> EXECUTE_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            FORMAT_VALUE_INVALID,
            EXECUTION_ID_INVALID,
            MATERIAL_POSITION_INVALID,
            MATERIAL_CONTENT_EMPTY,
            FAKE_AI_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ENTRY_PARAMS_UNBOUND,
            MATERIAL_DOC_NOT_FOUND,
            MATERIAL_RANGE_OUT_OF_BOUNDS,
            MODEL_INSTANCE_NOT_FOUND,
            MODEL_INSTANCE_DISABLED,
            FAKE_AI_NO_MATCH,
            AI_INVOCATION_FAILED,
            AI_OUTPUT_INVALID,
            STORAGE_CONFLICT
    ));

    /** {@code run.resume} 允许返回的全部 16 项错误码白名单。 */
    public static final Set<RunErrorCode> RESUME_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            FORMAT_VALUE_INVALID,
            EXECUTION_ID_INVALID,
            FAKE_AI_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ROOT_INSTANCE_NOT_FOUND,
            MODEL_INSTANCE_NOT_FOUND,
            MODEL_INSTANCE_DISABLED,
            FAKE_AI_NO_MATCH,
            AI_INVOCATION_FAILED,
            AI_OUTPUT_INVALID,
            STORAGE_CONFLICT
    ));

    /** {@code run.answer_local} 允许返回的全部 23 项错误码白名单。 */
    public static final Set<RunErrorCode> ANSWER_LOCAL_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            EXECUTION_ID_INVALID,
            PROBLEM_ID_INVALID,
            IDENTIFIER_INVALID,
            MATERIAL_CONTENT_EMPTY,
            FORMAT_VALUE_INVALID,
            FAKE_AI_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ROOT_INSTANCE_NOT_FOUND,
            NO_GUIDANCE_PENDING,
            PROBLEM_NOT_FOUND,
            PROBLEM_NOT_AWAITING_GUIDE,
            FIELD_NOT_DECLARED,
            MODEL_INSTANCE_NOT_FOUND,
            MODEL_INSTANCE_DISABLED,
            FAKE_AI_NO_MATCH,
            AI_INVOCATION_FAILED,
            AI_OUTPUT_INVALID,
            STORAGE_CONFLICT
    ));

    /** {@code run.mark_missing_temp} 允许返回的全部 20 项错误码白名单。 */
    public static final Set<RunErrorCode> MARK_MISSING_TEMP_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            EXECUTION_ID_INVALID,
            PROBLEM_ID_INVALID,
            FORMAT_VALUE_INVALID,
            FAKE_AI_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ROOT_INSTANCE_NOT_FOUND,
            NO_GUIDANCE_PENDING,
            PROBLEM_NOT_FOUND,
            PROBLEM_NOT_AWAITING_GUIDE,
            MODEL_INSTANCE_NOT_FOUND,
            MODEL_INSTANCE_DISABLED,
            FAKE_AI_NO_MATCH,
            AI_INVOCATION_FAILED,
            AI_OUTPUT_INVALID,
            STORAGE_CONFLICT
    ));

    /** {@code run.answer_with_impact} 允许返回的全部 23 项错误码白名单（与 {@code run.answer_local} 同构）。 */
    public static final Set<RunErrorCode> ANSWER_WITH_IMPACT_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            EXECUTION_ID_INVALID,
            PROBLEM_ID_INVALID,
            IDENTIFIER_INVALID,
            MATERIAL_CONTENT_EMPTY,
            FORMAT_VALUE_INVALID,
            FAKE_AI_SCRIPT_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ROOT_INSTANCE_NOT_FOUND,
            NO_GUIDANCE_PENDING,
            PROBLEM_NOT_FOUND,
            PROBLEM_NOT_AWAITING_GUIDE,
            FIELD_NOT_DECLARED,
            MODEL_INSTANCE_NOT_FOUND,
            MODEL_INSTANCE_DISABLED,
            FAKE_AI_NO_MATCH,
            AI_INVOCATION_FAILED,
            AI_OUTPUT_INVALID,
            STORAGE_CONFLICT
    ));

    /** {@code run.confirm_missing_temp} 允许返回的全部 12 项错误码白名单。 */
    public static final Set<RunErrorCode> CONFIRM_MISSING_TEMP_ALLOWED = Collections.unmodifiableSet(EnumSet.of(
            FORMAT_STRUCTURE_INVALID,
            FORMAT_KEY_UNKNOWN,
            FORMAT_KEY_MISSING,
            FORMAT_VALUE_INVALID,
            EXECUTION_ID_INVALID,
            INSTANCE_POSITION_INVALID,
            DEF_POSITION_INVALID,
            EXECUTION_NOT_FOUND,
            PLAN_NOT_FOUND,
            EXECUTION_STATE_INVALID,
            ROOT_INSTANCE_NOT_FOUND,
            MISSING_CONFIRMATION_STALE
    ));

    public boolean isInvocationAiError() {
        return INVOCATION_AI_ERRORS.contains(this);
    }

    /**
     * 按白名单返回指定第 8 层能力的允许错误码集合；能力名不在白名单内时一律抛 {@link IllegalStateException}。
     */
    public static Set<RunErrorCode> allowedForCapability(String capabilityName) {
        if (capabilityName == null) {
            throw new IllegalStateException("能力名不能为空");
        }
        return switch (capabilityName) {
            case CAP_START_SKELETON -> START_SKELETON_ALLOWED;
            case CAP_RESUME_SKELETON -> RESUME_SKELETON_ALLOWED;
            case CAP_GET_STATE -> GET_STATE_ALLOWED;
            case CAP_EXECUTE -> EXECUTE_ALLOWED;
            case CAP_RESUME -> RESUME_ALLOWED;
            case CAP_ANSWER_LOCAL -> ANSWER_LOCAL_ALLOWED;
            case CAP_MARK_MISSING_TEMP -> MARK_MISSING_TEMP_ALLOWED;
            case CAP_ANSWER_WITH_IMPACT -> ANSWER_WITH_IMPACT_ALLOWED;
            case CAP_CONFIRM_MISSING_TEMP -> CONFIRM_MISSING_TEMP_ALLOWED;
            default -> throw new IllegalStateException("未列入第 8 层白名单的能力名: " + capabilityName);
        };
    }

    /**
     * 机械白名单校验：确认 {@code code} 属于 {@code capabilityName} 允许返回的错误码集合；
     * 未命中白名单（含 {@code null} 或未识别的能力名）一律抛出 {@link IllegalStateException}，绝不默认透传放行。
     */
    public static RunErrorCode requireAllowed(String capabilityName, RunErrorCode code) {
        Set<RunErrorCode> allowed = allowedForCapability(capabilityName);
        if (code == null || !allowed.contains(code)) {
            throw new IllegalStateException(
                    "错误码 " + code + " 未列入能力 " + capabilityName + " 的白名单集合"
            );
        }
        return code;
    }
}
