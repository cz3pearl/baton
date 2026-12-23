package me.mzj.baton.lang.inst;

import java.util.Objects;

/**
 * 步骤 4.2 实例与字段提取结果存储层异常，携带对应的 {@link InstErrorCode}。
 */
public final class InstException extends RuntimeException {

    private final InstErrorCode code;

    public InstException(InstErrorCode code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    public InstException(InstErrorCode code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public InstErrorCode code() {
        return code;
    }
}
