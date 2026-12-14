package me.mzj.baton.lang.model;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;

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
 * 交换格式 baton-types/2 读入器：
 * <ul>
 *   <li>UTF-8 严格解码，带 BOM（U+FEFF）按不合法 JSON 处理；</li>
 *   <li>严格 JSON（拒绝重复键、NaN/Infinity、根元素后多余内容），统一报 {@code FORMAT_STRUCTURE_INVALID}；</li>
 *   <li>严格按 docs/tests/README.md 第三节第 3 小节的四步顺序检查每个对象。</li>
 * </ul>
 */
public final class TypePackageReader {

    private static final JsonFactory STRICT_JSON_FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    enum ContainerKind {
        OBJECT,
        ARRAY
    }

    record ObjectSpec(
            List<String> requiredKeys,
            Set<String> optionalKeys,
            Set<String> conditionalKeys,
            Map<String, ContainerKind> containerKinds
    ) {
        boolean isAllowedKey(String key) {
            return requiredKeys.contains(key)
                    || optionalKeys.contains(key)
                    || conditionalKeys.contains(key);
        }
    }

    private static final ObjectSpec ENVELOPE_SPEC = new ObjectSpec(
            List.of("format", "language_version", "package", "types"),
            Set.of(),
            Set.of("design", "value_types"),
            Map.of(
                    "design", ContainerKind.OBJECT,
                    "value_types", ContainerKind.ARRAY,
                    "types", ContainerKind.ARRAY
            )
    );

    private static final ObjectSpec DESIGN_SPEC = new ObjectSpec(
            List.of("name"),
            Set.of("description"),
            Set.of(),
            Map.of()
    );

    private static final ObjectSpec VALUE_TYPE_SPEC = new ObjectSpec(
            List.of("identifier", "name"),
            Set.of("description"),
            Set.of(),
            Map.of()
    );

    private static final ObjectSpec TYPE_ENTRY_SPEC = new ObjectSpec(
            List.of("identifier", "name", "sentence", "fields"),
            Set.of("description", "params", "type_checks"),
            Set.of(),
            Map.of(
                    "params", ContainerKind.ARRAY,
                    "fields", ContainerKind.ARRAY,
                    "type_checks", ContainerKind.ARRAY
            )
    );

    private static final ObjectSpec PARAM_SPEC = new ObjectSpec(
            List.of("identifier", "name", "quantity", "type"),
            Set.of(),
            Set.of(),
            Map.of()
    );

    private static final ObjectSpec FIELD_SPEC = new ObjectSpec(
            List.of("identifier", "name", "quantity"),
            Set.of("arguments", "description", "field_checks"),
            Set.of("list_spec", "type", "ref_target"),
            Map.of(
                    "list_spec", ContainerKind.OBJECT,
                    "arguments", ContainerKind.ARRAY,
                    "field_checks", ContainerKind.ARRAY
            )
    );

    private static final ObjectSpec LIST_SPEC = new ObjectSpec(
            List.of("min_items"),
            Set.of("max_items"),
            Set.of(),
            Map.of()
    );

    private static final ObjectSpec ARGUMENT_SPEC = new ObjectSpec(
            List.of("param", "value"),
            Set.of(),
            Set.of(),
            Map.of()
    );

    private static final ObjectSpec CHECK_SPEC = new ObjectSpec(
            List.of("scope", "form", "content"),
            Set.of(),
            Set.of(),
            Map.of()
    );

    private TypePackageReader() {
    }

    public static TypePackage read(byte[] utf8Bytes) {
        if (utf8Bytes == null) {
            throw structureInvalid("输入字节数组为空");
        }
        if (utf8Bytes.length >= 3
                && (utf8Bytes[0] & 0xFF) == 0xEF
                && (utf8Bytes[1] & 0xFF) == 0xBB
                && (utf8Bytes[2] & 0xFF) == 0xBF) {
            throw structureInvalid("不接受带 UTF-8 BOM 的 JSON");
        }
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8Bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "原文不是合法的 UTF-8 文本",
                    ex
            );
        }
        return read(decoded);
    }

    public static TypePackage read(String jsonText) {
        if (jsonText == null || jsonText.isEmpty() || jsonText.charAt(0) == '\uFEFF') {
            throw structureInvalid("原文为空或包含 BOM");
        }
        RawJsonValue root = parseStrictJson(jsonText);
        return readPackage(root);
    }

    static TypePackage readPackage(RawJsonValue rootNode) {
        // 第 1、2 步：外层结构与无条件键
        RawObject pkg = validateSteps1And2(rootNode, ENVELOPE_SPEC);

        // 第 3 步：决定条件键的取值（format、language_version、package），再查条件键（design、value_types）
        RawJsonValue fmtNode = pkg.get("format");
        if (!(fmtNode instanceof RawString fmtStr) || !TypePackage.FORMAT.equals(fmtStr.value())) {
            throw new ModelFormatException(ModelErrorCode.FORMAT_UNSUPPORTED, "不支持的 format");
        }
        LanguageVersion languageVersion = parseLanguageVersion(pkg.get("language_version"));
        PackageKind packageKind = requirePackageKind(pkg.get("package"));
        boolean isBuiltin = (packageKind == PackageKind.BUILTIN);

        if (pkg.has("design") == isBuiltin || pkg.has("value_types") != isBuiltin) {
            throw structureInvalid("条件键 design / value_types 与 package 种类不匹配");
        }

        // 第 4 步：按规范键序进入下层对象，全部条目查完后最后查全名重复
        DesignInfo designInfo = null;
        List<ValueTypeEntry> valueTypes = List.of();
        List<String> allTypeNames = new ArrayList<>();

        if (isBuiltin) {
            RawArray vtArr = (RawArray) pkg.get("value_types");
            List<ValueTypeEntry> parsedValueTypes = new ArrayList<>(vtArr.elements().size());
            for (RawJsonValue elem : vtArr.elements()) {
                ValueTypeEntry vt = readValueTypeEntry(elem);
                parsedValueTypes.add(vt);
                allTypeNames.add(vt.identifier().format());
            }
            valueTypes = List.copyOf(parsedValueTypes);
        } else {
            designInfo = readDesignInfo(pkg.get("design"));
        }

        RawArray typesArr = (RawArray) pkg.get("types");
        List<CompositeTypeDef> parsedTypes = new ArrayList<>(typesArr.elements().size());
        for (RawJsonValue elem : typesArr.elements()) {
            CompositeTypeDef typeDef = readCompositeTypeEntry(elem, isBuiltin, false);
            parsedTypes.add(typeDef);
            allTypeNames.add(typeDef.identifier().format());
        }

        Set<String> uniqueNames = new HashSet<>(allTypeNames.size());
        for (String fullName : allTypeNames) {
            if (!uniqueNames.add(fullName)) {
                throw valueInvalid("同一个包里类型全名重复: " + fullName);
            }
        }

        return new TypePackage(languageVersion, packageKind, designInfo, valueTypes, parsedTypes);
    }

    private static DesignInfo readDesignInfo(RawJsonValue node) {
        RawObject obj = validateSteps1And2(node, DESIGN_SPEC);
        String name = requirePureText(obj.get("name"));
        String description = obj.has("description") ? requirePureText(obj.get("description")) : null;
        return new DesignInfo(name, description);
    }

    private static ValueTypeEntry readValueTypeEntry(RawJsonValue node) {
        RawObject obj = validateSteps1And2(node, VALUE_TYPE_SPEC);
        TypeRef idRef = requireTypeRef(obj.get("identifier"));
        if (!(idRef instanceof BuiltinTypeRef builtinRef)) {
            throw valueInvalid("基础值类型的 identifier 必须是 def/core/ 下的内置类型名");
        }
        String name = requirePureText(obj.get("name"));
        String description = obj.has("description") ? requirePureText(obj.get("description")) : null;
        return new ValueTypeEntry(builtinRef, name, description);
    }

    /**
     * 读取一个类型条目。{@code rejectBuiltinIdentifier} 为真（草稿的新建与保存）时，
     * 第 4 步检查 identifier 取值若是 {@code def/core/…} 报 {@code TYPE_BUILTIN}（V10），其余取值错误仍报 {@code FORMAT_VALUE_INVALID}。
     */
    static CompositeTypeDef readCompositeTypeEntry(
            RawJsonValue node,
            boolean isBuiltin,
            boolean rejectBuiltinIdentifier
    ) {
        RawObject obj = validateSteps1And2(node, TYPE_ENTRY_SPEC);

        // 第 4 步上半段：先查类型条目自身的标量值
        TypeRef idRef = requireTypeRef(obj.get("identifier"));
        if (rejectBuiltinIdentifier && idRef instanceof BuiltinTypeRef) {
            throw new ModelFormatException(ModelErrorCode.TYPE_BUILTIN, "内置类型不能建草稿、保存或删除草稿");
        }
        DefTargetType targetId;
        if (isBuiltin) {
            if (!(idRef instanceof BuiltinTypeRef b)) {
                throw valueInvalid("内置包中的类型条目必须是 def/core/ 下的内置类型名");
            }
            targetId = b;
        } else {
            if (!(idRef instanceof StaticTypeRef s) || s.version() != null) {
                throw valueInvalid("设计包中的类型条目必须是不带版本的静态类型全名");
            }
            targetId = s;
        }

        String name = requirePureText(obj.get("name"));
        String description = obj.has("description") ? requirePureText(obj.get("description")) : null;
        String sentence = requireSourceText(obj.get("sentence"));

        // 第 4 步下半段：按规范键序进入下层数组（params -> fields -> type_checks）
        List<ParamDef> params = List.of();
        if (obj.has("params")) {
            RawArray paramArr = (RawArray) obj.get("params");
            List<ParamDef> list = new ArrayList<>(paramArr.elements().size());
            for (RawJsonValue elem : paramArr.elements()) {
                list.add(readParamDef(elem));
            }
            params = List.copyOf(list);
        }

        RawArray fieldArr = (RawArray) obj.get("fields");
        List<FieldDef> fields = new ArrayList<>(fieldArr.elements().size());
        for (RawJsonValue elem : fieldArr.elements()) {
            fields.add(readFieldDef(elem, isBuiltin));
        }

        List<CheckDef> typeChecks = List.of();
        if (obj.has("type_checks")) {
            RawArray checkArr = (RawArray) obj.get("type_checks");
            List<CheckDef> list = new ArrayList<>(checkArr.elements().size());
            for (RawJsonValue elem : checkArr.elements()) {
                list.add(readCheckDef(elem, isBuiltin, true, null));
            }
            typeChecks = List.copyOf(list);
        }

        return new CompositeTypeDef(targetId, name, description, params, sentence, fields, typeChecks);
    }

    static ParamDef readParamDef(RawJsonValue node) {
        RawObject obj = validateSteps1And2(node, PARAM_SPEC);
        Identifier identifier = requireIdentifier(obj.get("identifier"));
        String name = requirePureText(obj.get("name"));
        Quantity quantity = requireQuantity(obj.get("quantity"));
        TypeRef type = requireTypeRef(obj.get("type"));
        if (type instanceof DynamicFieldTypeRef) {
            throw valueInvalid("参数的类型不能是动态类型");
        }
        return new ParamDef(identifier, name, quantity, type);
    }

    static FieldDef readFieldDef(RawJsonValue node, boolean isBuiltin) {
        // 第 1、2 步：字段结构与无条件键
        RawObject obj = validateSteps1And2(node, FIELD_SPEC);

        // 第 3 步：先查 quantity 取值，再查条件键（list_spec，以及 type 与 ref_target 二选一）
        Quantity quantity = requireQuantity(obj.get("quantity"));
        if ((quantity == Quantity.LIST) != obj.has("list_spec")) {
            throw structureInvalid("列表字段与 list_spec 的出现条件不匹配");
        }
        if (obj.has("type") == obj.has("ref_target")) {
            throw structureInvalid("字段的 type 与 ref_target 必须且只能写一个");
        }

        // 第 4 步上半段：先查字段自身的其余标量值
        Identifier identifier = requireIdentifier(obj.get("identifier"));
        String name = requirePureText(obj.get("name"));
        TypeRef type = obj.has("type") ? requireTypeRef(obj.get("type")) : null;
        RefTarget refTarget = obj.has("ref_target") ? requireRefTarget(obj.get("ref_target")) : null;
        String description = obj.has("description") ? requirePureText(obj.get("description")) : null;

        // 第 4 步下半段：按规范键序进入下层对象（list_spec -> arguments -> field_checks）
        ListSpec listSpec = obj.has("list_spec") ? readListSpec(obj.get("list_spec")) : null;

        List<ArgumentDef> arguments = List.of();
        if (obj.has("arguments")) {
            RawArray argArr = (RawArray) obj.get("arguments");
            List<ArgumentDef> list = new ArrayList<>(argArr.elements().size());
            for (RawJsonValue elem : argArr.elements()) {
                list.add(readArgumentDef(elem));
            }
            arguments = List.copyOf(list);
        }

        List<CheckDef> fieldChecks = List.of();
        if (obj.has("field_checks")) {
            RawArray checkArr = (RawArray) obj.get("field_checks");
            List<CheckDef> list = new ArrayList<>(checkArr.elements().size());
            for (RawJsonValue elem : checkArr.elements()) {
                list.add(readCheckDef(elem, isBuiltin, false, quantity));
            }
            fieldChecks = List.copyOf(list);
        }

        return new FieldDef(
                identifier,
                name,
                quantity,
                listSpec,
                type,
                refTarget,
                arguments,
                description,
                fieldChecks
        );
    }

    private static ListSpec readListSpec(RawJsonValue node) {
        RawObject obj = validateSteps1And2(node, LIST_SPEC);
        int minItems = requireNonNegativeInt(obj.get("min_items"));
        Integer maxItems = obj.has("max_items") ? requireNonNegativeInt(obj.get("max_items")) : null;
        return new ListSpec(minItems, maxItems);
    }

    private static ArgumentDef readArgumentDef(RawJsonValue node) {
        RawObject obj = validateSteps1And2(node, ARGUMENT_SPEC);
        Identifier param = requireIdentifier(obj.get("param"));
        String value = requireSourceText(obj.get("value"));
        return new ArgumentDef(param, value);
    }

    static CheckDef readCheckDef(
            RawJsonValue node,
            boolean isBuiltin,
            boolean typeLevel,
            Quantity fieldQuantity
    ) {
        RawObject obj = validateSteps1And2(node, CHECK_SPEC);
        CheckScope scope = requireCheckScope(obj.get("scope"));
        CheckForm form = requireCheckForm(obj.get("form"), isBuiltin);

        if (typeLevel) {
            if (scope != CheckScope.SELF) {
                throw valueInvalid("类型校验的作用对象必须为本身");
            }
        } else {
            if ((scope == CheckScope.SELF) != (fieldQuantity != Quantity.LIST)) {
                throw valueInvalid("字段校验的作用对象与字段数量不匹配");
            }
        }

        String content;
        if (form == CheckForm.BUILTIN) {
            content = requireIdentifier(obj.get("content")).format();
        } else {
            content = requireSourceText(obj.get("content"));
        }
        return new CheckDef(scope, form, content);
    }

    /**
     * 统一执行对象的第 1 步（结构）和第 2 步（无条件未知键 → 无条件缺失键）。
     */
    static RawObject validateSteps1And2(RawJsonValue node, ObjectSpec spec) {
        // 第 1 步：对象本身非空；无 null / 空数组 / 空对象值；该是对象或数组的键确实是对应容器
        if (!(node instanceof RawObject obj) || obj.fields().isEmpty()) {
            throw structureInvalid("期望非空 JSON 对象");
        }
        for (RawJsonValue val : obj.fields().values()) {
            if (val instanceof RawNull) {
                throw structureInvalid("对象属性值不能为 null");
            }
            if (val instanceof RawArray arr && arr.elements().isEmpty()) {
                throw structureInvalid("对象属性值不能是空数组");
            }
            if (val instanceof RawObject subObj && subObj.fields().isEmpty()) {
                throw structureInvalid("对象属性值不能是空对象");
            }
        }
        for (Map.Entry<String, ContainerKind> entry : spec.containerKinds().entrySet()) {
            RawJsonValue val = obj.get(entry.getKey());
            if (val != null) {
                if (entry.getValue() == ContainerKind.OBJECT && !(val instanceof RawObject)) {
                    throw structureInvalid("键 " + entry.getKey() + " 的值必须是 JSON 对象");
                }
                if (entry.getValue() == ContainerKind.ARRAY && !(val instanceof RawArray)) {
                    throw structureInvalid("键 " + entry.getKey() + " 的值必须是 JSON 数组");
                }
            }
        }

        // 第 2 步：先查未知键，再查缺失的无条件必填键
        for (String key : obj.fields().keySet()) {
            if (!spec.isAllowedKey(key)) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_UNKNOWN, "出现未知键: " + key);
            }
        }
        for (String req : spec.requiredKeys()) {
            if (!obj.has(req)) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_KEY_MISSING, "缺少必填键: " + req);
            }
        }
        return obj;
    }

    private static LanguageVersion parseLanguageVersion(RawJsonValue node) {
        if (!(node instanceof RawString strNode)) {
            throw valueInvalid("language_version 必须是字符串");
        }
        String raw = strNode.value();
        int dot = raw.indexOf('.');
        if (dot <= 0 || dot == raw.length() - 1 || raw.indexOf('.', dot + 1) >= 0) {
            throw valueInvalid("language_version 必须写成“主版本.次版本”: " + raw);
        }
        int major = parseNonNegativeIntText(raw.substring(0, dot));
        int minor = parseNonNegativeIntText(raw.substring(dot + 1));
        LanguageVersion version = new LanguageVersion(major, minor);
        if (!version.isSupportedByCurrent()) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_UNSUPPORTED,
                    "不支持的语言版本 " + raw + "（当前为 " + LanguageVersion.CURRENT.format() + "）"
            );
        }
        return version;
    }

    private static PackageKind requirePackageKind(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("package 必须是字符串");
        }
        return PackageKind.fromLabel(s.value())
                .orElseThrow(() -> valueInvalid("非法的 package 取值: " + s.value()));
    }

    private static Quantity requireQuantity(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("quantity 必须是字符串");
        }
        return Quantity.fromLabel(s.value())
                .orElseThrow(() -> valueInvalid("非法的 quantity 取值: " + s.value()));
    }

    private static CheckScope requireCheckScope(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("scope 必须是字符串");
        }
        return CheckScope.fromLabel(s.value())
                .orElseThrow(() -> valueInvalid("非法的 scope 取值: " + s.value()));
    }

    private static CheckForm requireCheckForm(RawJsonValue node, boolean isBuiltin) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("form 必须是字符串");
        }
        CheckForm form = CheckForm.fromLabel(s.value())
                .orElseThrow(() -> valueInvalid("非法的 form 取值: " + s.value()));
        if (!isBuiltin && form == CheckForm.BUILTIN) {
            throw valueInvalid("设计包中不能使用内置校验");
        }
        return form;
    }

    private static Identifier requireIdentifier(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("标识符必须是字符串");
        }
        try {
            return Identifier.parse(s.value());
        } catch (LexException ex) {
            throw valueInvalid("非法的标识符: " + s.value());
        }
    }

    static TypeRef requireTypeRef(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("类型名必须是字符串");
        }
        try {
            return TypeRef.parse(s.value());
        } catch (LexException ex) {
            throw valueInvalid("非法的类型名: " + s.value());
        }
    }

    private static RefTarget requireRefTarget(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("ref_target 必须是字符串");
        }
        try {
            return RefTarget.parse(s.value());
        } catch (LexException ex) {
            throw valueInvalid("非法的引用目标: " + s.value());
        }
    }

    /**
     * 名称、描述（含设计名称与说明）：至少一个非空白字符，不含控制字符，不含英文双引号（规范一、5）。
     */
    static String requirePureText(RawJsonValue node) {
        String text = requireSourceText(node);
        if (text.indexOf('"') >= 0) {
            throw valueInvalid("名称或描述不能包含英文双引号");
        }
        return text;
    }

    /**
     * 语言原文（定义句、校验内容、传参值）：至少一个非空白字符，不含控制字符，允许含英文双引号。
     */
    static String requireSourceText(RawJsonValue node) {
        if (!(node instanceof RawString s)) {
            throw valueInvalid("期望字符串值");
        }
        String text = s.value();
        if (!LexChars.hasNonWhiteSpace(text) || LexChars.hasControlChar(text)) {
            throw valueInvalid("文本不能为空、不能全为空白且不能包含控制字符");
        }
        return text;
    }

    static int requirePositiveInt(RawJsonValue node) {
        if (!(node instanceof RawNumber num) || !num.integralToken()) {
            throw valueInvalid("版本号必须是正整数");
        }
        try {
            return LexChars.parsePositiveInt(num.rawText(), LexErrorCode.NUMBER_INVALID);
        } catch (LexException ex) {
            throw valueInvalid("正整数写法不合法或超过上限: " + num.rawText());
        }
    }

    private static int requireNonNegativeInt(RawJsonValue node) {
        if (!(node instanceof RawNumber num) || !num.integralToken()) {
            throw valueInvalid("项数必须是非负整数");
        }
        return parseNonNegativeIntText(num.rawText());
    }

    /**
     * 规范一、1 非负整数：0 或正整数（由半角数字 0–9 写成，无前导零、无负号 -0，不超过 2147483647）。
     */
    private static int parseNonNegativeIntText(String text) {
        if (text == null || text.isEmpty()) {
            throw valueInvalid("非负整数为空");
        }
        if ("0".equals(text)) {
            return 0;
        }
        try {
            return LexChars.parsePositiveInt(text, LexErrorCode.NUMBER_INVALID);
        } catch (LexException ex) {
            throw valueInvalid("非负整数写法不合法或超过上限: " + text);
        }
    }

    public static RawJsonValue parseStrictJson(String jsonText) {
        if (jsonText == null || jsonText.isEmpty() || jsonText.charAt(0) == '\uFEFF') {
            throw structureInvalid("原文为空或包含 BOM");
        }
        try (JsonParser parser = STRICT_JSON_FACTORY.createParser(jsonText)) {
            JsonToken first = parser.nextToken();
            if (first == null) {
                throw structureInvalid("原文不包含任何 JSON 元素");
            }
            RawJsonValue root = readRawNode(parser, first);
            if (parser.nextToken() != null) {
                throw structureInvalid("JSON 根元素之后存在多余内容");
            }
            return root;
        } catch (IOException ex) {
            throw new ModelFormatException(
                    ModelErrorCode.FORMAT_STRUCTURE_INVALID,
                    "原文不是合法的 JSON: " + ex.getMessage(),
                    ex
            );
        }
    }

    private static RawJsonValue readRawNode(JsonParser parser, JsonToken token) throws IOException {
        return switch (token) {
            case START_OBJECT -> {
                LinkedHashMap<String, RawJsonValue> map = new LinkedHashMap<>();
                while (true) {
                    JsonToken next = parser.nextToken();
                    if (next == null) {
                        throw structureInvalid("JSON 对象未闭合");
                    }
                    if (next == JsonToken.END_OBJECT) {
                        break;
                    }
                    if (next != JsonToken.FIELD_NAME) {
                        throw structureInvalid("JSON 对象缺少字段名");
                    }
                    String fieldName = parser.currentName();
                    if (map.containsKey(fieldName)) {
                        throw structureInvalid("同一对象里存在重复的键: " + fieldName);
                    }
                    JsonToken valTok = parser.nextToken();
                    if (valTok == null) {
                        throw structureInvalid("JSON 对象字段缺少值: " + fieldName);
                    }
                    map.put(fieldName, readRawNode(parser, valTok));
                }
                yield new RawObject(map);
            }
            case START_ARRAY -> {
                List<RawJsonValue> list = new ArrayList<>();
                while (true) {
                    JsonToken next = parser.nextToken();
                    if (next == null) {
                        throw structureInvalid("JSON 数组未闭合");
                    }
                    if (next == JsonToken.END_ARRAY) {
                        break;
                    }
                    list.add(readRawNode(parser, next));
                }
                yield new RawArray(list);
            }
            case VALUE_STRING -> new RawString(parser.getText());
            case VALUE_NUMBER_INT -> new RawNumber(true, parser.getText());
            case VALUE_NUMBER_FLOAT -> new RawNumber(false, parser.getText());
            case VALUE_TRUE -> new RawBoolean(true);
            case VALUE_FALSE -> new RawBoolean(false);
            case VALUE_NULL -> RawNull.INSTANCE;
            default -> throw structureInvalid("不支持的 JSON token: " + token);
        };
    }

    static ModelFormatException structureInvalid(String message) {
        return new ModelFormatException(ModelErrorCode.FORMAT_STRUCTURE_INVALID, message);
    }

    static ModelFormatException valueInvalid(String message) {
        return new ModelFormatException(ModelErrorCode.FORMAT_VALUE_INVALID, message);
    }

    public sealed interface RawJsonValue
            permits RawObject, RawArray, RawString, RawNumber, RawBoolean, RawNull {
    }

    public record RawObject(LinkedHashMap<String, RawJsonValue> fields) implements RawJsonValue {
        public RawJsonValue get(String key) {
            return fields.get(key);
        }

        public boolean has(String key) {
            return fields.containsKey(key);
        }
    }

    public record RawArray(List<RawJsonValue> elements) implements RawJsonValue {
    }

    public record RawString(String value) implements RawJsonValue {
    }

    public record RawNumber(boolean integralToken, String rawText) implements RawJsonValue {
    }

    public record RawBoolean(boolean value) implements RawJsonValue {
    }

    public enum RawNull implements RawJsonValue {
        INSTANCE
    }
}
