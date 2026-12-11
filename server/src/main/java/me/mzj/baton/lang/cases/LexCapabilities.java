package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.capability.RoundtripCheck;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.DynamicIdentityTypeRef;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 词法六个能力的 JSON 适配与往返重生成器（对应 docs/tests/README.md 第三节第 1 小节）。
 */
public final class LexCapabilities {

    public static final String LEX_IDENTIFIER = "lex.identifier";
    public static final String LEX_TYPE = "lex.type";
    public static final String LEX_DEF_POSITION = "lex.def_position";
    public static final String LEX_INSTANCE_POSITION = "lex.instance_position";
    public static final String LEX_MATERIAL_POSITION = "lex.material_position";
    public static final String LEX_LITERAL = "lex.literal";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private LexCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        builder.register(new RegisteredCapability(
                CapabilityLayer.LEX,
                LEX_IDENTIFIER,
                "标识符",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、1 词法能力（返回 identifier 或 IDENTIFIER_INVALID）",
                List.of("TC-NAME"),
                (in, ctx) -> runIdentifier(in),
                new RoundtripCheck(
                        LexCapabilities::asTextOrNull,
                        (in, okNode) -> identifierFromJson(okNode).format()
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.LEX,
                LEX_TYPE,
                "类型名",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、1 词法能力 · 类型（builtin / static / dynamic 或 TYPE_INVALID）",
                List.of("TC-NAME"),
                (in, ctx) -> runType(in),
                new RoundtripCheck(
                        LexCapabilities::asTextOrNull,
                        (in, okNode) -> typeRefFromJson(okNode).format()
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.LEX,
                LEX_DEF_POSITION,
                "定义位置",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、1 词法能力（返回 type 与可选 member，或 DEF_POSITION_INVALID）",
                List.of("TC-NAME"),
                (in, ctx) -> runDefPosition(in),
                new RoundtripCheck(
                        LexCapabilities::asTextOrNull,
                        (in, okNode) -> defPositionFromJson(okNode).format()
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.LEX,
                LEX_INSTANCE_POSITION,
                "实例位置",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、1 词法能力（返回 stage、root、path，或 INSTANCE_POSITION_INVALID）",
                List.of("TC-NAME"),
                (in, ctx) -> runInstancePosition(in),
                new RoundtripCheck(
                        LexCapabilities::asTextOrNull,
                        (in, okNode) -> instancePositionFromJson(okNode).format()
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.LEX,
                LEX_MATERIAL_POSITION,
                "素材位置",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、1 词法能力（返回 doc 与可选 start/end，或 MATERIAL_POSITION_INVALID）",
                List.of("TC-NAME"),
                (in, ctx) -> runMaterialPosition(in),
                new RoundtripCheck(
                        LexCapabilities::asTextOrNull,
                        (in, okNode) -> materialPositionFromJson(okNode).format()
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.LEX,
                LEX_LITERAL,
                "字面量",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、1 词法能力 · 字面量（{\"kind\", \"text\"} → 七类字面量结构或 <种类>_INVALID）",
                List.of("TC-LIT"),
                (in, ctx) -> runLiteral(in),
                new RoundtripCheck(
                        in -> asTextOrNull(in == null ? null : in.get("text")),
                        (in, okNode) -> {
                            LiteralKind kind = LiteralKind.fromWireName(asTextOrNull(in.get("kind")));
                            return literalFromJson(kind, okNode).format();
                        }
                )
        ));
    }

    private static String asTextOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.textValue() : null;
    }

    private static String requireTextInput(String capabilityName, JsonNode input) {
        if (input == null || !input.isTextual()) {
            throw new CapabilityInputException(capabilityName + " 的输入必须是文本字符串");
        }
        return input.textValue();
    }

    private static ObjectNode okEnvelope(JsonNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode errorEnvelope(LexErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }

    private static JsonNode runIdentifier(JsonNode input) {
        String text = requireTextInput(LEX_IDENTIFIER, input);
        try {
            Identifier id = Identifier.parse(text);
            ObjectNode res = NF.objectNode();
            res.put("identifier", id.value());
            return okEnvelope(res);
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runType(JsonNode input) {
        String text = requireTextInput(LEX_TYPE, input);
        try {
            TypeRef ref = TypeRef.parse(text);
            return okEnvelope(typeRefToJson(ref));
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runDefPosition(JsonNode input) {
        String text = requireTextInput(LEX_DEF_POSITION, input);
        try {
            DefPosition pos = DefPosition.parse(text);
            ObjectNode res = NF.objectNode();
            res.set("type", defTargetTypeToJson(pos.type()));
            if (pos.member() != null) {
                res.set("member", defMemberToJson(pos.member()));
            }
            return okEnvelope(res);
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runInstancePosition(JsonNode input) {
        String text = requireTextInput(LEX_INSTANCE_POSITION, input);
        try {
            InstancePosition pos = InstancePosition.parse(text);
            ObjectNode res = NF.objectNode();
            res.put("stage", pos.stage());
            res.put("root", pos.root());
            res.set("path", pathSegmentsToJson(pos.path()));
            return okEnvelope(res);
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runMaterialPosition(JsonNode input) {
        String text = requireTextInput(LEX_MATERIAL_POSITION, input);
        try {
            MaterialPosition pos = MaterialPosition.parse(text);
            ObjectNode res = NF.objectNode();
            res.put("doc", pos.doc());
            if (pos.hasRange()) {
                res.put("start", pos.start());
                res.put("end", pos.end());
            }
            return okEnvelope(res);
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runLiteral(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("lex.literal 的输入必须是包含字符串字段 kind 与 text 的 JSON 对象");
        }
        Iterator<String> fieldNames = input.fieldNames();
        while (fieldNames.hasNext()) {
            String key = fieldNames.next();
            if (!"kind".equals(key) && !"text".equals(key)) {
                throw new CapabilityInputException("lex.literal 输入包含未知字段: " + key + "（仅允许 kind 与 text）");
            }
        }
        JsonNode kindNode = input.get("kind");
        if (kindNode == null || !kindNode.isTextual()) {
            throw new CapabilityInputException("lex.literal 输入缺少字符串字段 kind");
        }
        JsonNode textNode = input.get("text");
        if (textNode == null || !textNode.isTextual()) {
            throw new CapabilityInputException("lex.literal 输入缺少字符串字段 text");
        }
        LiteralKind kind;
        try {
            kind = LiteralKind.fromWireName(kindNode.textValue());
        } catch (IllegalArgumentException ex) {
            throw new CapabilityInputException(
                    ex.getMessage() + "（允许取值: time_point, time_span, relative_time, number, boolean, text, set）",
                    ex
            );
        }
        try {
            LiteralValue val = Literals.parse(kind, textNode.textValue());
            return okEnvelope(literalToJson(val));
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    // ---------- Domain -> JSON ----------

    private static ObjectNode typeRefToJson(TypeRef ref) {
        ObjectNode node = NF.objectNode();
        switch (ref) {
            case BuiltinTypeRef b -> {
                node.put("kind", "builtin");
                node.put("name", b.name());
            }
            case StaticTypeRef s -> {
                node.put("kind", "static");
                node.put("name", s.name());
                if (s.version() != null) {
                    node.put("version", s.version());
                }
            }
            case DynamicFieldTypeRef d -> {
                node.put("kind", "dynamic");
                ArrayNode arr = NF.arrayNode();
                for (String seg : d.path()) {
                    arr.add(seg);
                }
                node.set("path", arr);
            }
        }
        return node;
    }

    private static ObjectNode defTargetTypeToJson(DefTargetType target) {
        return switch (target) {
            case BuiltinTypeRef b -> typeRefToJson(b);
            case StaticTypeRef s -> typeRefToJson(s);
            case DynamicIdentityTypeRef d -> {
                ObjectNode node = NF.objectNode();
                node.put("kind", "dynamic");
                node.put("stage", d.stage());
                node.put("root", d.root());
                node.set("path", pathSegmentsToJson(d.path()));
                yield node;
            }
        };
    }

    private static ArrayNode pathSegmentsToJson(List<PathSegment> path) {
        ArrayNode arr = NF.arrayNode();
        for (PathSegment seg : path) {
            ObjectNode obj = NF.objectNode();
            obj.put("field", seg.field());
            if (seg.hasId()) {
                obj.put("id", seg.id());
            }
            arr.add(obj);
        }
        return arr;
    }

    private static ObjectNode defMemberToJson(DefMember member) {
        ObjectNode node = NF.objectNode();
        switch (member) {
            case DefMember.Field f -> node.put("field", f.field());
            case DefMember.Param p -> node.put("param", p.param());
            case DefMember.TypeCheck tc -> node.put("type_check", tc.ordinal());
            case DefMember.FieldCheck fc -> {
                node.put("field", fc.field());
                node.put("field_check", fc.ordinal());
            }
            case DefMember.Sentence ignored -> node.put("sentence", true);
            case DefMember.Argument arg -> {
                node.put("field", arg.field());
                node.put("argument", arg.argument());
            }
        }
        return node;
    }

    private static ObjectNode literalToJson(LiteralValue val) {
        ObjectNode node = NF.objectNode();
        switch (val) {
            case LiteralValue.TimePointLiteral tp -> {
                node.put("date", tp.date());
                if (tp.time() != null) {
                    node.put("time", tp.time());
                }
            }
            case LiteralValue.TimeSpanLiteral ts -> {
                node.set("start", literalToJson(ts.start()));
                node.set("end", literalToJson(ts.end()));
            }
            case LiteralValue.RelativeTimeLiteral rt -> {
                node.put("event", rt.event());
                node.put("direction", rt.direction());
                node.put("amount", rt.amount());
                node.put("unit", rt.unit());
            }
            case LiteralValue.NumberLiteral num -> node.put("value", num.value());
            case LiteralValue.BooleanLiteral bool -> node.put("value", bool.value());
            case LiteralValue.TextLiteral txt -> node.put("value", txt.value());
            case LiteralValue.SetLiteral set -> {
                node.put("element_kind", set.elementKind().wireName());
                ArrayNode elems = NF.arrayNode();
                for (LiteralValue elem : set.elements()) {
                    elems.add(literalToJson(elem));
                }
                node.set("elements", elems);
            }
        }
        return node;
    }

    // ---------- JSON -> Domain (供往返检查：由结果重新生成规范写法字符串) ----------

    private static Identifier identifierFromJson(JsonNode node) {
        return new Identifier(node.get("identifier").textValue());
    }

    private static TypeRef typeRefFromJson(JsonNode node) {
        String kind = node.get("kind").textValue();
        return switch (kind) {
            case "builtin" -> new BuiltinTypeRef(node.get("name").textValue());
            case "static" -> {
                JsonNode ver = node.get("version");
                yield new StaticTypeRef(node.get("name").textValue(), ver == null ? null : ver.intValue());
            }
            case "dynamic" -> {
                List<String> path = new ArrayList<>();
                for (JsonNode item : node.get("path")) {
                    path.add(item.textValue());
                }
                yield new DynamicFieldTypeRef(path);
            }
            default -> throw new IllegalArgumentException("未知的 TypeRef kind: " + kind);
        };
    }

    private static DefPosition defPositionFromJson(JsonNode node) {
        JsonNode typeNode = node.get("type");
        String kind = typeNode.get("kind").textValue();
        DefTargetType targetType = switch (kind) {
            case "builtin" -> new BuiltinTypeRef(typeNode.get("name").textValue());
            case "static" -> {
                JsonNode ver = typeNode.get("version");
                yield new StaticTypeRef(typeNode.get("name").textValue(), ver == null ? null : ver.intValue());
            }
            case "dynamic" -> new DynamicIdentityTypeRef(
                    typeNode.get("stage").textValue(),
                    typeNode.get("root").textValue(),
                    pathSegmentsFromJson(typeNode.get("path"))
            );
            default -> throw new IllegalArgumentException("未知的 DefTargetType kind: " + kind);
        };
        JsonNode memberNode = node.get("member");
        DefMember member = memberNode == null ? null : defMemberFromJson(memberNode);
        return new DefPosition(targetType, member);
    }

    private static DefMember defMemberFromJson(JsonNode node) {
        if (node.get("param") != null) {
            return new DefMember.Param(node.get("param").textValue());
        }
        if (node.get("type_check") != null) {
            return new DefMember.TypeCheck(node.get("type_check").intValue());
        }
        if (node.get("sentence") != null) {
            return DefMember.Sentence.INSTANCE;
        }
        if (node.get("argument") != null) {
            return new DefMember.Argument(
                    node.get("field").textValue(),
                    node.get("argument").textValue()
            );
        }
        if (node.get("field_check") != null) {
            return new DefMember.FieldCheck(
                    node.get("field").textValue(),
                    node.get("field_check").intValue()
            );
        }
        return new DefMember.Field(node.get("field").textValue());
    }

    private static InstancePosition instancePositionFromJson(JsonNode node) {
        return new InstancePosition(
                node.get("stage").textValue(),
                node.get("root").textValue(),
                pathSegmentsFromJson(node.get("path"))
        );
    }

    private static List<PathSegment> pathSegmentsFromJson(JsonNode arrayNode) {
        List<PathSegment> list = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            JsonNode idNode = item.get("id");
            list.add(new PathSegment(
                    item.get("field").textValue(),
                    idNode == null ? null : idNode.textValue()
            ));
        }
        return list;
    }

    private static MaterialPosition materialPositionFromJson(JsonNode node) {
        int doc = node.get("doc").intValue();
        JsonNode startNode = node.get("start");
        JsonNode endNode = node.get("end");
        return new MaterialPosition(
                doc,
                startNode == null ? null : startNode.intValue(),
                endNode == null ? null : endNode.intValue()
        );
    }

    private static LiteralValue literalFromJson(LiteralKind kind, JsonNode node) {
        return switch (kind) {
            case TIME_POINT -> timePointFromJson(node);
            case TIME_SPAN -> new LiteralValue.TimeSpanLiteral(
                    timePointFromJson(node.get("start")),
                    timePointFromJson(node.get("end"))
            );
            case RELATIVE_TIME -> new LiteralValue.RelativeTimeLiteral(
                    node.get("event").textValue(),
                    node.get("direction").textValue(),
                    node.get("amount").intValue(),
                    node.get("unit").textValue()
            );
            case NUMBER -> new LiteralValue.NumberLiteral(node.get("value").textValue());
            case BOOLEAN -> new LiteralValue.BooleanLiteral(node.get("value").booleanValue());
            case TEXT -> new LiteralValue.TextLiteral(node.get("value").textValue());
            case SET -> {
                LiteralKind elemKind = LiteralKind.fromWireName(node.get("element_kind").textValue());
                List<LiteralValue> elems = new ArrayList<>();
                for (JsonNode item : node.get("elements")) {
                    elems.add(literalFromJson(elemKind, item));
                }
                yield new LiteralValue.SetLiteral(elemKind, elems);
            }
        };
    }

    private static LiteralValue.TimePointLiteral timePointFromJson(JsonNode node) {
        JsonNode timeNode = node.get("time");
        return new LiteralValue.TimePointLiteral(
                node.get("date").textValue(),
                timeNode == null ? null : timeNode.textValue()
        );
    }
}
