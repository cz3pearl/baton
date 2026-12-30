package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallResult;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.ai.state.AiStateExpectation;
import me.mzj.baton.lang.ai.state.AiStateExporter;
import me.mzj.baton.lang.ai.state.AiStateSeeder;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityHandler;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxDatabaseProvider;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.library.state.StateRejectedException;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 验证台第 6 层（运行原子）步骤 4.5 AI 调用框架、假 AI 脚本与留痕缓存能力的 JSON 适配（{@code docs/tests/README.md} 三、8）：
 * {@code ai.validate_script}、{@code ai.call}、{@code ai.call_sequence}。
 * <p>
 * {@code ai.validate_script} 为无状态能力（顶层传 {@code "state"} 报 {@code FORMAT_KEY_UNKNOWN}）；
 * {@code ai.call} 与 {@code ai.call_sequence} 为有状态能力，严格按第 0–3 层及同层参数检查优先级运行，每次调用在独立沙盒库中经
 * {@link AiStateSeeder} 预置或空库读回核对 {@code before} 状态、执行能力、导出 {@code after} 状态并触发
 * {@link AiStateExpectation} 后状态与输出固定键序核对；{@code mvn test}、验证台与 {@code @Tag("mysql")} 真实临时库共用同一路径。
 */
public final class AiCapabilities {

    public static final String VALIDATE_SCRIPT = "ai.validate_script";
    public static final String CALL = "ai.call";
    public static final String CALL_SEQUENCE = "ai.call_sequence";

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = AiStateExpectation.STATE_ATTACHMENT;

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    public static final String AI_GROUP = "TC-AI";
    public static final String RUN_LOOKUP_GROUP = "TC-RUN-LOOKUP";
    public static final String RUN_GUIDE_GROUP = "TC-RUN-GUIDE";
    public static final String RUN_IMPACT_GROUP = "TC-RUN-IMPACT";

    private AiCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_ATOM,
                VALIDATE_SCRIPT,
                "假 AI 脚本格式校验与规范化",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、8（{\"format\": \"baton-fake-ai/1\", \"step_count\": K, \"total_slots\": M, \"steps\": [<规范化步骤>…]}，或 FORMAT_UNSUPPORTED / FORMAT_STRUCTURE_INVALID / FORMAT_KEY_UNKNOWN / FORMAT_KEY_MISSING / FORMAT_VALUE_INVALID）",
                List.of(AI_GROUP),
                AiCapabilities::runValidateScript,
                null,
                null,
                null,
                null
        ));

        registerStateful(
                builder,
                provider,
                CALL,
                "单次 AI 调用（含去实例标识缓存复用与留痕）",
                List.of(AI_GROUP, RUN_LOOKUP_GROUP, RUN_GUIDE_GROUP, RUN_IMPACT_GROUP),
                "见 docs/tests/README.md 三、8（{\"call_kind\": …, \"model_instance\": …, \"prompt_version\": …, \"fingerprint\": \"<64位hex>\", \"cache_hit\": bool, \"output\": <规范化输出>}，或 FORMAT_* / EXECUTION_ID_INVALID / INSTANCE_POSITION_INVALID / AI_CALL_KIND_UNSUPPORTED / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID）"
        );
        registerStateful(
                builder,
                provider,
                CALL_SEQUENCE,
                "连续 AI 调用序列（脚本按序消费、重试与缓存留痕）",
                List.of(AI_GROUP, RUN_LOOKUP_GROUP, RUN_GUIDE_GROUP, RUN_IMPACT_GROUP),
                "见 docs/tests/README.md 三、8（{\"results\": [<AiCallResult>…]}，或 FORMAT_* / EXECUTION_ID_INVALID / INSTANCE_POSITION_INVALID / AI_CALL_KIND_UNSUPPORTED / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID）"
        );
    }

    private static void registerStateful(
            CapabilityRegistry.Builder builder,
            SandboxDatabaseProvider provider,
            String name,
            String title,
            List<String> groups,
            String outputDescription
    ) {
        CapabilityHandler handler = (input, ctx) -> runStateful(name, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_ATOM,
                name,
                title,
                InputFormat.JSON,
                outputDescription,
                groups,
                handler,
                null,
                null,
                null,
                AiStateExpectation.forCapability(name)
        ));
    }

    private static JsonNode runValidateScript(JsonNode input, CallContext ctx) {
        // 第 0 层：顶层非 JSON 对象直接返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            return error(AiErrorCode.FORMAT_STRUCTURE_INVALID);
        }
        try {
            FakeAiScript validated = FakeAiScriptValidator.validateCapabilityInput(input);
            return okPayload(validated.toCanonicalJson());
        } catch (AiException ex) {
            return error(ex.code());
        }
    }

    private static JsonNode runStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层 input 不是 JSON 对象 -> 不抛 CapabilityInputException，挂空前后状态并返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = AiStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(AiErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：无论是否携带 "state" 键，统一经 AiStateSeeder.seed 校验预置（或空库读回核对）并取得 before 快照
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = AiStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response = executeStateful(capability, body, hasState, new AiRuntimeService(ds));
            ObjectNode after = AiStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode executeStateful(
            String capability,
            ObjectNode body,
            boolean hasState,
            AiRuntimeService service
    ) {
        try {
            return switch (capability) {
                case CALL -> okPayload(service.callFromJson(body, hasState).toJson());
                case CALL_SEQUENCE -> okPayload(
                        AiStateExporter.toCallSequenceResultJson(service.callSequenceFromJson(body, hasState))
                );
                default -> throw new IllegalArgumentException("未知的第 6 层有状态 AI 能力: " + capability);
            };
        } catch (AiException ex) {
            return error(ex.code());
        }
    }

    private static void attachStates(CallContext ctx, JsonNode before, JsonNode after) {
        ObjectNode states = NF.objectNode();
        states.set("before", before);
        states.set("after", after);
        ctx.attach(STATE_ATTACHMENT, states);
    }

    private static ObjectNode okPayload(ObjectNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode error(AiErrorCode code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code.name());
        return root;
    }
}
