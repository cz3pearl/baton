package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import me.mzj.baton.lang.lex.LexChars;

import java.util.Map;
import java.util.Objects;

/**
 * 严格 JSON 文本解析与内存 JSON 树合法性校验器：
 * <ul>
 *   <li>开启 {@link StreamReadFeature#STRICT_DUPLICATE_DETECTION}、{@link JsonParser.Feature#STRICT_DUPLICATE_DETECTION}
 *       与 {@link DeserializationFeature#FAIL_ON_TRAILING_TOKENS}；</li>
 *   <li>统一使用 {@code readValue(text, JsonNode.class)} 并显式拒绝 {@code null}、空串、纯空白串、BOM（{@code U+FEFF}）、
 *       {@code MissingNode}、同一对象内重复键、尾随多余 token 以及 {@code NaN}/{@code Infinity} 等非标准常数。</li>
 * </ul>
 */
public final class StrictJsonParser {

    private static final ObjectMapper STRICT_MAPPER = JsonMapper.builder(
            JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build()
    )
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private StrictJsonParser() {
    }

    public static JsonNode parseStrict(String text) {
        return parse(text, AiErrorCode.FORMAT_STRUCTURE_INVALID);
    }

    public static JsonNode parse(String text, AiErrorCode errorCode) {
        Objects.requireNonNull(errorCode, "errorCode");
        if (text == null || text.isEmpty() || !LexChars.hasNonWhiteSpace(text)) {
            throw new AiException(errorCode, "JSON 文本不能为空或纯空白");
        }
        if (text.charAt(0) == '\uFEFF') {
            throw new AiException(errorCode, "JSON 文本不允许包含 UTF-8 BOM");
        }
        final JsonNode node;
        try {
            node = STRICT_MAPPER.readValue(text, JsonNode.class);
        } catch (JsonProcessingException ex) {
            throw new AiException(errorCode, "严格 JSON 解析失败: " + ex.getOriginalMessage(), ex);
        }
        if (node == null || node.isMissingNode()) {
            throw new AiException(errorCode, "JSON 解析结果为空或缺失根节点");
        }
        ensureStandardJsonValue(node, errorCode);
        return node;
    }

    /**
     * 校验内存中的 {@link JsonNode} 为合法标准 JSON 值树（不含 {@code MissingNode}、{@code POJO}、二进制节点或 {@code NaN}/{@code Infinity}）。
     */
    public static void ensureStandardJsonValue(JsonNode node, AiErrorCode errorCode) {
        Objects.requireNonNull(errorCode, "errorCode");
        if (node == null || node.isMissingNode() || node.isPojo() || node.isBinary()) {
            throw new AiException(errorCode, "包含非标准 JSON 节点类型");
        }
        if (node.isNull() || node.isBoolean() || node.isTextual()) {
            return;
        }
        if (node.isNumber()) {
            if ((node.isDouble() && (Double.isNaN(node.doubleValue()) || Double.isInfinite(node.doubleValue())))
                    || (node.isFloat() && (Float.isNaN(node.floatValue()) || Float.isInfinite(node.floatValue())))) {
                throw new AiException(errorCode, "JSON 数值不允许为 NaN 或 Infinity");
            }
            return;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                ensureStandardJsonValue(item, errorCode);
            }
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                if (entry.getKey() == null) {
                    throw new AiException(errorCode, "JSON 对象键名不能为 null");
                }
                ensureStandardJsonValue(entry.getValue(), errorCode);
            }
            return;
        }
        throw new AiException(errorCode, "不支持的 JSON 节点类型: " + node.getNodeType());
    }
}
