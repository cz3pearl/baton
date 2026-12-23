package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.eval.EvalEnvironment;
import me.mzj.baton.lang.eval.EvalErrorCode;
import me.mzj.baton.lang.eval.EvalException;
import me.mzj.baton.lang.eval.EvalResult;
import me.mzj.baton.lang.eval.ExpressionEvaluator;
import me.mzj.baton.lang.syntax.ExprNode;

import java.util.List;
import java.util.Objects;

/**
 * 验证台第 6 层（运行原子）步骤 4.3 无状态表达式四值求值能力 {@code eval.expression} 的 JSON 适配与跨层调用链衔接
 * （{@code docs/tests/README.md} 三、8，规范五、6，{@code DEC-20261220-01}）。
 */
public final class EvalCapabilities {

    public static final String EVAL_EXPRESSION = "eval.expression";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private EvalCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_ATOM,
                EVAL_EXPRESSION,
                "表达式四值求值",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、8（{\"result\": \"成立\"|\"不成立\"|\"不清楚\"|\"因空不成立\", \"passed\": true|false}，或 FORMAT_* / EXPRESSION_INVALID / EVAL_BINDING_INVALID / EVAL_NAME_UNRESOLVED / EVAL_TYPE_INVALID / EVAL_PENDING_TYPE_INCOMPATIBLE）",
                List.of("TC-EVAL"),
                EvalCapabilities::runExpression,
                null,
                null,
                null,
                null
        ));
    }

    private static JsonNode runExpression(JsonNode input, CallContext ctx) {
        try {
            // 第 0 层、第 1 层及第 2 层顶层标量检查（非字符串 expression 直接返回 FORMAT_VALUE_INVALID，不调用下层句法能力）
            ExpressionEvaluator.ValidatedRequest req = ExpressionEvaluator.validateTopLevelInput(input);

            // 第 2a 步：经 CallContext 调用第 2 层 syntax.expression，自动记录 eval.expression -> syntax.expression -> lex.* 调用链
            JsonNode syntaxRes = ctx.call(SyntaxCapabilities.SYNTAX_EXPRESSION, NF.textNode(req.expressionText()));
            if (syntaxRes.has("error")) {
                return errorEnvelope(EvalErrorCode.EXPRESSION_INVALID);
            }
            if (!syntaxRes.has("ok")) {
                throw new IllegalStateException("下层 syntax.expression 返回了意外结构: " + syntaxRes);
            }
            ExprNode ast = SyntaxCapabilities.exprNodeFromJson(syntaxRes.get("ok"));

            // 第 2b 步：构建并全量校验求值环境（types / dynamic_types / bindings / self_field）
            EvalEnvironment env = EvalEnvironment.fromJson(
                    req.typesNode(),
                    req.dynamicTypesNode(),
                    req.bindingsNode(),
                    req.selfField()
            );

            // 第 2c 步（S11 / 静态 S12）与第 3 步（四值求值及运行时取值待定类型相容性核对）
            EvalResult res = ExpressionEvaluator.evaluate(ast, env);

            ObjectNode ok = NF.objectNode();
            ok.put("result", res.label());
            ok.put("passed", res.passed());
            ObjectNode root = NF.objectNode();
            root.set("ok", ok);
            return root;
        } catch (EvalException ex) {
            return errorEnvelope(ex.code());
        }
    }

    private static ObjectNode errorEnvelope(EvalErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }
}
