package me.mzj.baton.lang.src;

import java.util.Objects;

/**
 * 素材运行层受控业务异常（携带 {@link SrcErrorCode}）。
 */
public final class SrcException extends RuntimeException {

    private final SrcErrorCode code;

    public SrcException(SrcErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public SrcException(SrcErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public SrcErrorCode code() {
        return code;
    }
}
