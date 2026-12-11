package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.capability.RoundtripCheck;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.LexDelegate;
import me.mzj.baton.lang.syntax.ShorthandExpander;
import me.mzj.baton.lang.syntax.SyntaxErrorCode;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.SyntaxFormatter;
import me.mzj.baton.lang.syntax.SyntaxSymbols;
import me.mzj.baton.lang.syntax.Template;
import me.mzj.baton.lang.syntax.TemplateParser;
import me.mzj.baton.lang.syntax.TemplatePart;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 句法层五个能力的 JSON 适配、调用链委托与往返重生成器（对应 docs/tests/README.md 第三节第 2 小节）。
 */
public final class SyntaxCapabilities {

    public static final String SYNTAX_EXPRESSION = "syntax.expression";
    public static final String SYNTAX_ARG_VALUE = "syntax.arg_value";
    public static final String SYNTAX_EXPAND_SHORTHAND = "syntax.expand_shorthand";
    public static final String SYNTAX_TEMPLATE = "syntax.template";
    public static final String SYNTAX_TEMPLATE_DISPLAY = "syntax.template_display";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private SyntaxCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        builder.register(new RegisteredCapability(
                CapabilityLayer.SYNTAX,
                SYNTAX_EXPRESSION,
                "表达式",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、2 句法能力（返回表达式语法树，或 EXPRESSION_INVALID）",
                List.of("TC-EXPR"),
                SyntaxCapabilities::runExpression,
                new RoundtripCheck(
                        SyntaxCapabilities::asTextOrNull,
                        (in, okNode) -> SyntaxFormatter.formatExpression(exprNodeFromJson(okNode))
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.SYNTAX,
                SYNTAX_ARG_VALUE,
                "传参的值",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、2 句法能力（返回值结点，或 ARG_VALUE_INVALID）",
                List.of("TC-ARG"),
                SyntaxCapabilities::runArgValue,
                new RoundtripCheck(
                        SyntaxCapabilities::asTextOrNull,
                        (in, okNode) -> SyntaxFormatter.formatValue(valueNodeFromJson(okNode))
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.SYNTAX,
                SYNTAX_EXPAND_SHORTHAND,
                "字段校验简写展开",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、2 句法能力（{\"field\", \"text\"} → {\"text\": 展开后的表达式}，或 SHORTHAND_INVALID）",
                List.of("TC-EXPR"),
                SyntaxCapabilities::runExpandShorthand,
                null
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.SYNTAX,
                SYNTAX_TEMPLATE,
                "定义句",
                InputFormat.TEXT,
                "见 docs/tests/README.md 三、2 句法能力（返回 {\"parts\": [...]}，或 TEMPLATE_INVALID）",
                List.of("TC-TMPL"),
                SyntaxCapabilities::runTemplate,
                new RoundtripCheck(
                        SyntaxCapabilities::asTextOrNull,
                        (in, okNode) -> SyntaxFormatter.formatTemplate(templateFromJson(okNode))
                )
        ));
        builder.register(new RegisteredCapability(
                CapabilityLayer.SYNTAX,
                SYNTAX_TEMPLATE_DISPLAY,
                "定义句按字段名显示",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、2 句法能力（{\"sentence\", \"names\"} → {\"text\": 显示文本}，或 TEMPLATE_INVALID / SLOT_UNKNOWN）",
                List.of("TC-TMPL"),
                SyntaxCapabilities::runTemplateDisplay,
                null
        ));
    }

    /**
     * 构造经过 {@link CallContext} 调用下层已注册能力的 {@link LexDelegate}。
     * 与 {@link LexDelegate#DIRECT} 共用完全相同的句法解析代码，仅委托出口不同。
     */
    public static LexDelegate delegateFor(CallContext ctx) {
        Objects.requireNonNull(ctx, "ctx");
        return new CallContextLexDelegate(ctx);
    }

    private static JsonNode runExpression(JsonNode input, CallContext ctx) {
        String text = requireTextInput(SYNTAX_EXPRESSION, input);
        try {
            ExprNode expr = ExpressionParser.parse(text, delegateFor(ctx));
            return okEnvelope(exprNodeToJson(expr));
        } catch (SyntaxException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runArgValue(JsonNode input, CallContext ctx) {
        String text = requireTextInput(SYNTAX_ARG_VALUE, input);
        try {
            ValueNode val = ValueParser.parseArgValue(text, delegateFor(ctx));
            return okEnvelope(valueNodeToJson(val));
        } catch (SyntaxException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runExpandShorthand(JsonNode input, CallContext ctx) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("syntax.expand_shorthand 的输入必须是包含字符串字段 field 与 text 的 JSON 对象");
        }
        Iterator<String> fieldNames = input.fieldNames();
        while (fieldNames.hasNext()) {
            String key = fieldNames.next();
            if (!"field".equals(key) && !"text".equals(key)) {
                throw new CapabilityInputException(
                        "syntax.expand_shorthand 输入包含未知字段: " + key + "（仅允许 field 与 text）"
                );
            }
        }
        JsonNode fieldNode = input.get("field");
        if (fieldNode == null || !fieldNode.isTextual()) {
            throw new CapabilityInputException("syntax.expand_shorthand 输入缺少字符串字段 field");
        }
        JsonNode textNode = input.get("text");
        if (textNode == null || !textNode.isTextual()) {
            throw new CapabilityInputException("syntax.expand_shorthand 输入缺少字符串字段 text");
        }

        try {
            String expanded = ShorthandExpander.expand(fieldNode.textValue(), textNode.textValue(), delegateFor(ctx));
            ObjectNode ok = NF.objectNode();
            ok.put("text", expanded);
            return okEnvelope(ok);
        } catch (SyntaxException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runTemplate(JsonNode input, CallContext ctx) {
        String sentence = requireTextInput(SYNTAX_TEMPLATE, input);
        try {
            Template template = TemplateParser.parse(sentence, delegateFor(ctx));
            return okEnvelope(templateToJson(template));
        } catch (SyntaxException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static JsonNode runTemplateDisplay(JsonNode input, CallContext ctx) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("syntax.template_display 的输入必须是包含 sentence 与 names 的 JSON 对象");
        }
        Iterator<String> fieldNames = input.fieldNames();
        while (fieldNames.hasNext()) {
            String key = fieldNames.next();
            if (!"sentence".equals(key) && !"names".equals(key)) {
                throw new CapabilityInputException(
                        "syntax.template_display 输入包含未知字段: " + key + "（仅允许 sentence 与 names）"
                );
            }
        }
        JsonNode sentenceNode = input.get("sentence");
        if (sentenceNode == null || !sentenceNode.isTextual()) {
            throw new CapabilityInputException("syntax.template_display 输入缺少字符串字段 sentence");
        }
        JsonNode namesNode = input.get("names");
        if (namesNode == null || !namesNode.isObject()) {
            throw new CapabilityInputException("syntax.template_display 输入缺少对象字段 names");
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : namesNode.properties()) {
            if (entry.getValue() == null || !entry.getValue().isTextual()) {
                throw new CapabilityInputException(
                        "syntax.template_display 的 names[" + entry.getKey() + "] 必须是字符串"
                );
            }
            names.put(entry.getKey(), entry.getValue().textValue());
        }

        try {
            String displayed = TemplateParser.display(sentenceNode.textValue(), names, delegateFor(ctx));
            ObjectNode ok = NF.objectNode();
            ok.put("text", displayed);
            return okEnvelope(ok);
        } catch (SyntaxException ex) {
            return errorEnvelope(ex.code());
        }
    }

    // ---------- Domain -> JSON ----------

    static ObjectNode valueNodeToJson(ValueNode node) {
        ObjectNode obj = NF.objectNode();
        switch (node) {
            case ValueNode.NameValue nv -> {
                ArrayNode arr = NF.arrayNode();
                for (String seg : nv.segments()) {
                    arr.add(seg);
                }
                obj.set("name", arr);
            }
            case ValueNode.TypeValue tv -> obj.set("type", LexCapabilities.typeRefToJson(tv.type()));
            case ValueNode.LiteralNode ln -> {
                obj.put("literal", ln.kind().wireName());
                obj.set("value", LexCapabilities.literalToJson(ln.value()));
            }
        }
        return obj;
    }

    static ObjectNode exprNodeToJson(ExprNode expr) {
        ObjectNode obj = NF.objectNode();
        switch (expr) {
            case ExprNode.BinaryCondition bc -> {
                obj.put("op", bc.op().symbol());
                obj.set("left", valueNodeToJson(bc.left()));
                obj.set("right", valueNodeToJson(bc.right()));
            }
            case ExprNode.EmptyCondition ec -> {
                obj.put("op", ec.op().symbol());
                obj.set("operand", valueNodeToJson(ec.operand()));
            }
            case ExprNode.NotExpr ne -> obj.set("not", exprNodeToJson(ne.operand()));
            case ExprNode.AndExpr ae -> obj.set("and", exprListToJson(ae.operands()));
            case ExprNode.OrExpr oe -> obj.set("or", exprListToJson(oe.operands()));
            case ExprNode.GroupExpr ge -> obj.set("group", exprNodeToJson(ge.inner()));
        }
        return obj;
    }

    private static ArrayNode exprListToJson(List<ExprNode> items) {
        ArrayNode arr = NF.arrayNode();
        for (ExprNode item : items) {
            arr.add(exprNodeToJson(item));
        }
        return arr;
    }

    static ObjectNode templateToJson(Template template) {
        ObjectNode obj = NF.objectNode();
        obj.set("parts", templatePartsToJson(template.parts()));
        return obj;
    }

    private static ArrayNode templatePartsToJson(List<TemplatePart> parts) {
        ArrayNode arr = NF.arrayNode();
        for (TemplatePart part : parts) {
            ObjectNode obj = NF.objectNode();
            switch (part) {
                case TemplatePart.TextPart tp -> obj.put("text", tp.text());
                case TemplatePart.SlotPart sp -> obj.put("slot", sp.field());
                case TemplatePart.FragmentPart fp -> {
                    obj.set("fragment", templatePartsToJson(fp.fragment()));
                    obj.put("empty", fp.empty());
                }
            }
            arr.add(obj);
        }
        return arr;
    }

    // ---------- JSON -> Domain (供往返检查与 CallContext 下层句法返回转换) ----------

    static ValueNode valueNodeFromJson(JsonNode node) {
        if (node.has("name")) {
            List<String> segs = new ArrayList<>();
            for (JsonNode item : node.get("name")) {
                segs.add(item.textValue());
            }
            return new ValueNode.NameValue(segs);
        }
        if (node.has("type")) {
            return new ValueNode.TypeValue(LexCapabilities.typeRefFromJson(node.get("type")));
        }
        if (node.has("literal")) {
            LiteralKind kind = LiteralKind.fromWireName(node.get("literal").textValue());
            LiteralValue val = LexCapabilities.literalFromJson(kind, node.get("value"));
            return new ValueNode.LiteralNode(kind, val);
        }
        throw new IllegalArgumentException("未知的 ValueNode JSON 结构: " + node);
    }

    static ExprNode exprNodeFromJson(JsonNode node) {
        if (node.has("or")) {
            return new ExprNode.OrExpr(exprListFromJson(node.get("or")));
        }
        if (node.has("and")) {
            return new ExprNode.AndExpr(exprListFromJson(node.get("and")));
        }
        if (node.has("not")) {
            return new ExprNode.NotExpr(exprNodeFromJson(node.get("not")));
        }
        if (node.has("group")) {
            return new ExprNode.GroupExpr(exprNodeFromJson(node.get("group")));
        }
        if (node.has("operand")) {
            SyntaxSymbols.EmptyOp op = SyntaxSymbols.EmptyOp.fromSymbol(node.get("op").textValue())
                    .orElseThrow(() -> new IllegalArgumentException("未知的为空运算: " + node.get("op")));
            ValueNode operand = valueNodeFromJson(node.get("operand"));
            if (!(operand instanceof ValueNode.NameValue nv)) {
                throw new IllegalArgumentException("EmptyCondition.operand 必须是 NameValue: " + node);
            }
            return new ExprNode.EmptyCondition(op, nv);
        }
        if (node.has("left")) {
            SyntaxSymbols.BinaryOp op = SyntaxSymbols.BinaryOp.fromSymbol(node.get("op").textValue())
                    .orElseThrow(() -> new IllegalArgumentException("未知的二元运算: " + node.get("op")));
            return new ExprNode.BinaryCondition(
                    op,
                    valueNodeFromJson(node.get("left")),
                    valueNodeFromJson(node.get("right"))
            );
        }
        throw new IllegalArgumentException("未知的 ExprNode JSON 结构: " + node);
    }

    private static List<ExprNode> exprListFromJson(JsonNode arrayNode) {
        List<ExprNode> list = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            list.add(exprNodeFromJson(item));
        }
        return list;
    }

    static Template templateFromJson(JsonNode node) {
        return new Template(templatePartsFromJson(node.get("parts")));
    }

    private static List<TemplatePart> templatePartsFromJson(JsonNode arrayNode) {
        List<TemplatePart> list = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            if (item.has("text")) {
                list.add(new TemplatePart.TextPart(item.get("text").textValue()));
            } else if (item.has("slot")) {
                list.add(new TemplatePart.SlotPart(item.get("slot").textValue()));
            } else if (item.has("fragment")) {
                list.add(new TemplatePart.FragmentPart(
                        templatePartsFromJson(item.get("fragment")),
                        item.get("empty").textValue()
                ));
            } else {
                throw new IllegalArgumentException("未知的 TemplatePart JSON 结构: " + item);
            }
        }
        return list;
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

    private static ObjectNode errorEnvelope(SyntaxErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }

    private static final class CallContextLexDelegate implements LexDelegate {
        private final CallContext ctx;

        private CallContextLexDelegate(CallContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public Identifier parseIdentifier(String text) {
            JsonNode res = ctx.call(LexCapabilities.LEX_IDENTIFIER, NF.textNode(text));
            if (res.has("ok")) {
                return LexCapabilities.identifierFromJson(res.get("ok"));
            }
            throw new LexException(
                    LexErrorCode.valueOf(res.get("error").textValue()),
                    "下层 lex.identifier 返回错误: " + text
            );
        }

        @Override
        public TypeRef parseTypeRef(String text) {
            JsonNode res = ctx.call(LexCapabilities.LEX_TYPE, NF.textNode(text));
            if (res.has("ok")) {
                return LexCapabilities.typeRefFromJson(res.get("ok"));
            }
            throw new LexException(
                    LexErrorCode.valueOf(res.get("error").textValue()),
                    "下层 lex.type 返回错误: " + text
            );
        }

        @Override
        public LiteralValue parseLiteral(LiteralKind kind, String text) {
            ObjectNode req = NF.objectNode();
            req.put("kind", kind.wireName());
            req.put("text", text);
            JsonNode res = ctx.call(LexCapabilities.LEX_LITERAL, req);
            if (res.has("ok")) {
                return LexCapabilities.literalFromJson(kind, res.get("ok"));
            }
            throw new LexException(
                    LexErrorCode.valueOf(res.get("error").textValue()),
                    "下层 lex.literal(" + kind.wireName() + ") 返回错误: " + text
            );
        }

        @Override
        public ValueNode parseArgValue(String text) {
            JsonNode res = ctx.call(SYNTAX_ARG_VALUE, NF.textNode(text));
            if (res.has("ok")) {
                return valueNodeFromJson(res.get("ok"));
            }
            throw new SyntaxException(
                    SyntaxErrorCode.valueOf(res.get("error").textValue()),
                    "下层 syntax.arg_value 返回错误: " + text
            );
        }

        @Override
        public Template parseTemplate(String sentence) {
            JsonNode res = ctx.call(SYNTAX_TEMPLATE, NF.textNode(sentence));
            if (res.has("ok")) {
                return templateFromJson(res.get("ok"));
            }
            throw new SyntaxException(
                    SyntaxErrorCode.valueOf(res.get("error").textValue()),
                    "下层 syntax.template 返回错误"
            );
        }
    }
}
