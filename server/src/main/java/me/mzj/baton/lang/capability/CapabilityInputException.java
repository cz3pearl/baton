package me.mzj.baton.lang.capability;

/**
 * 传入能力的请求外层输入本身不合协议时抛出（例如文本能力收到非字符串节点，
 * 或 lex.literal 的 JSON 缺少 kind/text、kind 写了未知种类）。
 * 手动试验据此与能力返回的业务错误码（{"error": "..."}）分开展示。
 */
public final class CapabilityInputException extends IllegalArgumentException {

    public CapabilityInputException(String message) {
        super(message);
    }

    public CapabilityInputException(String message, Throwable cause) {
        super(message, cause);
    }
}
