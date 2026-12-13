package me.mzj.baton.lang.library.state;

/**
 * 用例或手动试验给的前置状态本身不合规（不是被测操作的错误码，对应参考实现的“用例写法错误”）。
 */
public final class StateRejectedException extends RuntimeException {

    public StateRejectedException(String message) {
        super(message);
    }

    public StateRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
