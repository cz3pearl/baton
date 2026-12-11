package me.mzj.baton.lang.model;

import java.util.Objects;

/**
 * 定义模型格式校验或类型目录查找失败时抛出的异常。
 */
public final class ModelFormatException extends RuntimeException {

    private final ModelErrorCode code;

    public ModelFormatException(ModelErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public ModelFormatException(ModelErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public ModelErrorCode code() {
        return code;
    }
}
