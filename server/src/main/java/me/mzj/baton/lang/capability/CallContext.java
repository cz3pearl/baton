package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 单次能力运行的显式调用上下文：维护本次运行专属的调用栈并记录调用树，无任何全局或静态可变状态。
 */
public final class CallContext {

    private final CapabilityRegistry registry;
    private final Deque<MutableTraceNode> stack = new ArrayDeque<>();
    private final Map<String, JsonNode> attachments = new LinkedHashMap<>();
    private MutableTraceNode root;

    CallContext(CapabilityRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * 调用已注册能力（根调用与下层嵌套调用均经此入口），对输入和输出做深拷贝并记录子节点调用顺序与异常。
     */
    public JsonNode call(String capabilityName, JsonNode input) {
        Objects.requireNonNull(capabilityName, "capabilityName");
        if (stack.isEmpty() && root != null) {
            throw new IllegalStateException("同一个 CallContext 不能发起第二次根调用: " + capabilityName);
        }

        boolean nestedCall = !stack.isEmpty();
        JsonNode inputSnapshot = input == null ? null : input.deepCopy();
        MutableTraceNode current = new MutableTraceNode(capabilityName, inputSnapshot);
        if (!nestedCall) {
            root = current;
        } else {
            stack.peek().children.add(current);
        }

        stack.push(current);
        try {
            RegisteredCapability cap = registry.getRequired(capabilityName);
            JsonNode output = cap.handler().execute(input, this);
            current.output = output == null ? null : output.deepCopy();
            return output;
        } catch (CapabilityInputException ex) {
            current.exception = formatException(ex);
            if (nestedCall) {
                throw new IllegalStateException(
                        "调用下层能力 " + capabilityName + " 时传入的输入不合法：" + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        } catch (RuntimeException ex) {
            current.exception = formatException(ex);
            throw ex;
        } finally {
            stack.pop();
        }
    }

    /**
     * 能力在本次运行中挂上一份附件（深拷贝；同名覆盖），供运行器在结果比对后做进一步核对，如类型库操作前后的状态。
     */
    public void attach(String name, JsonNode value) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        attachments.put(name, value.deepCopy());
    }

    public Map<String, JsonNode> attachments() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(attachments));
    }

    /**
     * 返回本次运行记录的完整调用树不可变快照（即使执行中途抛出异常，已发生的调用链仍完整保留）。
     */
    public CallTraceNode rootTrace() {
        return root == null ? null : root.toImmutable();
    }

    public static String formatException(Throwable ex) {
        return ex.getClass().getSimpleName() + ": " + ex.getMessage();
    }

    private static final class MutableTraceNode {
        private final String capability;
        private final JsonNode input;
        private JsonNode output;
        private String exception;
        private final List<MutableTraceNode> children = new ArrayList<>();

        private MutableTraceNode(String capability, JsonNode input) {
            this.capability = capability;
            this.input = input;
        }

        private CallTraceNode toImmutable() {
            List<CallTraceNode> childNodes = new ArrayList<>(children.size());
            for (MutableTraceNode child : children) {
                childNodes.add(child.toImmutable());
            }
            return new CallTraceNode(capability, input, output, exception, childNodes);
        }
    }
}
