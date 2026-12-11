package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;

/**
 * 调用链树节点的不可变快照：能力名、输入快照、输出快照或异常描述、子节点列表。
 */
public record CallTraceNode(
        String capability,
        JsonNode input,
        JsonNode output,
        String exception,
        List<CallTraceNode> children
) {
    public CallTraceNode {
        Objects.requireNonNull(capability, "capability");
        input = input == null ? null : input.deepCopy();
        output = output == null ? null : output.deepCopy();
        children = children == null ? List.of() : List.copyOf(children);
    }
}
