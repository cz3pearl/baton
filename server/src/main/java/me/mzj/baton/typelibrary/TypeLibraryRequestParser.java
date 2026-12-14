package me.mzj.baton.typelibrary;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageReader.RawArray;
import me.mzj.baton.lang.model.TypePackageReader.RawBoolean;
import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import me.mzj.baton.lang.model.TypePackageReader.RawNull;
import me.mzj.baton.lang.model.TypePackageReader.RawNumber;
import me.mzj.baton.lang.model.TypePackageReader.RawObject;
import me.mzj.baton.lang.model.TypePackageReader.RawString;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 类型库接口请求体的严格 UTF-8 解码、顶层键核对，以及接口层核验/防覆盖字段解析：
 * <ul>
 *   <li>拒绝空体、非法 UTF-8、UTF-8 BOM、重复键与根元素后多余内容（报 {@code FORMAT_STRUCTURE_INVALID}）；</li>
 *   <li>拦截 {@code state} 等多余顶层键（报 {@code FORMAT_KEY_UNKNOWN}）；</li>
 *   <li>解析计划 2.9a 的保存前核验请求（{@code POST /drafts/verify}）以及三项破坏性操作的确认依据字段
 *       （{@code PUT /drafts} 的 {@code expected_text}、{@code POST /drafts/delete} 的 {@code expected_text}、
 *       {@code POST /designs/abandon} 的 {@code expected_drafts}），不修改 {@code lang.*}。</li>
 * </ul>
 */
final class TypeLibraryRequestParser {

    static final String VERIFY_MODE_CREATE = "create";
    static final String VERIFY_MODE_SAVE = "save";

    private static final JsonFactory STRICT_JSON_FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    static final Set<String> DESIGN_ONLY_KEYS = Set.of("design");
    static final Set<String> ABANDON_DESIGN_KEYS = Set.of("design", "expected_drafts");
    static final Set<String> DELETE_DRAFT_KEYS = Set.of("design", "identifier", "expected_text");
    static final Set<String> SAVE_DRAFT_KEYS = Set.of("design", "entry", "expected_text");
    static final Set<String> VERIFY_DRAFT_KEYS = Set.of("mode", "design", "identifier", "entry");
    static final Set<String> VERSION_NAME_KEYS = Set.of("name");

    record AbandonDesignRequest(String design, List<String> expectedDrafts) {
    }

    record DeleteDraftRequest(String design, StaticTypeRef identifier, String expectedText) {
    }

    record SaveDraftRequest(String design, CompositeTypeDef entry, String expectedText) {
    }

    record VerifyDraftRequest(String mode, String design, StaticTypeRef identifier, CompositeTypeDef entry) {
    }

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
                parser.skipChildren();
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
                if (fieldToken != JsonToken.FIELD_NAME) {
                    throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 对象缺少字段名");
                }
                topKeys.add(parser.currentName());
                JsonToken valToken = parser.nextToken();
                if (valToken == null) {
                    throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "JSON 对象字段缺少值");
                }
                parser.skipChildren();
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

    static AbandonDesignRequest readAbandonDesignRequest(byte[] rawBody) {
        String json = decodeStrictUtf8(rawBody);
        ensureObjectWithAllowedKeys(json, ABANDON_DESIGN_KEYS);
        if (!containsTopLevelKey(json, "expected_drafts")) {
            // 未携带 expected_drafts 时完全委托 LibraryInputReader（不解析 design 里的极端数字字面量）
            LibraryInputReader.AbandonDesign base = parseAbandonWithoutExpectedDrafts(json);
            return new AbandonDesignRequest(base.design(), null);
        }
        RawObject obj = requireObject(TypePackageReader.parseStrictJson(json));
        List<String> expectedDrafts = parseExpectedDraftsValue(obj.get("expected_drafts"));
        String design = obj.get("design") instanceof RawString s ? s.value() : null;
        return new AbandonDesignRequest(design, expectedDrafts);
    }

    static DeleteDraftRequest readDeleteDraftRequest(byte[] rawBody) {
        String json = decodeStrictUtf8(rawBody);
        ensureObjectWithAllowedKeys(json, DELETE_DRAFT_KEYS);
        RawObject obj = requireObject(TypePackageReader.parseStrictJson(json));
        if (obj.has("expected_text") && obj.get("expected_text") instanceof RawNull) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "expected_text 不能为 null");
        }
        RawObject stripped = copyWithoutKey(obj, "expected_text");
        LibraryInputReader.DeleteDraft base = LibraryInputReader.readDeleteDraft(rawJsonToExactText(stripped));
        String expectedText = obj.has("expected_text") ? parseNonBlankExpectedText(obj.get("expected_text")) : null;
        return new DeleteDraftRequest(base.design(), base.identifier(), expectedText);
    }

    static SaveDraftRequest readSaveDraftRequest(byte[] rawBody) {
        String json = decodeStrictUtf8(rawBody);
        RawObject obj = validateNonEmptyObjectNoEmptyContainers(
                TypePackageReader.parseStrictJson(json),
                Map.of("entry", true)
        );
        for (String key : obj.fields().keySet()) {
            if (!SAVE_DRAFT_KEYS.contains(key)) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_UNKNOWN, "请求体包含未知字段: " + key);
            }
        }
        if (!obj.has("design")) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_MISSING, "缺少必填键: design");
        }
        if (!obj.has("entry")) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_MISSING, "缺少必填键: entry");
        }
        if (!(obj.get("design") instanceof RawString designStr)) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_VALUE_INVALID, "design 必须是字符串");
        }
        String expectedText = obj.has("expected_text") ? parseNonBlankExpectedText(obj.get("expected_text")) : null;
        CompositeTypeDef entry = LibraryInputReader.readDraftEntry(rawJsonToExactText(obj.get("entry")));
        return new SaveDraftRequest(designStr.value(), entry, expectedText);
    }

    static VerifyDraftRequest readVerifyDraftRequest(byte[] rawBody) {
        String json = decodeStrictUtf8(rawBody);
        RawObject obj = validateNonEmptyObjectNoEmptyContainers(
                TypePackageReader.parseStrictJson(json),
                Map.of("entry", true)
        );
        for (String key : obj.fields().keySet()) {
            if (!VERIFY_DRAFT_KEYS.contains(key)) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_UNKNOWN, "请求体包含未知字段: " + key);
            }
        }
        if (!obj.has("mode")) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_MISSING, "缺少必填键: mode");
        }
        if (!obj.has("design")) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_MISSING, "缺少必填键: design");
        }
        if (!(obj.get("mode") instanceof RawString modeStr)
                || (!VERIFY_MODE_CREATE.equals(modeStr.value()) && !VERIFY_MODE_SAVE.equals(modeStr.value()))) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_VALUE_INVALID, "mode 只允许为 create 或 save");
        }
        String mode = modeStr.value();
        if (VERIFY_MODE_CREATE.equals(mode)) {
            if (obj.has("identifier") == obj.has("entry")) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                        "create 模式下 identifier 与 entry 必须且只能写一个"
                );
            }
            RawObject createObj = copyWithoutKey(obj, "mode");
            LibraryInputReader.CreateDraft parsed = LibraryInputReader.readCreateDraft(rawJsonToExactText(createObj));
            return new VerifyDraftRequest(mode, parsed.design(), parsed.identifier(), parsed.entry());
        }
        if (obj.has("identifier") || !obj.has("entry")) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "save 模式下必须提供 entry 且不能提供 identifier"
            );
        }
        RawObject saveObj = copyWithoutKey(obj, "mode");
        LibraryInputReader.SaveDraft parsed = LibraryInputReader.readSaveDraft(rawJsonToExactText(saveObj));
        return new VerifyDraftRequest(mode, parsed.design(), null, parsed.entry());
    }

    // ==================== 内部辅助 ====================

    private static boolean containsTopLevelKey(String jsonText, String targetKey) {
        try (JsonParser parser = STRICT_JSON_FACTORY.createParser(jsonText)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return false;
            }
            while (true) {
                JsonToken tok = parser.nextToken();
                if (tok == null || tok == JsonToken.END_OBJECT) {
                    return false;
                }
                if (tok == JsonToken.FIELD_NAME && targetKey.equals(parser.currentName())) {
                    return true;
                }
                parser.nextToken();
                parser.skipChildren();
            }
        } catch (IOException ex) {
            return false;
        }
    }

    private static LibraryInputReader.AbandonDesign parseAbandonWithoutExpectedDrafts(String jsonText) {
        return LibraryInputReader.readAbandonDesign(jsonText);
    }

    private static RawObject requireObject(RawJsonValue root) {
        if (!(root instanceof RawObject obj)) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "请求体必须是 JSON 对象");
        }
        return obj;
    }

    private static RawObject validateNonEmptyObjectNoEmptyContainers(
            RawJsonValue root,
            Map<String, Boolean> objectTypedKeys
    ) {
        if (!(root instanceof RawObject obj) || obj.fields().isEmpty()) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "期望非空 JSON 对象");
        }
        for (RawJsonValue val : obj.fields().values()) {
            if (val instanceof RawNull) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "对象属性值不能为 null");
            }
            if (val instanceof RawArray arr && arr.elements().isEmpty()) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "对象属性值不能是空数组");
            }
            if (val instanceof RawObject sub && sub.fields().isEmpty()) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "对象属性值不能是空对象");
            }
        }
        for (String objKey : objectTypedKeys.keySet()) {
            RawJsonValue val = obj.get(objKey);
            if (val != null && !(val instanceof RawObject)) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                        "键 " + objKey + " 的值必须是 JSON 对象"
                );
            }
        }
        return obj;
    }

    private static String parseNonBlankExpectedText(RawJsonValue node) {
        if (node instanceof RawNull) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, "expected_text 不能为 null");
        }
        if (!(node instanceof RawString s) || !LexChars.hasNonWhiteSpace(s.value())) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_VALUE_INVALID,
                    "expected_text 必须是非空白字符串"
            );
        }
        return s.value();
    }

    private static List<String> parseExpectedDraftsValue(RawJsonValue node) {
        if (node instanceof RawNull || !(node instanceof RawArray arr)) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "expected_drafts 必须是 JSON 数组（不能为 null）"
            );
        }
        List<String> result = new ArrayList<>(arr.elements().size());
        Set<String> seen = new HashSet<>(arr.elements().size());
        for (RawJsonValue elem : arr.elements()) {
            if (elem instanceof RawNull) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                        "expected_drafts 数组元素不能为 null"
                );
            }
            if (!(elem instanceof RawString s) || !LexChars.hasNonWhiteSpace(s.value())) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_VALUE_INVALID,
                        "expected_drafts 数组元素必须是非空白字符串"
                );
            }
            TypeRef ref;
            try {
                ref = TypeRef.parse(s.value());
            } catch (LexException ex) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_VALUE_INVALID,
                        "expected_drafts 包含非法的类型全名: " + s.value(),
                        ex
                );
            }
            if (!(ref instanceof StaticTypeRef st) || st.version() != null) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_VALUE_INVALID,
                        "expected_drafts 元素必须是不带版本号的静态类型全名: " + s.value()
                );
            }
            if (!seen.add(st.name())) {
                throw new ModelFormatException(
                        ModelErrorCode.FORMAT_VALUE_INVALID,
                        "expected_drafts 包含重复的类型全名: " + st.name()
                );
            }
            result.add(st.name());
        }
        return List.copyOf(result);
    }

    private static RawObject copyWithoutKey(RawObject src, String excludedKey) {
        LinkedHashMap<String, RawJsonValue> copy = new LinkedHashMap<>();
        for (Map.Entry<String, RawJsonValue> e : src.fields().entrySet()) {
            if (!excludedKey.equals(e.getKey())) {
                copy.put(e.getKey(), e.getValue());
            }
        }
        return new RawObject(copy);
    }

    private static String rawJsonToExactText(RawJsonValue value) {
        StringBuilder sb = new StringBuilder(256);
        appendRawJson(sb, value);
        return sb.toString();
    }

    private static void appendRawJson(StringBuilder sb, RawJsonValue value) {
        switch (value) {
            case RawNull ignored -> sb.append("null");
            case RawBoolean b -> sb.append(b.value() ? "true" : "false");
            case RawNumber n -> sb.append(n.rawText());
            case RawString s -> CanonicalJsonPrinter.appendEscapedString(sb, s.value());
            case RawArray arr -> {
                sb.append('[');
                List<RawJsonValue> elems = arr.elements();
                for (int i = 0; i < elems.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    appendRawJson(sb, elems.get(i));
                }
                sb.append(']');
            }
            case RawObject obj -> {
                sb.append('{');
                int i = 0;
                for (Map.Entry<String, RawJsonValue> e : obj.fields().entrySet()) {
                    if (i++ > 0) {
                        sb.append(',');
                    }
                    CanonicalJsonPrinter.appendEscapedString(sb, e.getKey());
                    sb.append(':');
                    appendRawJson(sb, e.getValue());
                }
                sb.append('}');
            }
        }
    }
}
