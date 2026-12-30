package me.mzj.baton.lang.unit;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * 阶段 5 第 7 层（{@code unit.*} 运行单元）错误码定义及能力级白名单守卫
 *（步骤 5.2 实现 {@code unit.value_field}，步骤 5.3 实现 {@code unit.composite_field}，
 * 步骤 5.4 实现 {@code unit.list_field} 与 {@code unit.ref_field}，
 * 步骤 5.5 实现 {@code unit.type_check}，步骤 5.6 实现 {@code unit.regenerate}，
 * 步骤 5.7 实现 {@code unit.render}，步骤 5.8 实现 {@code unit.reconstruct}）。
 */
public enum UnitErrorCode {
    FORMAT_STRUCTURE_INVALID,
    FORMAT_KEY_UNKNOWN,
    FORMAT_KEY_MISSING,
    FORMAT_VALUE_INVALID,
    EXECUTION_ID_INVALID,
    INSTANCE_ID_INVALID,
    PROBLEM_ID_INVALID,
    IDENTIFIER_INVALID,
    MATERIAL_POSITION_INVALID,
    PARAM_BINDING_INVALID,
    FAKE_AI_SCRIPT_INVALID,
    EXECUTION_NOT_FOUND,
    EXECUTION_STATE_INVALID,
    ROOT_INSTANCE_NOT_FOUND,
    NO_GUIDANCE_PENDING,
    INSTANCE_NOT_FOUND,
    INSTANCE_IMMUTABLE,
    INSTANCE_ALREADY_VOIDED,
    PROBLEM_NOT_FOUND,
    PROBLEM_NOT_AWAITING_GUIDE,
    FIELD_NOT_DECLARED,
    MATERIAL_DOC_NOT_FOUND,
    FIELD_KIND_MISMATCH,
    FIELD_NOT_PENDING,
    DEPENDENCY_NOT_READY,
    CHECK_NOT_DECLARED,
    INSTANCE_MATERIAL_EMPTY,
    MODEL_INSTANCE_NOT_FOUND,
    MODEL_INSTANCE_DISABLED,
    FAKE_AI_NO_MATCH,
    AI_INVOCATION_FAILED,
    AI_OUTPUT_INVALID,
    STORAGE_CONFLICT;

    public static final String CAP_VALUE_FIELD = "unit.value_field";
    public static final String CAP_COMPOSITE_FIELD = "unit.composite_field";
    public static final String CAP_LIST_FIELD = "unit.list_field";
    public static final String CAP_REF_FIELD = "unit.ref_field";
    public static final String CAP_TYPE_CHECK = "unit.type_check";
    public static final String CAP_REGENERATE = "unit.regenerate";
    public static final String CAP_RENDER = "unit.render";
    public static final String CAP_RECONSTRUCT = "unit.reconstruct";
    public static final String CAP_LOOKUP = "unit.lookup";
    public static final String CAP_GUIDE_QUESTION = "unit.guide_question";
    public static final String CAP_IMPACT_SCOPE = "unit.impact_scope";

    /**
     * 调用期 AI 三类已留痕失败错误码（外层单连接事务须提交已写入的失败 {@code ai_call_log} 及前序轮次留痕）。
     */
    public static final Set<UnitErrorCode> INVOCATION_AI_ERRORS = Collections.unmodifiableSet(
            EnumSet.of(
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID
            )
    );

    private static final Set<UnitErrorCode> VALUE_FIELD_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    IDENTIFIER_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    FIELD_NOT_DECLARED,
                    FIELD_KIND_MISMATCH,
                    FIELD_NOT_PENDING,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> COMPOSITE_FIELD_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    IDENTIFIER_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    FIELD_NOT_DECLARED,
                    FIELD_KIND_MISMATCH,
                    FIELD_NOT_PENDING,
                    DEPENDENCY_NOT_READY,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> LIST_FIELD_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    IDENTIFIER_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    FIELD_NOT_DECLARED,
                    FIELD_KIND_MISMATCH,
                    FIELD_NOT_PENDING,
                    DEPENDENCY_NOT_READY,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> REF_FIELD_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    IDENTIFIER_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    FIELD_NOT_DECLARED,
                    FIELD_KIND_MISMATCH,
                    FIELD_NOT_PENDING,
                    DEPENDENCY_NOT_READY,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> TYPE_CHECK_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    CHECK_NOT_DECLARED,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> REGENERATE_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    PROBLEM_ID_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_ALREADY_VOIDED,
                    PROBLEM_NOT_FOUND,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> RENDER_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    INSTANCE_ID_INVALID,
                    INSTANCE_NOT_FOUND
            )
    );

    private static final Set<UnitErrorCode> RECONSTRUCT_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> LOOKUP_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    FORMAT_VALUE_INVALID,
                    INSTANCE_ID_INVALID,
                    IDENTIFIER_INVALID,
                    PARAM_BINDING_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    FIELD_NOT_DECLARED,
                    FIELD_KIND_MISMATCH,
                    FIELD_NOT_PENDING,
                    DEPENDENCY_NOT_READY,
                    INSTANCE_MATERIAL_EMPTY,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> GUIDE_QUESTION_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    EXECUTION_ID_INVALID,
                    PARAM_BINDING_INVALID,
                    FORMAT_VALUE_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    EXECUTION_NOT_FOUND,
                    EXECUTION_STATE_INVALID,
                    ROOT_INSTANCE_NOT_FOUND,
                    NO_GUIDANCE_PENDING,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    private static final Set<UnitErrorCode> IMPACT_SCOPE_ALLOWED = Collections.unmodifiableSet(
            EnumSet.of(
                    FORMAT_STRUCTURE_INVALID,
                    FORMAT_KEY_UNKNOWN,
                    FORMAT_KEY_MISSING,
                    INSTANCE_ID_INVALID,
                    PROBLEM_ID_INVALID,
                    IDENTIFIER_INVALID,
                    MATERIAL_POSITION_INVALID,
                    FORMAT_VALUE_INVALID,
                    FAKE_AI_SCRIPT_INVALID,
                    INSTANCE_NOT_FOUND,
                    INSTANCE_IMMUTABLE,
                    PROBLEM_NOT_FOUND,
                    PROBLEM_NOT_AWAITING_GUIDE,
                    FIELD_NOT_DECLARED,
                    MATERIAL_DOC_NOT_FOUND,
                    MODEL_INSTANCE_NOT_FOUND,
                    MODEL_INSTANCE_DISABLED,
                    FAKE_AI_NO_MATCH,
                    AI_INVOCATION_FAILED,
                    AI_OUTPUT_INVALID,
                    STORAGE_CONFLICT
            )
    );

    public boolean isInvocationAiError() {
        return INVOCATION_AI_ERRORS.contains(this);
    }

    public static Set<UnitErrorCode> allowedForCapability(String capability) {
        Objects.requireNonNull(capability, "capability");
        if (CAP_VALUE_FIELD.equals(capability)) {
            return VALUE_FIELD_ALLOWED;
        }
        if (CAP_COMPOSITE_FIELD.equals(capability)) {
            return COMPOSITE_FIELD_ALLOWED;
        }
        if (CAP_LIST_FIELD.equals(capability)) {
            return LIST_FIELD_ALLOWED;
        }
        if (CAP_REF_FIELD.equals(capability)) {
            return REF_FIELD_ALLOWED;
        }
        if (CAP_TYPE_CHECK.equals(capability)) {
            return TYPE_CHECK_ALLOWED;
        }
        if (CAP_REGENERATE.equals(capability)) {
            return REGENERATE_ALLOWED;
        }
        if (CAP_RENDER.equals(capability)) {
            return RENDER_ALLOWED;
        }
        if (CAP_RECONSTRUCT.equals(capability)) {
            return RECONSTRUCT_ALLOWED;
        }
        if (CAP_LOOKUP.equals(capability)) {
            return LOOKUP_ALLOWED;
        }
        if (CAP_GUIDE_QUESTION.equals(capability)) {
            return GUIDE_QUESTION_ALLOWED;
        }
        if (CAP_IMPACT_SCOPE.equals(capability)) {
            return IMPACT_SCOPE_ALLOWED;
        }
        throw new IllegalArgumentException("未知的第 7 层运行单元能力: " + capability);
    }

    public static UnitErrorCode requireAllowed(String capability, UnitErrorCode code) {
        Objects.requireNonNull(capability, "capability");
        if (code == null || !allowedForCapability(capability).contains(code)) {
            throw new IllegalStateException(
                    "能力 " + capability + " 产生了不在允许白名单内的错误码: " + code
            );
        }
        return code;
    }
}
