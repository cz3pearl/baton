package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DynamicIdentityTypeRef;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * AI 调用缓存的去实例标识位置归一化与 {@code SHA-256} 64 位小写十六进制指纹计算器（规范第六部分原则 6，计划 4.5 与第九节）。
 */
public final class AiCacheFingerprints {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    /**
     * 匹配位置字符串中形如 {@code [r01]}、{@code [k7f2]} 的方括号实例标识（规范一、1 实例标识词法 {@code [a-z][a-z0-9]*}）。
     */
    private static final Pattern BRACKET_INSTANCE_ID_PATTERN = Pattern.compile("\\[[a-z][a-z0-9]*\\]");

    private AiCacheFingerprints() {
    }

    /**
     * 仅当整串 {@code val} 满足 {@link InstancePosition#parse(String)}，或以 {@code "dyn/"} 开头且
     * {@link DefPosition#parse(String)} 解析出的目标类型为 {@link DynamicIdentityTypeRef} 时，
     * 将其中所有 {@code [<id>]} 替换为 {@code [*]}；普通业务文本与静态 {@code def/...} 位置原字保留。
     */
    public static String stripIdsIfPositionString(String val) {
        if (val == null || val.isEmpty()) {
            return val;
        }
        boolean isPosition = false;
        try {
            InstancePosition.parse(val);
            isPosition = true;
        } catch (LexException | IllegalArgumentException ignored) {
            if (val.startsWith("dyn/")) {
                try {
                    DefPosition dp = DefPosition.parse(val);
                    isPosition = dp.type() instanceof DynamicIdentityTypeRef;
                } catch (LexException ignoredDyn) {
                    isPosition = false;
                }
            }
        }
        if (!isPosition) {
            return val;
        }
        return BRACKET_INSTANCE_ID_PATTERN.matcher(val).replaceAll("[*]");
    }

    /**
     * 深拷贝已按固定键序规范化的 {@code "抽取"} 输入，仅对 {@code params[*].value}、{@code prior_fields[*].value}、
     * {@code previous_problem.position} 与 {@code previous_problem.found_at} 执行位置去实例标识归一化。
     */
    public static ObjectNode stripExtractInputInstanceIds(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        stripNamedValueArray(copied.get("params"));
        stripNamedValueArray(copied.get("prior_fields"));
        JsonNode ppNode = copied.get("previous_problem");
        if (ppNode != null && ppNode.isObject()) {
            ObjectNode pp = (ObjectNode) ppNode;
            JsonNode pos = pp.get("position");
            if (pos != null && pos.isTextual()) {
                pp.put("position", stripIdsIfPositionString(pos.textValue()));
            }
            JsonNode foundAt = pp.get("found_at");
            if (foundAt != null && foundAt.isTextual()) {
                pp.put("found_at", stripIdsIfPositionString(foundAt.textValue()));
            }
        }
        return copied;
    }

    /**
     * 计算固定键序 {@code {"call_kind", "prompt_version", "model_instance", "input"}} 紧凑 UTF-8 JSON 的
     * 64 位小写十六进制 {@code SHA-256} 指纹。
     */
    public static String computeFingerprint(
            AiCallKind callKind,
            String promptVersion,
            String modelInstance,
            JsonNode strippedCanonicalInput
    ) {
        Objects.requireNonNull(callKind, "callKind");
        return computeFingerprint(callKind.label(), promptVersion, modelInstance, strippedCanonicalInput);
    }

    public static String computeFingerprint(
            String callKindLabel,
            String promptVersion,
            String modelInstance,
            JsonNode strippedCanonicalInput
    ) {
        Objects.requireNonNull(callKindLabel, "callKindLabel");
        Objects.requireNonNull(promptVersion, "promptVersion");
        Objects.requireNonNull(modelInstance, "modelInstance");
        Objects.requireNonNull(strippedCanonicalInput, "strippedCanonicalInput");

        ObjectNode payload = NF.objectNode();
        payload.put("call_kind", callKindLabel);
        payload.put("prompt_version", promptVersion);
        payload.put("model_instance", modelInstance);
        payload.set("input", strippedCanonicalInput);

        byte[] rawBytes = CanonicalJsonPrinter.printCompactJsonNode(payload).getBytes(StandardCharsets.UTF_8);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(rawBytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 MessageDigest 实现", ex);
        }
    }

    private static void stripNamedValueArray(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return;
        }
        for (JsonNode item : arrayNode) {
            if (item != null && item.isObject()) {
                ObjectNode obj = (ObjectNode) item;
                JsonNode val = obj.get("value");
                if (val != null) {
                    obj.set("value", stripNamedValueField(val));
                }
            }
        }
    }

    private static JsonNode stripNamedValueField(JsonNode val) {
        if (val.isTextual()) {
            return NF.textNode(stripIdsIfPositionString(val.textValue()));
        }
        if (val.isArray()) {
            ArrayNode out = NF.arrayNode(val.size());
            for (JsonNode el : val) {
                if (el != null && el.isTextual()) {
                    out.add(stripIdsIfPositionString(el.textValue()));
                } else {
                    out.add(el == null ? NF.nullNode() : el.deepCopy());
                }
            }
            return out;
        }
        return val.deepCopy();
    }
}
