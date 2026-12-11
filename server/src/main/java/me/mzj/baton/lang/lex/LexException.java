package me.mzj.baton.lang.lex;

import java.util.Objects;

/**
 * 词法解析异常，携带规范约定的错误码与诊断信息。
 */
public final class LexException extends RuntimeException {

    private final LexErrorCode code;

    public LexException(LexErrorCode code, String detail) {
        super(Objects.requireNonNull(code, "code") + (detail == null || detail.isEmpty() ? "" : ": " + detail));
        this.code = code;
    }

    public LexErrorCode code() {
        return code;
    }
}
