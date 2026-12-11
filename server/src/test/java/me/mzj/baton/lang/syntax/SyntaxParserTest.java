package me.mzj.baton.lang.syntax;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CallTraceNode;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.SampleFiles;
import me.mzj.baton.lang.cases.SyntaxCapabilities;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 句法解析器与规范生成器单元测试：
 * <ul>
 *   <li>双路径等价核验：{@link LexDelegate#DIRECT} 直调路径与经 {@link CallContext} 调用下层能力路径，在三个用例组全部输入及三份样例包全部构件上结果与错误码逐一完全一致；</li>
 *   <li>调用链纯净性：经 {@link CallContext} 路径时每个值仅发起单次下层能力调用，无任何试探性回溯调用；</li>
 *   <li>优先级、同级无括号合并、括号保留、边界字面量与定义句空白/控制字符拦截。</li>
 * </ul>
 */
class SyntaxParserTest {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private record DualOutcome<T>(T value, SyntaxErrorCode errorCode) {
        static <T> DualOutcome<T> runDirect(Function<LexDelegate, T> action) {
            try {
                return new DualOutcome<>(action.apply(LexDelegate.DIRECT), null);
            } catch (SyntaxException ex) {
                return new DualOutcome<>(null, ex.code());
            }
        }

        static <T> DualOutcome<T> runViaCallContext(
                CapabilityRegistry baseRegistry,
                JsonNode rawInput,
                Function<LexDelegate, T> action
        ) {
            @SuppressWarnings("unchecked")
            final DualOutcome<T>[] holder = (DualOutcome<T>[]) new DualOutcome<?>[1];
            CapabilityRegistry probeRegistry = buildProbeRegistry(baseRegistry, (in, ctx) -> {
                LexDelegate delegate = SyntaxCapabilities.delegateFor(ctx);
                try {
                    holder[0] = new DualOutcome<>(action.apply(delegate), null);
                } catch (SyntaxException ex) {
                    holder[0] = new DualOutcome<>(null, ex.code());
                }
                return NF.objectNode().put("ok", true);
            });
            probeRegistry.newCallContext().call("probe.parent", rawInput);
            return holder[0];
        }
    }

    @Test
    void dualPathParityAcrossAllCasesInTcExprTcTmplAndTcArg() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        List<String> groups = List.of("TC-EXPR", "TC-TMPL", "TC-ARG");
        int totalChecked = 0;

        for (String group : groups) {
            String resPath = "/lang/" + group + ".json";
            CaseGroupFile file;
            try (InputStream in = SyntaxParserTest.class.getResourceAsStream(resPath)) {
                assertThat(in).as("测试资源应存在: " + resPath).isNotNull();
                file = CaseFileReader.read(in);
            }

            for (CaseGroupFile.CaseItem tc : file.cases()) {
                totalChecked++;
                String cap = tc.capability();
                JsonNode input = tc.input();

                switch (cap) {
                    case SyntaxCapabilities.SYNTAX_EXPRESSION -> {
                        String text = input.textValue();
                        DualOutcome<ExprNode> direct = DualOutcome.runDirect(lex -> ExpressionParser.parse(text, lex));
                        DualOutcome<ExprNode> viaCtx = DualOutcome.runViaCallContext(
                                registry,
                                input,
                                lex -> ExpressionParser.parse(text, lex)
                        );
                        assertThat(viaCtx)
                                .as("用例 %s (%s) 双路径结果应完全一致", tc.id(), cap)
                                .isEqualTo(direct);
                        if (direct.value() != null) {
                            assertThat(SyntaxFormatter.formatExpression(direct.value())).isEqualTo(text);
                        }
                    }
                    case SyntaxCapabilities.SYNTAX_ARG_VALUE -> {
                        String text = input.textValue();
                        DualOutcome<ValueNode> direct = DualOutcome.runDirect(lex -> ValueParser.parseArgValue(text, lex));
                        DualOutcome<ValueNode> viaCtx = DualOutcome.runViaCallContext(
                                registry,
                                input,
                                lex -> ValueParser.parseArgValue(text, lex)
                        );
                        assertThat(viaCtx)
                                .as("用例 %s (%s) 双路径结果应完全一致", tc.id(), cap)
                                .isEqualTo(direct);
                        if (direct.value() != null) {
                            assertThat(SyntaxFormatter.formatValue(direct.value())).isEqualTo(text);
                        }
                    }
                    case SyntaxCapabilities.SYNTAX_EXPAND_SHORTHAND -> {
                        String field = input.get("field").textValue();
                        String text = input.get("text").textValue();
                        DualOutcome<String> direct = DualOutcome.runDirect(
                                lex -> ShorthandExpander.expand(field, text, lex)
                        );
                        DualOutcome<String> viaCtx = DualOutcome.runViaCallContext(
                                registry,
                                input,
                                lex -> ShorthandExpander.expand(field, text, lex)
                        );
                        assertThat(viaCtx)
                                .as("用例 %s (%s) 双路径结果应完全一致", tc.id(), cap)
                                .isEqualTo(direct);
                    }
                    case SyntaxCapabilities.SYNTAX_TEMPLATE -> {
                        String sentence = input.textValue();
                        DualOutcome<Template> direct = DualOutcome.runDirect(lex -> TemplateParser.parse(sentence, lex));
                        DualOutcome<Template> viaCtx = DualOutcome.runViaCallContext(
                                registry,
                                input,
                                lex -> TemplateParser.parse(sentence, lex)
                        );
                        assertThat(viaCtx)
                                .as("用例 %s (%s) 双路径结果应完全一致", tc.id(), cap)
                                .isEqualTo(direct);
                        if (direct.value() != null) {
                            assertThat(SyntaxFormatter.formatTemplate(direct.value())).isEqualTo(sentence);
                        }
                    }
                    case SyntaxCapabilities.SYNTAX_TEMPLATE_DISPLAY -> {
                        String sentence = input.get("sentence").textValue();
                        Map<String, String> names = new LinkedHashMap<>();
                        for (Map.Entry<String, JsonNode> entry : input.get("names").properties()) {
                            names.put(entry.getKey(), entry.getValue().textValue());
                        }
                        DualOutcome<String> direct = DualOutcome.runDirect(
                                lex -> TemplateParser.display(sentence, names, lex)
                        );
                        DualOutcome<String> viaCtx = DualOutcome.runViaCallContext(
                                registry,
                                input,
                                lex -> TemplateParser.display(sentence, names, lex)
                        );
                        assertThat(viaCtx)
                                .as("用例 %s (%s) 双路径结果应完全一致", tc.id(), cap)
                                .isEqualTo(direct);
                    }
                    default -> throw new AssertionError("未知的句法能力: " + cap);
                }
            }
        }
        assertThat(totalChecked).isPositive();
    }

    @Test
    void dualPathParityAndVerbatimRoundtripAcrossAllThreeSamplePackages() {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        List<String> sampleFiles = List.of("builtin.json", "samples.json", "goal.json");
        int checkedCount = 0;

        for (String fileName : sampleFiles) {
            TypePackage pkg = TypePackageReader.read(SampleFiles.readSampleBytes(fileName));
            for (CompositeTypeDef type : pkg.types()) {
                String typeLabel = fileName + ":" + type.identifier().format();

                // 1. 定义句
                checkedCount++;
                String sentence = type.sentence();
                DualOutcome<Template> directTmpl = DualOutcome.runDirect(lex -> TemplateParser.parse(sentence, lex));
                DualOutcome<Template> ctxTmpl = DualOutcome.runViaCallContext(
                        registry,
                        NF.textNode(sentence),
                        lex -> TemplateParser.parse(sentence, lex)
                );
                assertThat(directTmpl.errorCode()).isNull();
                assertThat(ctxTmpl).as("%s 定义句双路径语法树应一致", typeLabel).isEqualTo(directTmpl);
                assertThat(SyntaxFormatter.formatTemplate(directTmpl.value())).isEqualTo(sentence);

                // 2. 类型校验中的表达式
                for (CheckDef tc : type.typeChecks()) {
                    if (tc.form() == CheckForm.EXPRESSION) {
                        checkedCount++;
                        assertExpressionDualParityAndRoundtrip(registry, typeLabel, tc.content());
                    }
                }

                // 3. 字段上的表达式校验与传参的值
                for (FieldDef field : type.fields()) {
                    String fieldLabel = typeLabel + "#" + field.identifier().format();
                    for (CheckDef fc : field.fieldChecks()) {
                        if (fc.form() == CheckForm.EXPRESSION) {
                            checkedCount++;
                            assertExpressionDualParityAndRoundtrip(registry, fieldLabel, fc.content());
                        }
                    }
                    for (ArgumentDef arg : field.arguments()) {
                        checkedCount++;
                        String rawVal = arg.value();
                        DualOutcome<ValueNode> directVal = DualOutcome.runDirect(
                                lex -> ValueParser.parseArgValue(rawVal, lex)
                        );
                        DualOutcome<ValueNode> ctxVal = DualOutcome.runViaCallContext(
                                registry,
                                NF.textNode(rawVal),
                                lex -> ValueParser.parseArgValue(rawVal, lex)
                        );
                        assertThat(directVal.errorCode()).isNull();
                        assertThat(ctxVal).as("%s 传参值双路径语法树应一致", fieldLabel).isEqualTo(directVal);
                        assertThat(SyntaxFormatter.formatValue(directVal.value())).isEqualTo(rawVal);
                    }
                }
            }
        }

        // 三份交换格式样例中共有 86 处定义句、表达式与传参值
        assertThat(checkedCount).isGreaterThanOrEqualTo(86);
    }

    @Test
    void callContextPathMakesExactlyOneLowerCallPerValueWithoutSpeculativeProbes() {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 1. 九种单值形态经 syntax.arg_value 调用：每个单段值只产生 1 个下层调用结点，且该下层调用返回 ok
        Map<String, String> singleCallValues = new LinkedHashMap<>();
        singleCallValues.put("{due}", "lex.identifier");
        singleCallValues.put("{$budget}", "lex.identifier");
        singleCallValues.put("def/goal/milestone@1", "lex.type");
        singleCallValues.put("def/core/number", "lex.type");
        singleCallValues.put("42.5", "lex.literal");
        singleCallValues.put("是", "lex.literal");
        singleCallValues.put("\"含 等于 且 (括号) 与 {花括号} 的文字\"", "lex.literal");
        singleCallValues.put("2026-12-31 18:00", "lex.literal");
        singleCallValues.put("2026-01-01 09:00 ~ 2026-12-31 18:00", "lex.literal");
        singleCallValues.put("\"立项\" 后 30 天", "lex.literal");
        singleCallValues.put("{\"研发\", \"产品\"}", "lex.literal");

        for (Map.Entry<String, String> entry : singleCallValues.entrySet()) {
            CallContext ctx = registry.newCallContext();
            JsonNode out = ctx.call(SyntaxCapabilities.SYNTAX_ARG_VALUE, NF.textNode(entry.getKey()));
            assertThat(out.has("ok")).as("值 %s 应解析成功", entry.getKey()).isTrue();

            CallTraceNode root = ctx.rootTrace();
            assertThat(root.capability()).isEqualTo(SyntaxCapabilities.SYNTAX_ARG_VALUE);
            assertThat(root.children())
                    .as("值 %s 只应调用一次下层能力，不得有试探性调用", entry.getKey())
                    .hasSize(1);
            CallTraceNode child = root.children().get(0);
            assertThat(child.capability()).isEqualTo(entry.getValue());
            assertThat(child.exception()).isNull();
            assertThat(child.output().has("ok")).isTrue();
        }

        // 2. 多段路径名字 {team.lead}：按路径段顺序各调用一次 lex.identifier，不尝试集合或类型
        CallContext pathCtx = registry.newCallContext();
        JsonNode pathOut = pathCtx.call(SyntaxCapabilities.SYNTAX_ARG_VALUE, NF.textNode("{team.lead}"));
        assertThat(pathOut.has("ok")).isTrue();
        assertThat(pathCtx.rootTrace().children())
                .extracting(CallTraceNode::capability)
                .containsExactly("lex.identifier", "lex.identifier");

        // 3. 复合表达式：左值时间段 + 右值相对时间，只产生 1 次 lex.identifier 与 1 次 lex.literal(relative_time)
        CallContext exprCtx = registry.newCallContext();
        JsonNode exprOut = exprCtx.call(
                SyntaxCapabilities.SYNTAX_EXPRESSION,
                NF.textNode("{due} 不高于 \"立项\" 后 30 天")
        );
        assertThat(exprOut.has("ok")).isTrue();
        List<CallTraceNode> exprChildren = exprCtx.rootTrace().children();
        assertThat(exprChildren)
                .extracting(CallTraceNode::capability)
                .containsExactly("lex.identifier", "lex.literal");
        assertThat(exprChildren.get(1).input().get("kind").textValue()).isEqualTo("relative_time");

        // 4. 三层调用链：syntax.expand_shorthand -> lex.identifier + (syntax.arg_value -> lex.literal)
        CallContext shortCtx = registry.newCallContext();
        ObjectNode shortIn = NF.objectNode();
        shortIn.put("field", "status");
        shortIn.put("text", "属于 {\"进行中\", \"已完成\"}");
        JsonNode shortOut = shortCtx.call(SyntaxCapabilities.SYNTAX_EXPAND_SHORTHAND, shortIn);
        assertThat(shortOut.path("ok").path("text").textValue())
                .isEqualTo("{status} 属于 {\"进行中\", \"已完成\"}");
        assertThat(shortCtx.rootTrace().children())
                .extracting(CallTraceNode::capability)
                .containsExactly("lex.identifier", "syntax.arg_value");
        assertThat(shortCtx.rootTrace().children().get(1).children())
                .extracting(CallTraceNode::capability)
                .containsExactly("lex.literal");

        // 5. 三层调用链：syntax.template_display -> syntax.template -> lex.identifier
        CallContext dispCtx = registry.newCallContext();
        ObjectNode dispIn = NF.objectNode();
        dispIn.put("sentence", "{owner}负责[，限期{due} | ，不限期]。");
        ObjectNode namesNode = NF.objectNode();
        namesNode.put("owner", "负责人");
        namesNode.put("due", "到期日");
        dispIn.set("names", namesNode);
        JsonNode dispOut = dispCtx.call(SyntaxCapabilities.SYNTAX_TEMPLATE_DISPLAY, dispIn);
        assertThat(dispOut.path("ok").path("text").textValue())
                .isEqualTo("{负责人}负责[，限期{到期日} | ，不限期]。");
        assertThat(dispCtx.rootTrace().children())
                .extracting(CallTraceNode::capability)
                .containsExactly("syntax.template");
        assertThat(dispCtx.rootTrace().children().get(0).children())
                .extracting(CallTraceNode::capability)
                .containsExactly("lex.identifier", "lex.identifier");
    }

    @Test
    void precedenceFlatteningGroupPreservationAndTemplateWhitespaceRules() {
        // 1. 优先级：非 > 且 > 或
        String raw = "非 {a} 为空 且 {b} 等于 1 或 {c} 等于 2";
        ExprNode parsed = ExpressionParser.parse(raw);
        assertThat(parsed).isInstanceOf(ExprNode.OrExpr.class);
        ExprNode.OrExpr orExpr = (ExprNode.OrExpr) parsed;
        assertThat(orExpr.operands()).hasSize(2);
        assertThat(orExpr.operands().get(0)).isInstanceOf(ExprNode.AndExpr.class);
        ExprNode.AndExpr andExpr = (ExprNode.AndExpr) orExpr.operands().get(0);
        assertThat(andExpr.operands().get(0)).isInstanceOf(ExprNode.NotExpr.class);
        assertThat(SyntaxFormatter.formatExpression(parsed)).isEqualTo(raw);

        // 2. 加括号的同种运算保留 GroupExpr，不与外层扁平合并
        String grouped = "({a} 等于 1 且 {b} 等于 2) 且 {c} 等于 3";
        ExprNode groupedAst = ExpressionParser.parse(grouped);
        assertThat(groupedAst).isInstanceOf(ExprNode.AndExpr.class);
        ExprNode.AndExpr outerAnd = (ExprNode.AndExpr) groupedAst;
        assertThat(outerAnd.operands()).hasSize(2);
        assertThat(outerAnd.operands().get(0)).isInstanceOf(ExprNode.GroupExpr.class);
        assertThat(SyntaxFormatter.formatExpression(groupedAst)).isEqualTo(grouped);

        // 3. 定义句拦截不换行空格与段落分隔符控制字符
        assertThatThrownBy(() -> TemplateParser.parse("\u00a0{a}"))
                .isInstanceOf(SyntaxException.class)
                .extracting(e -> ((SyntaxException) e).code())
                .isEqualTo(SyntaxErrorCode.TEMPLATE_INVALID);
        assertThatThrownBy(() -> TemplateParser.parse("{a}\u2029{b}"))
                .isInstanceOf(SyntaxException.class)
                .extracting(e -> ((SyntaxException) e).code())
                .isEqualTo(SyntaxErrorCode.TEMPLATE_INVALID);
    }

    private static void assertExpressionDualParityAndRoundtrip(
            CapabilityRegistry registry,
            String label,
            String exprText
    ) {
        DualOutcome<ExprNode> directExpr = DualOutcome.runDirect(lex -> ExpressionParser.parse(exprText, lex));
        DualOutcome<ExprNode> ctxExpr = DualOutcome.runViaCallContext(
                registry,
                NF.textNode(exprText),
                lex -> ExpressionParser.parse(exprText, lex)
        );
        assertThat(directExpr.errorCode()).isNull();
        assertThat(ctxExpr).as("%s 表达式双路径语法树应一致", label).isEqualTo(directExpr);
        assertThat(SyntaxFormatter.formatExpression(directExpr.value())).isEqualTo(exprText);
    }

    private static CapabilityRegistry buildProbeRegistry(
            CapabilityRegistry baseRegistry,
            me.mzj.baton.lang.capability.CapabilityHandler probeHandler
    ) {
        CapabilityRegistry.Builder b = CapabilityRegistry.builder();
        for (me.mzj.baton.lang.capability.RegisteredCapability cap : baseRegistry.all()) {
            b.register(cap);
        }
        b.register(new me.mzj.baton.lang.capability.RegisteredCapability(
                me.mzj.baton.lang.capability.CapabilityLayer.SYNTAX,
                "probe.parent",
                "测试父栈",
                me.mzj.baton.lang.capability.InputFormat.JSON,
                "测试父栈",
                List.of("TC-PROBE"),
                probeHandler,
                null
        ));
        return b.build();
    }
}
