package me.mzj.baton.lang.syntax;

import java.util.Objects;

/**
 * 句法解析或转换异常，携带规范测试约定的 {@link SyntaxErrorCode}。
 */
public final class SyntaxException extends RuntimeException {

    private final SyntaxErrorCode code;

    public SyntaxException(SyntaxErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public SyntaxException(SyntaxErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public SyntaxErrorCode code() {
        return code;
    }
}
