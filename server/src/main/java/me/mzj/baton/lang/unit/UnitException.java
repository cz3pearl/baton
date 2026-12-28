package me.mzj.baton.lang.unit;

import java.util.Objects;

/**
 * 阶段 5 第 7 层运行单元业务受控异常：
 * <ul>
 *   <li>{@code invocationAiAborted == true}：表示调用期三类 AI 错误（{@code FAKE_AI_NO_MATCH}、
 *       {@code AI_INVOCATION_FAILED}、{@code AI_OUTPUT_INVALID}）已在同一连接写入失败日志，外层事务必须提交留痕；</li>
 *   <li>{@code invocationAiAborted == false}：表示第 0–3 层前置报错或 {@code STORAGE_CONFLICT}，外层事务必须整单原子回滚。</li>
 * </ul>
 */
public final class UnitException extends RuntimeException {

    private final UnitErrorCode errorCode;
    private final boolean invocationAiAborted;

    private UnitException(
            UnitErrorCode errorCode,
            boolean invocationAiAborted,
            String message,
            Throwable cause
    ) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        if (invocationAiAborted && !errorCode.isInvocationAiError()) {
            throw new IllegalArgumentException("仅调用期 AI 三类错误允许标记 invocationAiAborted: " + errorCode);
        }
        this.invocationAiAborted = invocationAiAborted;
    }

    public static UnitException precheck(UnitErrorCode errorCode, String message) {
        return new UnitException(errorCode, false, message, null);
    }

    public static UnitException precheck(UnitErrorCode errorCode, String message, Throwable cause) {
        return new UnitException(errorCode, false, message, cause);
    }

    public static UnitException invocationAiAbort(UnitErrorCode errorCode, String message) {
        return new UnitException(errorCode, true, message, null);
    }

    public static UnitException invocationAiAbort(UnitErrorCode errorCode, String message, Throwable cause) {
        return new UnitException(errorCode, true, message, cause);
    }

    public UnitErrorCode errorCode() {
        return errorCode;
    }

    public boolean isInvocationAiAborted() {
        return invocationAiAborted;
    }
}
