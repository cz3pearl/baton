package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 词法六个能力的 JSON 适配表与往返重生成器（对应 docs/tests/README.md 第三节第 1 小节）。
 */
public final class LexCapabilities {

    public static final String LEX_IDENTIFIER = "lex.identifier";
    public static final String LEX_TYPE = "lex.type";
    public static final String LEX_DEF_POSITION = "lex.def_position";
    public static final String LEX_INSTANCE_POSITION = "lex.instance_position";
    public static final String LEX_MATERIAL_POSITION = "lex.material_position";
    public static final String LEX_LITERAL = "lex.literal";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final Map<String, Function<JsonNode, JsonNode>> FUNCTIONS = buildFunctions();
    private static final Map<String, CaseRunner.RoundtripCheck> ROUNDTRIPS = buildRoundtrips();

    private LexCapabilities() {
    }

    public static Map<String, Function<JsonNode, JsonNode>> functions() {
        return FUNCTIONS;
    }

    public static Map<String, CaseRunner.RoundtripCheck> roundtrips() {
        return ROUNDTRIPS;
    }

    private static Map<String, Function<JsonNode, JsonNode>> buildFunctions() {
        Map<String, Function<JsonNode, JsonNode>> map = new LinkedHashMap<>();
        map.put(LEX_IDENTIFIER, LexCapabilities::runIdentifier);
        map.put(LEX_TYPE, LexCapabilities::runType);
        map.put(LEX_DEF_POSITION, LexCapabilities::runDefPosition);
        map.put(LEX_INSTANCE_POSITION, LexCapabilities::runInstancePosition);
        map.put(LEX_MATERIAL_POSITION, LexCapabilities::runMaterialPosition);
        map.put(LEX_LITERAL, LexCapabilities::runLiteral);
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, CaseRunner.RoundtripCheck> buildRoundtrips() {
        Map<String, CaseRunner.RoundtripCheck> map = new LinkedHashMap<>();
        map.put(LEX_IDENTIFIER, new CaseRunner.RoundtripCheck(
                LexCapabilities::asTextOrNull,
                (in, okNode) -> identifierFromJson(okNode).format()
        ));
        map.put(LEX_TYPE, new CaseRunner.RoundtripCheck(
                LexCapabilities::asTextOrNull,
                (in, okNode) -> typeRefFromJson(okNode).format()
        ));
        map.put(LEX_DEF_POSITION, new CaseRunner.RoundtripCheck(
                LexCapabilities::asTextOrNull,
                (in, okNode) -> defPositionFromJson(okNode).format()
        ));
        map.put(LEX_INSTANCE_POSITION, new CaseRunner.RoundtripCheck(
                LexCapabilities::asTextOrNull,
                (in, okNode) -> instancePositionFromJson(okNode).format()
        ));
        map.put(LEX_MATERIAL_POSITION, new CaseRunner.RoundtripCheck(
                LexCapabilities::asTextOrNull,
                (in, okNode) -> materialPositionFromJson(okNode).format()
        ));
        map.put(LEX_LITERAL, new CaseRunner.RoundtripCheck(
                in -> asTextOrNull(in == null ? null : in.get("text")),
                (in, okNode) -> {
                    LiteralKind kind = LiteralKind.fromWireName(asTextOrNull(in.get("kind")));
                    return literalFromJson(kind, okNode).format();
                }
        ));
        return Collections.unmodifiableMap(map);
    }

    private static String asTextOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.textValue() : null;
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
        try {
            Identifier id = Identifier.parse(asTextOrNull(input));
            ObjectNode res = NF.objectNode();
            res.put("identifier", id.value());
            return okEnvelope(res);
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runType(JsonNode input) {
        try {
            TypeRef ref = TypeRef.parse(asTextOrNull(input));
            return okEnvelope(typeRefToJson(ref));
        } catch (LexException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runDefPosition(JsonNode input) {
        try {
            DefPosition pos = DefPosition.parse(asTextOrNull(input));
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
        try {
            InstancePosition pos = InstancePosition.parse(asTextOrNull(input));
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
        try {
            MaterialPosition pos = MaterialPosition.parse(asTextOrNull(input));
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
        String kindName = input != null && input.isObject() ? asTextOrNull(input.get("kind")) : null;
        String text = input != null && input.isObject() ? asTextOrNull(input.get("text")) : null;
        LiteralKind kind = LiteralKind.fromWireName(kindName);
        try {
            LiteralValue val = Literals.parse(kind, text);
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
