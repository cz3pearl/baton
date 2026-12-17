package me.mzj.baton.lang.link;

/**
 * {@code baton-plan/1} 执行计划快照结构、规范键序或跨节自洽校验失败异常。
 */
public final class PlanValidationException extends RuntimeException {

    public PlanValidationException(String message) {
        super(message);
    }

    public PlanValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
