package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 统一的能力运行函数签名。能力调用下层能力必须经由显式传入的 {@link CallContext}。
 */
@FunctionalInterface
public interface CapabilityHandler {

    JsonNode execute(JsonNode input, CallContext ctx);
}
