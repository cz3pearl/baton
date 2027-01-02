package me.mzj.baton.progress;

import java.util.Objects;

/**
 * 计划阶段里程碑不存在异常（对应 HTTP 404 + MILESTONE_STAGE_NOT_FOUND）。
 */
public final class ProgressMilestoneNotFoundException extends RuntimeException {

    public static final String ERROR_CODE = "MILESTONE_STAGE_NOT_FOUND";

    private final String stageKey;

    public ProgressMilestoneNotFoundException(String stageKey) {
        super("计划阶段不存在：" + Objects.requireNonNull(stageKey, "stageKey"));
        this.stageKey = stageKey;
    }

    public String stageKey() {
        return stageKey;
    }
}
