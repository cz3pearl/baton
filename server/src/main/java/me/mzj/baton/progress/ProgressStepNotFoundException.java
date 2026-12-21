package me.mzj.baton.progress;

import java.util.Objects;

/**
 * 计划步骤不存在异常（对应 HTTP 404 + STEP_NOT_FOUND）。
 */
public final class ProgressStepNotFoundException extends RuntimeException {

    public static final String ERROR_CODE = "STEP_NOT_FOUND";

    private final String stepId;

    public ProgressStepNotFoundException(String stepId) {
        super("计划步骤不存在：" + Objects.requireNonNull(stepId, "stepId"));
        this.stepId = stepId;
    }

    public String stepId() {
        return stepId;
    }
}
