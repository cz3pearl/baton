package me.mzj.baton.typelibrary;

import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * 类型库接口层业务异常：携带规范错误码、HTTP 状态码（400 / 404 / 409）与中文说明，
 * 由全局异常处理器统一输出为 {@code {"error": 错误码, "message": 中文说明}}。
 */
public final class TypeLibraryApiException extends RuntimeException {

    private final String errorCode;
    private final HttpStatus status;

    public TypeLibraryApiException(String errorCode, HttpStatus status, String message, Throwable cause) {
        super(requireNonBlank(message, "message"), cause);
        this.errorCode = requireNonBlank(errorCode, "errorCode");
        this.status = Objects.requireNonNull(status, "status");
    }

    public TypeLibraryApiException(String errorCode, HttpStatus status, String message) {
        this(errorCode, status, message, null);
    }

    public String errorCode() {
        return errorCode;
    }

    public HttpStatus status() {
        return status;
    }

    private static String requireNonBlank(String val, String field) {
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        return val;
    }
}
