package me.mzj.baton.lang.ai;

import java.util.Objects;

/**
 * 步骤 4.5 AI 调用框架受控运行时异常。
 */
public final class AiException extends RuntimeException {

    private final AiErrorCode code;

    public AiException(AiErrorCode code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    public AiException(AiErrorCode code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public AiErrorCode code() {
        return code;
    }
}
