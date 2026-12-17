package me.mzj.baton.lang.link;

import java.util.Objects;

/**
 * 链接与单环节执行记录操作异常。
 */
public final class LinkException extends RuntimeException {

    private final LinkErrorCode code;

    public LinkException(LinkErrorCode code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    public LinkException(LinkErrorCode code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public LinkErrorCode code() {
        return code;
    }
}
