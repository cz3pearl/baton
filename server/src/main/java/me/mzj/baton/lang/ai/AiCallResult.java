package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Objects;

/**
 * 单笔 AI 调用成功返回结果记录（固定键序 {@code ["call_kind", "model_instance", "prompt_version", "fingerprint", "cache_hit", "output"]}）。
 */
public record AiCallResult(
        String callKind,
        String modelInstance,
        String promptVersion,
        String fingerprint,
        boolean cacheHit,
        JsonNode output
) {
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public AiCallResult {
        Objects.requireNonNull(callKind, "callKind");
        Objects.requireNonNull(modelInstance, "modelInstance");
        Objects.requireNonNull(promptVersion, "promptVersion");
        Objects.requireNonNull(fingerprint, "fingerprint");
        Objects.requireNonNull(output, "output");
        output = output.deepCopy();
    }

    public ObjectNode toJson() {
        ObjectNode out = NF.objectNode();
        out.put("call_kind", callKind);
        out.put("model_instance", modelInstance);
        out.put("prompt_version", promptVersion);
        out.put("fingerprint", fingerprint);
        out.put("cache_hit", cacheHit);
        out.set("output", output.deepCopy());
        return out;
    }
}
