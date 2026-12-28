package me.mzj.baton.lang.run;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 步骤 5.1 第 8 层执行器骨架三个能力（{@code run.start_skeleton}、{@code run.resume_skeleton}、{@code run.get_state}）
 * 共用的 17 个错误码枚举与按能力严格隔离的白名单守卫（{@code docs/tests/README.md} 三、9（六））。
 */
public enum RunErrorCode {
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
    ROOT_INSTANCE_NOT_FOUND,
    MATERIAL_DOC_NOT_FOUND,
    MATERIAL_RANGE_OUT_OF_BOUNDS,
    STEP_SCRIPT_NO_MATCH,
    STORAGE_CONFLICT;

    public static final String CAP_START_SKELETON = "run.start_skeleton";
    public static final String CAP_RESUME_SKELETON = "run.resume_skeleton";
    public static final String CAP_GET_STATE = "run.get_state";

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

    /**
     * 按白名单返回指定第 8 层骨架能力的允许错误码集合；能力名不在白名单内时一律抛 {@link IllegalStateException}。
     */
    public static Set<RunErrorCode> allowedForCapability(String capabilityName) {
        if (capabilityName == null) {
            throw new IllegalStateException("能力名不能为空");
        }
        return switch (capabilityName) {
            case CAP_START_SKELETON -> START_SKELETON_ALLOWED;
            case CAP_RESUME_SKELETON -> RESUME_SKELETON_ALLOWED;
            case CAP_GET_STATE -> GET_STATE_ALLOWED;
            default -> throw new IllegalStateException("未列入第 8 层骨架白名单的能力名: " + capabilityName);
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
