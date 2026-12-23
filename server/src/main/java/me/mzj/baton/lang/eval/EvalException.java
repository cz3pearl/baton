package me.mzj.baton.lang.eval;

import java.util.Objects;

/**
 * 表达式求值期受控运行异常，携带精确对应的 {@link EvalErrorCode}。
 */
public final class EvalException extends RuntimeException {

    private final EvalErrorCode code;

    public EvalException(EvalErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public EvalException(EvalErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public EvalErrorCode code() {
        return code;
    }
}
