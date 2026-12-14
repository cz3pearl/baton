package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 类型库接口请求体的严格 UTF-8 解码与顶层 JSON 对象/允许键核对：
 * <ul>
 *   <li>拒绝空体、非法 UTF-8、UTF-8 BOM、重复键、NaN/Infinity 与根元素后多余内容（报 {@code FORMAT_STRUCTURE_INVALID}）；</li>
 *   <li>为 {@code abandon_design}、{@code delete_draft}、{@code finalize}、{@code preview}、
 *       {@code deprecate}、{@code delete_version} 六种操作拦截 {@code state} 等多余顶层键（报 {@code FORMAT_KEY_UNKNOWN}），
 *       缺键或值非字符串则保持交由 {@code LibraryInputReader} 与 {@code DesignLibrary} 处理。</li>
 * </ul>
 */
final class TypeLibraryRequestParser {

    private static final JsonFactory STRICT_JSON_FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    static final Set<String> DESIGN_ONLY_KEYS = Set.of("design");
    static final Set<String> DELETE_DRAFT_KEYS = Set.of("design", "identifier");
    static final Set<String> VERSION_NAME_KEYS = Set.of("name");

    private TypeLibraryRequestParser() {
    }

    static String decodeStrictUtf8(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "请求体不能为空");
        }
        if (rawBody.length >= 3
                && (rawBody[0] & 0xFF) == 0xEF
                && (rawBody[1] & 0xFF) == 0xBB
                && (rawBody[2] & 0xFF) == 0xBF) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "不接受带 UTF-8 BOM 的 JSON");
        }
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(rawBody))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "请求体不是合法的 UTF-8 文本",
                    ex
            );
        }
        if (decoded.isEmpty() || decoded.charAt(0) == '\uFEFF') {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "请求体为空或包含 BOM");
        }
        return decoded;
    }

    static void ensureObjectWithAllowedKeys(String jsonText, Set<String> allowedKeys) {
        List<String> topKeys = new ArrayList<>();
        try (JsonParser parser = STRICT_JSON_FACTORY.createParser(jsonText)) {
            JsonToken first = parser.nextToken();
            if (first == null) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "请求体不包含任何 JSON 元素");
            }
            if (first != JsonToken.START_OBJECT) {
                validateStrictNode(parser, first);
                if (parser.nextToken() != null) {
                    throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 根元素之后存在多余内容");
                }
                throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "请求体必须是 JSON 对象");
            }
            while (true) {
                JsonToken fieldToken = parser.nextToken();
                if (fieldToken == null) {
                    throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 对象未正常闭合");
                }
                if (fieldToken == JsonToken.END_OBJECT) {
                    break;
                }
                String fieldName = parser.currentName();
                topKeys.add(fieldName);
                JsonToken valToken = parser.nextToken();
                validateStrictNode(parser, valToken);
            }
            if (parser.nextToken() != null) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 根元素之后存在多余内容");
            }
        } catch (IOException ex) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "请求体不是合法的 JSON: " + ex.getMessage(),
                    ex
            );
        }

        for (String key : topKeys) {
            if (!allowedKeys.contains(key)) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_UNKNOWN, "请求体包含未知字段: " + key);
            }
        }
    }

    private static void validateStrictNode(JsonParser parser, JsonToken token) throws IOException {
        if (token == null) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 结构不完整");
        }
        switch (token) {
            case START_OBJECT -> {
                while (true) {
                    JsonToken ft = parser.nextToken();
                    if (ft == null) {
                        throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 对象未正常闭合");
                    }
                    if (ft == JsonToken.END_OBJECT) {
                        break;
                    }
                    validateStrictNode(parser, parser.nextToken());
                }
            }
            case START_ARRAY -> {
                while (true) {
                    JsonToken et = parser.nextToken();
                    if (et == null) {
                        throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 数组未正常闭合");
                    }
                    if (et == JsonToken.END_ARRAY) {
                        break;
                    }
                    validateStrictNode(parser, et);
                }
            }
            case VALUE_NUMBER_FLOAT -> {
                double d = parser.getDoubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "不接受 NaN 或 Infinity");
                }
            }
            case VALUE_STRING, VALUE_NUMBER_INT, VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> {
                // 合法标量 token（确保数值文本本身合法）
                if (token == JsonToken.VALUE_NUMBER_INT) {
                    parser.getNumberValue();
                } else if (token == JsonToken.VALUE_STRING) {
                    parser.getText();
                }
            }
            default -> throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "非法的 JSON 元素: " + token
            );
        }
    }
}
