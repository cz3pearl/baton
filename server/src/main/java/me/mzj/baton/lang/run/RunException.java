package me.mzj.baton.lang.run;

import java.util.Objects;

/**
 * 第 8 层执行器骨架运行异常，携带严格归属 {@link RunErrorCode} 的错误码。
 */
public final class RunException extends RuntimeException {

    private final RunErrorCode code;

    public RunException(RunErrorCode code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    public RunException(RunErrorCode code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public RunErrorCode code() {
        return code;
    }

    public RunErrorCode errorCode() {
        return code;
    }
}
