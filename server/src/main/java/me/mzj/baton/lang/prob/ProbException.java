package me.mzj.baton.lang.prob;

import java.util.Objects;

/**
 * 步骤 4.4 问题表配置与问题记录层受控异常，携带对应的 {@link ProbErrorCode}。
 */
public final class ProbException extends RuntimeException {

    private final ProbErrorCode code;

    public ProbException(ProbErrorCode code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    public ProbException(ProbErrorCode code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public ProbErrorCode code() {
        return code;
    }
}
