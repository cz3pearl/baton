package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityHandler;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxDatabaseProvider;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.run.AnswerRunResult;
import me.mzj.baton.lang.run.ConfirmMissingTempResult;
import me.mzj.baton.lang.run.ExecutionStateSnapshot;
import me.mzj.baton.lang.run.MarkMissingTempResult;
import me.mzj.baton.lang.run.RawDocInput;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.run.RunExecuteResult;
import me.mzj.baton.lang.run.RunRuntimeService;
import me.mzj.baton.lang.run.SkeletonRunResult;
import me.mzj.baton.lang.run.StepScript;
import me.mzj.baton.lang.run.StepScriptValidator;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.run.state.ReconStateExpectation;
import me.mzj.baton.lang.run.state.ReconStateExporter;
import me.mzj.baton.lang.run.state.ReconStateSeeder;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExporter;
import me.mzj.baton.lang.run.state.RunStateSeeder;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 验证台第 8 层（{@code 8 实例与环节}，{@link CapabilityLayer#INSTANCE_AND_STAGE}）执行器能力 JSON 适配
 * （{@code docs/tests/README.md} 三、9）：
 * <ul>
 *   <li>步骤 5.1 骨架能力（第 A 级运行态，关联 {@code TC-RUN-EXEC}）：
 *       {@code run.start_skeleton}、{@code run.resume_skeleton}、{@code run.get_state}；</li>
 *   <li>步骤 5.8 阶段 5 闭环能力（第 C 级运行态，关联 {@code TC-RUN-RECON}）：
 *       {@code run.execute}、{@code run.resume}。</li>
 * </ul>
 */
public final class RunCapabilities {

    public static final String START_SKELETON = RunErrorCode.CAP_START_SKELETON;
    public static final String RESUME_SKELETON = RunErrorCode.CAP_RESUME_SKELETON;
    public static final String GET_STATE = RunErrorCode.CAP_GET_STATE;
    public static final String EXECUTE = RunErrorCode.CAP_EXECUTE;
    public static final String RESUME = RunErrorCode.CAP_RESUME;
    public static final String ANSWER_LOCAL = RunErrorCode.CAP_ANSWER_LOCAL;
    public static final String MARK_MISSING_TEMP = RunErrorCode.CAP_MARK_MISSING_TEMP;
    public static final String ANSWER_WITH_IMPACT = RunErrorCode.CAP_ANSWER_WITH_IMPACT;
    public static final String CONFIRM_MISSING_TEMP = RunErrorCode.CAP_CONFIRM_MISSING_TEMP;

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = RunStateExpectation.STATE_ATTACHMENT;

    public static final String RUN_EXEC_GROUP = "TC-RUN-EXEC";
    public static final String RUN_RECON_GROUP = "TC-RUN-RECON";
    public static final String RUN_LOOKUP_GROUP = "TC-RUN-LOOKUP";
    public static final String RUN_GUIDE_GROUP = "TC-RUN-GUIDE";
    public static final String RUN_IMPACT_GROUP = "TC-RUN-IMPACT";
    public static final String RUN_END_GROUP = "TC-RUN-END";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> START_ALLOWED_KEYS = Set.of(
            "execution_id",
            "raw_docs",
            "materials",
            "step_script"
    );

    private static final Set<String> EXECUTE_ALLOWED_KEYS = Set.of(
            "execution_id",
            "raw_docs",
            "materials",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final Set<String> RAW_DOC_OBJECT_ALLOWED_KEYS = Set.of(
            "content",
            "source"
    );

    private RunCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider provider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(provider, "provider");

        registerStateful(
                builder,
                provider,
                START_SKELETON,
                "启动骨架执行并按执行计划逐字段推进",
                List.of(RUN_EXEC_GROUP),
                "见 docs/tests/README.md 三、9（{\"execution\": …, \"root_instance_id\": …, \"advanced_fields\": […], \"instances\": […], \"problems\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / MATERIAL_CONTENT_EMPTY / STEP_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ENTRY_PARAMS_UNBOUND / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS / STEP_SCRIPT_NO_MATCH / STORAGE_CONFLICT）"
        );
        registerStateful(
                builder,
                provider,
                RESUME_SKELETON,
                "从中断处继续推进骨架执行",
                List.of(RUN_EXEC_GROUP),
                "见 docs/tests/README.md 三、9（{\"execution\": …, \"root_instance_id\": …, \"advanced_fields\": […], \"instances\": […], \"problems\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / STEP_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / STEP_SCRIPT_NO_MATCH / STORAGE_CONFLICT）"
        );
        registerStateful(
                builder,
                provider,
                GET_STATE,
                "读取单次执行的全量运行态快照",
                List.of(RUN_EXEC_GROUP),
                "见 docs/tests/README.md 三、9（{\"execution\": …, \"root_instance_id\"?: …, \"instances\": […], \"problems\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / EXECUTION_NOT_FOUND）"
        );
        registerReconStateful(
                builder,
                provider,
                EXECUTE,
                "启动阶段 5 单环节两阶段闭环执行",
                List.of(RUN_RECON_GROUP, RUN_LOOKUP_GROUP, RUN_END_GROUP),
                "见 docs/tests/README.md 三、9（{\"execution\": …, \"root_instance_id\": …, \"rendered_root\": …, \"instances\": […], \"problems\": […], \"unassigned\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / MATERIAL_POSITION_INVALID / MATERIAL_CONTENT_EMPTY / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ENTRY_PARAMS_UNBOUND / MATERIAL_DOC_NOT_FOUND / MATERIAL_RANGE_OUT_OF_BOUNDS / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）"
        );
        registerReconStateful(
                builder,
                provider,
                RESUME,
                "从暂停现场增量解锁恢复阶段 5 执行",
                List.of(RUN_RECON_GROUP, RUN_LOOKUP_GROUP, RUN_END_GROUP),
                "见 docs/tests/README.md 三、9（{\"execution\": …, \"root_instance_id\": …, \"rendered_root\": …, \"instances\": […], \"problems\": […], \"unassigned\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）"
        );
        registerGuideStateful(
                builder,
                provider,
                ANSWER_LOCAL,
                "用户补充回答登记素材与 DEFAULT_LOCAL 人工注解并默认从本实例重新生成",
                List.of(RUN_GUIDE_GROUP, RUN_END_GROUP),
                "见 docs/tests/README.md 三、10（{\"execution\": …, \"annotation\": …, \"root_instance_id\": …, \"rendered_root\": …, \"instances\": […], \"problems\": […], \"unassigned\": […], \"annotations\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_ID_INVALID / IDENTIFIER_INVALID / MATERIAL_CONTENT_EMPTY / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / NO_GUIDANCE_PENDING / PROBLEM_NOT_FOUND / PROBLEM_NOT_AWAITING_GUIDE / FIELD_NOT_DECLARED / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）"
        );
        registerGuideStateful(
                builder,
                provider,
                MARK_MISSING_TEMP,
                "给不出时将待引导问题整单记为暂缺并执行全树依赖级联",
                List.of(RUN_GUIDE_GROUP, RUN_END_GROUP),
                "见 docs/tests/README.md 三、10（{\"execution\": …, \"problem\": …, \"missing_fields\": […], \"deferred_checks\": […], \"root_instance_id\": …, \"rendered_root\": …, \"instances\": […], \"problems\": […], \"unassigned\": […], \"annotations\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_ID_INVALID / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / NO_GUIDANCE_PENDING / PROBLEM_NOT_FOUND / PROBLEM_NOT_AWAITING_GUIDE / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）"
        );
        registerGuideStateful(
                builder,
                provider,
                ANSWER_WITH_IMPACT,
                "用户补充回答登记素材与影响范围判定注解并从判定起点向下重新生成",
                List.of(RUN_IMPACT_GROUP, RUN_END_GROUP),
                "见 docs/tests/README.md 三、10（{\"execution\": …, \"annotation\": …, \"root_instance_id\": …, \"rendered_root\": …, \"instances\": […], \"problems\": […], \"unassigned\": […], \"annotations\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / PROBLEM_ID_INVALID / IDENTIFIER_INVALID / MATERIAL_CONTENT_EMPTY / FAKE_AI_SCRIPT_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / NO_GUIDANCE_PENDING / PROBLEM_NOT_FOUND / PROBLEM_NOT_AWAITING_GUIDE / FIELD_NOT_DECLARED / MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED / FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT）"
        );
        registerGuideStateful(
                builder,
                provider,
                CONFIRM_MISSING_TEMP,
                "暂缺字段与暂缓校验人工确认结束",
                List.of(RUN_END_GROUP),
                "见 docs/tests/README.md 三、10（{\"execution\": …, \"decision\": …, \"confirmed_missing_fields\": […], \"confirmed_deferred_checks\": […], \"root_instance_id\": …, \"rendered_root\": …, \"instances\": […], \"problems\": […], \"unassigned\": […], \"annotations\": […]}，或 FORMAT_* / EXECUTION_ID_INVALID / INSTANCE_POSITION_INVALID / DEF_POSITION_INVALID / EXECUTION_NOT_FOUND / PLAN_NOT_FOUND / EXECUTION_STATE_INVALID / ROOT_INSTANCE_NOT_FOUND / MISSING_CONFIRMATION_STALE）"
        );
    }

    private static void registerGuideStateful(
            CapabilityRegistry.Builder builder,
            SandboxDatabaseProvider provider,
            String name,
            String title,
            List<String> groups,
            String outputDescription
    ) {
        CapabilityHandler handler = (input, ctx) -> runGuideStateful(name, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.INSTANCE_AND_STAGE,
                name,
                title,
                InputFormat.JSON,
                outputDescription,
                groups,
                handler,
                null,
                null,
                null,
                GuideStateExpectation.forCapability(name)
        ));
    }

    private static void registerReconStateful(
            CapabilityRegistry.Builder builder,
            SandboxDatabaseProvider provider,
            String name,
            String title,
            List<String> groups,
            String outputDescription
    ) {
        CapabilityHandler handler = (input, ctx) -> runReconStateful(name, input, ctx, provider);
        builder.register(new RegisteredCapability(
                CapabilityLayer.INSTANCE_AND_STAGE,
                name,
                title,
                InputFormat.JSON,
                outputDescription,
                groups,
                handler,
                null,
                null,
                null,
                ReconStateExpectation.forCapability(name)
        ));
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
        PostStateVerifier verifier = (input, response, attachments) ->
                RunCapabilities.verifyPostState(name, input, response, attachments);
        builder.register(new RegisteredCapability(
                CapabilityLayer.INSTANCE_AND_STAGE,
                name,
                title,
                InputFormat.JSON,
                outputDescription,
                groups,
                handler,
                null,
                null,
                null,
                verifier
        ));
    }

    private static JsonNode runStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层 input 不是 JSON 对象 -> 不装入 state，挂空前后状态快照，返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = RunStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(capability, RunErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：装入前置 state（或空库核对）并执行阶段 5 跨表一致性约束
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = RunStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeStateful(capability, body, hasState, new RunRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = RunStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode runReconStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        // 第 0 层（1）：顶层 input 不是 JSON 对象 -> 不装入 state，挂第 C 级 10 键空前后状态快照，返回 FORMAT_STRUCTURE_INVALID
        if (input == null || !input.isObject()) {
            ObjectNode empty = ReconStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(capability, RunErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        // 第 0 层（2）：装入第 C 级 11 键白名单前置 state 并执行跨表一致性约束
        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = ReconStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeReconStateful(capability, body, hasState, new RunRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = ReconStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode executeReconStateful(
            String capability,
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        try {
            return switch (capability) {
                case EXECUTE -> executeRunExecute(body, service);
                case RESUME -> executeRunResume(body, hasState, service);
                default -> throw new IllegalStateException("未知的第 8 层阶段 5 闭环能力: " + capability);
            };
        } catch (RunException ex) {
            return error(capability, ex.errorCode());
        }
    }

    private static JsonNode runGuideStateful(
            String capability,
            JsonNode input,
            CallContext ctx,
            SandboxDatabaseProvider provider
    ) {
        if (input == null || !input.isObject()) {
            ObjectNode empty = GuideStateExporter.emptyState();
            attachStates(ctx, empty, empty.deepCopy());
            return error(capability, RunErrorCode.FORMAT_STRUCTURE_INVALID);
        }

        boolean hasState = input.has("state");
        JsonNode stateNode = input.get("state");
        ObjectNode body = ((ObjectNode) input).deepCopy();
        body.remove("state");

        try (SandboxSession session = provider.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode before;
            try {
                before = GuideStateSeeder.seed(ds, stateNode, hasState, capability);
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
            }

            JsonNode response;
            try {
                response = executeGuideStateful(capability, body, hasState, new RunRuntimeService(ds));
            } catch (StateRejectedException ex) {
                throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
            }

            ObjectNode after = GuideStateExporter.read(ds);
            attachStates(ctx, before, after);
            return response;
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode executeGuideStateful(
            String capability,
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        try {
            return switch (capability) {
                case ANSWER_LOCAL -> executeRunAnswerLocal(body, hasState, service);
                case ANSWER_WITH_IMPACT -> executeRunAnswerWithImpact(body, hasState, service);
                case MARK_MISSING_TEMP -> executeRunMarkMissingTemp(body, hasState, service);
                case CONFIRM_MISSING_TEMP -> executeRunConfirmMissingTemp(body, hasState, service);
                default -> throw new IllegalStateException("未知的第 8 层第 D 级能力: " + capability);
            };
        } catch (RunException ex) {
            return error(capability, ex.errorCode());
        }
    }

    private record ParsedAnswerBody(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
    }

    private static ParsedAnswerBody parseAnswerBodyLayer1And2(ObjectNode body, boolean hasState) {
        // 第 1 层
        checkStandardBodyLayer1(
                body,
                List.of("execution_id", "question_text", "answer_text", "fake_ai"),
                Set.of("problem_id", "asking_field", "model_instance", "prompt_version"),
                hasState
        );

        // 第 2 层：① execution_id -> ② problem_id -> ③ asking_field & 配对 -> ④ question_text -> ⑤ answer_text -> ⑥ model/prompt -> ⑦ fake_ai
        String executionId = requireExecutionId(body.get("execution_id"));
        String problemId = parseOptionalProblemIdLayer2(body.get("problem_id"));
        String askingField = parseOptionalIdentifierLayer2(body.get("asking_field"));
        if (askingField != null && problemId == null) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "未指定 problem_id 时禁止单传 asking_field");
        }
        String questionText = parseQuestionTextLayer2(body.get("question_text"));
        String answerText = parseAnswerTextLayer2(body.get("answer_text"));
        String modelInstance = parseModelInstanceLayer2(body.get("model_instance"));
        String promptVersion = parsePromptVersionLayer2(body.get("prompt_version"));
        FakeAiScript fakeAiScript = parseFakeAiLayer2(body.get("fake_ai"));

        return new ParsedAnswerBody(
                executionId,
                problemId,
                askingField,
                questionText,
                answerText,
                modelInstance,
                promptVersion,
                fakeAiScript
        );
    }

    private static JsonNode executeRunAnswerLocal(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        ParsedAnswerBody parsed = parseAnswerBodyLayer1And2(body, hasState);
        AnswerRunResult result = service.answerLocal(
                parsed.executionId(),
                parsed.problemId(),
                parsed.askingField(),
                parsed.questionText(),
                parsed.answerText(),
                parsed.modelInstance(),
                parsed.promptVersion(),
                parsed.fakeAiScript()
        );
        return okPayload(GuideStateExporter.toAnswerRunResultJson(result));
    }

    private static JsonNode executeRunAnswerWithImpact(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        ParsedAnswerBody parsed = parseAnswerBodyLayer1And2(body, hasState);
        AnswerRunResult result = service.answerWithImpact(
                parsed.executionId(),
                parsed.problemId(),
                parsed.askingField(),
                parsed.questionText(),
                parsed.answerText(),
                parsed.modelInstance(),
                parsed.promptVersion(),
                parsed.fakeAiScript()
        );
        return okPayload(GuideStateExporter.toAnswerRunResultJson(result));
    }

    private static JsonNode executeRunMarkMissingTemp(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        // 第 1 层
        checkStandardBodyLayer1(
                body,
                List.of("execution_id", "provided_by", "provide_when", "fake_ai"),
                Set.of("problem_id", "model_instance", "prompt_version"),
                hasState
        );

        // 第 2 层：① execution_id -> ② problem_id -> ③ provided_by / provide_when -> ④ model/prompt -> ⑤ fake_ai
        String executionId = requireExecutionId(body.get("execution_id"));
        String problemId = parseOptionalProblemIdLayer2(body.get("problem_id"));
        String providedBy = parsePlainTextNoQuotesLayer2(body.get("provided_by"), "provided_by");
        String provideWhen = parsePlainTextNoQuotesLayer2(body.get("provide_when"), "provide_when");
        RunRuntimeService.validateMissingMetaLayer2(providedBy, provideWhen);
        String modelInstance = parseModelInstanceLayer2(body.get("model_instance"));
        String promptVersion = parsePromptVersionLayer2(body.get("prompt_version"));
        FakeAiScript fakeAiScript = parseFakeAiLayer2(body.get("fake_ai"));

        MarkMissingTempResult result = service.markMissingTemp(
                executionId,
                problemId,
                providedBy,
                provideWhen,
                modelInstance,
                promptVersion,
                fakeAiScript
        );
        return okPayload(GuideStateExporter.toMarkMissingTempResultJson(result));
    }

    private static JsonNode executeRunConfirmMissingTemp(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        // 第 1 层：仅允许 expected_deferred_checks 为空数组 []（expected_missing_fields 不可为空数组）
        if (body.isEmpty()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "顶层请求对象不能为空");
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null || val.isNull() || (val.isObject() && val.isEmpty())) {
                throw new RunException(
                        RunErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null 或空对象: " + key
                );
            }
            if (val.isArray() && val.isEmpty() && !"expected_deferred_checks".equals(key)) {
                throw new RunException(
                        RunErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为空数组: " + key
                );
            }
        }
        List<String> reqKeys = List.of(
                "execution_id",
                "decision",
                "expected_missing_fields",
                "expected_deferred_checks"
        );
        if (!hasState && body.has("state")) {
            throw new RunException(RunErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: state");
        }
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!reqKeys.contains(key)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : reqKeys) {
            if (!body.has(req)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
            }
        }

        // 第 2 层：① execution_id -> ② decision -> ③ expected_missing_fields -> ④ expected_deferred_checks
        String executionId = requireExecutionId(body.get("execution_id"));

        JsonNode decisionNode = body.get("decision");
        if (decisionNode == null || !decisionNode.isTextual()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "decision 必须是字符串");
        }
        String decision = decisionNode.textValue();
        if (!"确认完成".equals(decision) && !"放弃".equals(decision)) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "decision 必须为 '确认完成' 或 '放弃'");
        }

        JsonNode mfNode = body.get("expected_missing_fields");
        if (mfNode == null || !mfNode.isArray()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "expected_missing_fields 必须是 JSON 数组");
        }
        List<String> expectedMissingFields = new ArrayList<>(mfNode.size());
        for (int i = 0; i < mfNode.size(); i++) {
            JsonNode elem = mfNode.get(i);
            if (elem == null || !elem.isTextual()) {
                throw new RunException(
                        RunErrorCode.INSTANCE_POSITION_INVALID,
                        "expected_missing_fields[" + i + "] 必须是实例位置字符串"
                );
            }
            expectedMissingFields.add(elem.textValue());
        }
        RunRuntimeService.validateConfirmMissingTempLayer2Args(
                executionId,
                decision,
                expectedMissingFields,
                List.of()
        );

        JsonNode dcNode = body.get("expected_deferred_checks");
        if (dcNode == null || !dcNode.isArray()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "expected_deferred_checks 必须是 JSON 数组");
        }
        List<String> expectedDeferredChecks = new ArrayList<>(dcNode.size());
        for (int i = 0; i < dcNode.size(); i++) {
            JsonNode elem = dcNode.get(i);
            if (elem == null || !elem.isTextual()) {
                throw new RunException(
                        RunErrorCode.DEF_POSITION_INVALID,
                        "expected_deferred_checks[" + i + "] 必须是定义位置字符串"
                );
            }
            expectedDeferredChecks.add(elem.textValue());
        }
        RunRuntimeService.validateConfirmMissingTempLayer2Args(
                executionId,
                decision,
                expectedMissingFields,
                expectedDeferredChecks
        );

        // 第 3 层
        ConfirmMissingTempResult result = service.confirmMissingTemp(
                executionId,
                decision,
                expectedMissingFields,
                expectedDeferredChecks
        );
        return okPayload(GuideStateExporter.toConfirmMissingTempResultJson(result));
    }

    private static JsonNode executeRunExecute(ObjectNode body, RunRuntimeService service) {
        // 第 1 层
        checkStartBodyLayer1(body, EXECUTE_ALLOWED_KEYS, List.of("execution_id", "fake_ai"));

        // 第 2 层：① execution_id -> ② raw_docs 或 materials -> ③ model_instance / prompt_version -> ④ fake_ai
        String executionId = requireExecutionId(body.get("execution_id"));
        boolean useRawDocs = body.has("raw_docs");
        List<RawDocInput> parsedRawDocs = null;
        List<String> parsedMaterials = null;
        if (useRawDocs) {
            parsedRawDocs = parseRawDocsLayer2(body.get("raw_docs"));
        } else {
            parsedMaterials = parseMaterialsLayer2(body.get("materials"));
        }
        String modelInstance = parseModelInstanceLayer2(body.get("model_instance"));
        String promptVersion = parsePromptVersionLayer2(body.get("prompt_version"));
        FakeAiScript fakeAiScript = parseFakeAiLayer2(body.get("fake_ai"));

        // 第 3 层
        RunExecuteResult result = useRawDocs
                ? service.executeWithRawDocs(executionId, parsedRawDocs, modelInstance, promptVersion, fakeAiScript)
                : service.executeWithMaterials(executionId, parsedMaterials, modelInstance, promptVersion, fakeAiScript);
        return okPayload(ReconStateExporter.toRunExecuteResultJson(result));
    }

    private static JsonNode executeRunResume(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        // 第 1 层
        checkStandardBodyLayer1(
                body,
                List.of("execution_id", "fake_ai"),
                Set.of("model_instance", "prompt_version"),
                hasState
        );

        // 第 2 层：① execution_id -> ② model_instance / prompt_version -> ③ fake_ai
        String executionId = requireExecutionId(body.get("execution_id"));
        String modelInstance = parseModelInstanceLayer2(body.get("model_instance"));
        String promptVersion = parsePromptVersionLayer2(body.get("prompt_version"));
        FakeAiScript fakeAiScript = parseFakeAiLayer2(body.get("fake_ai"));

        // 第 3 层
        RunExecuteResult result = service.resume(executionId, modelInstance, promptVersion, fakeAiScript);
        return okPayload(ReconStateExporter.toRunExecuteResultJson(result));
    }

    private static JsonNode executeStateful(
            String capability,
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        try {
            return switch (capability) {
                case START_SKELETON -> executeStartSkeleton(body, service);
                case RESUME_SKELETON -> executeResumeSkeleton(body, hasState, service);
                case GET_STATE -> executeGetState(body, hasState, service);
                default -> throw new IllegalStateException("未知的第 8 层执行器骨架能力: " + capability);
            };
        } catch (RunException ex) {
            return error(capability, ex.errorCode());
        }
    }

    private static JsonNode executeStartSkeleton(ObjectNode body, RunRuntimeService service) {
        // 第 1 层
        checkStartBodyLayer1(body, START_ALLOWED_KEYS, List.of("execution_id", "step_script"));

        // 第 2 层：① execution_id -> ② raw_docs 或 materials -> ③ step_script
        String executionId = requireExecutionId(body.get("execution_id"));
        boolean useRawDocs = body.has("raw_docs");
        List<RawDocInput> parsedRawDocs = null;
        List<String> parsedMaterials = null;
        if (useRawDocs) {
            parsedRawDocs = parseRawDocsLayer2(body.get("raw_docs"));
        } else {
            parsedMaterials = parseMaterialsLayer2(body.get("materials"));
        }
        StepScript stepScript = StepScriptValidator.validate(body.get("step_script"));

        // 第 3 层
        SkeletonRunResult result = useRawDocs
                ? service.startSkeletonWithRawDocs(executionId, parsedRawDocs, stepScript)
                : service.startSkeletonWithMaterials(executionId, parsedMaterials, stepScript);
        return okPayload(RunStateExporter.toSkeletonRunResultJson(result));
    }

    private static JsonNode executeResumeSkeleton(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        // 第 1 层
        checkStandardBodyLayer1(body, List.of("execution_id", "step_script"), Set.of(), hasState);

        // 第 2 层：① execution_id -> ② step_script
        String executionId = requireExecutionId(body.get("execution_id"));
        StepScript stepScript = StepScriptValidator.validate(body.get("step_script"));

        // 第 3 层
        SkeletonRunResult result = service.resumeSkeleton(executionId, stepScript);
        return okPayload(RunStateExporter.toSkeletonRunResultJson(result));
    }

    private static JsonNode executeGetState(
            ObjectNode body,
            boolean hasState,
            RunRuntimeService service
    ) {
        // 第 1 层
        checkStandardBodyLayer1(body, List.of("execution_id"), Set.of(), hasState);

        // 第 2 层：① execution_id
        String executionId = requireExecutionId(body.get("execution_id"));

        // 第 3 层
        ExecutionStateSnapshot snapshot = service.getState(executionId);
        return okPayload(RunStateExporter.toExecutionStateSnapshotJson(snapshot));
    }

    // ==================== 第 1 层与第 2 层请求体校验 ====================

    private static void checkStartBodyLayer1(
            ObjectNode body,
            Set<String> allowedKeys,
            List<String> extraRequired
    ) {
        if (body.isEmpty()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "启动请求体不能为空对象");
        }
        requireNoNullOrEmptyContainerDirectValues(body);
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!allowedKeys.contains(key)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : extraRequired) {
            if (!body.has(req)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
            }
        }
        boolean hasRaw = body.has("raw_docs");
        boolean hasMat = body.has("materials");
        if (!hasRaw && !hasMat) {
            throw new RunException(RunErrorCode.FORMAT_KEY_MISSING, "raw_docs 与 materials 必须二选一提供");
        }
        if (hasRaw && hasMat) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs 与 materials 互斥，不能同时提供");
        }
    }

    private static void checkStandardBodyLayer1(
            ObjectNode body,
            List<String> required,
            Set<String> optional,
            boolean hasState
    ) {
        if (!hasState && body.isEmpty()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "顶层请求对象不能为空");
        }
        requireNoNullOrEmptyContainerDirectValues(body);
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!required.contains(key) && !optional.contains(key)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        for (String req : required) {
            if (!body.has(req)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键: " + req);
            }
        }
    }

    private static void requireNoNullOrEmptyContainerDirectValues(JsonNode obj) {
        for (Map.Entry<String, JsonNode> entry : obj.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw new RunException(
                        RunErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空对象或空数组: " + entry.getKey()
                );
            }
        }
    }

    private static String requireExecutionId(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw new RunException(RunErrorCode.EXECUTION_ID_INVALID, "执行标识必须是字符串");
        }
        String text = node.textValue();
        RunRuntimeService.requireExecutionIdLexical(text);
        return text;
    }

    private static String parseOptionalProblemIdLayer2(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual()) {
            throw new RunException(RunErrorCode.PROBLEM_ID_INVALID, "problem_id 必须是字符串");
        }
        String text = node.textValue();
        RunRuntimeService.requireProblemIdLexical(text);
        return text;
    }

    private static String parseOptionalIdentifierLayer2(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual()) {
            throw new RunException(RunErrorCode.IDENTIFIER_INVALID, "asking_field 必须是字符串");
        }
        String text = node.textValue();
        RunRuntimeService.requireIdentifierLexical(text);
        return text;
    }

    private static String parseQuestionTextLayer2(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "question_text 必须是字符串");
        }
        String text = node.textValue();
        RunRuntimeService.validateQuestionTextLayer2(text);
        return text;
    }

    private static String parseAnswerTextLayer2(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, "answer_text 必须是有效文本字符串");
        }
        String text = node.textValue();
        RunRuntimeService.validateAnswerTextLayer2(text);
        return text;
    }

    private static String parsePlainTextNoQuotesLayer2(JsonNode node, String label) {
        if (node == null || !node.isTextual()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, label + " 必须是字符串");
        }
        return node.textValue();
    }

    private static List<RawDocInput> parseRawDocsLayer2(JsonNode rawDocsNode) {
        if (rawDocsNode == null || !rawDocsNode.isArray()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "raw_docs 必须是 JSON 数组");
        }
        List<RawDocInput> out = new ArrayList<>(rawDocsNode.size());
        for (int i = 0; i < rawDocsNode.size(); i++) {
            JsonNode elem = rawDocsNode.get(i);
            if (elem == null || elem.isNull()) {
                throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs[" + i + "] 不能为 null");
            }
            if (elem.isTextual()) {
                validateDocContentText(elem.textValue());
                out.add(RawDocInput.of(elem.textValue()));
            } else if (elem.isObject()) {
                if (elem.isEmpty()) {
                    throw new RunException(
                            RunErrorCode.FORMAT_STRUCTURE_INVALID,
                            "raw_docs[" + i + "] 对象不能为空"
                    );
                }
                requireNoNullOrEmptyContainerDirectValues(elem);
                for (Iterator<String> it = elem.fieldNames(); it.hasNext(); ) {
                    String key = it.next();
                    if (!RAW_DOC_OBJECT_ALLOWED_KEYS.contains(key)) {
                        throw new RunException(
                                RunErrorCode.FORMAT_KEY_UNKNOWN,
                                "raw_docs[" + i + "] 含未知键: " + key
                        );
                    }
                }
                if (!elem.has("content")) {
                    throw new RunException(
                            RunErrorCode.FORMAT_KEY_MISSING,
                            "raw_docs[" + i + "] 缺少必填键 content"
                    );
                }
                String source = RawDocInput.DEFAULT_SOURCE_LABEL;
                if (elem.has("source")) {
                    JsonNode srcNode = elem.get("source");
                    if (!srcNode.isTextual() || MaterialSourceKind.tryFromLabel(srcNode.textValue()).isEmpty()) {
                        throw new RunException(
                                RunErrorCode.FORMAT_VALUE_INVALID,
                                "raw_docs[" + i + "].source 取值不合法"
                        );
                    }
                    source = srcNode.textValue();
                }
                JsonNode contentNode = elem.get("content");
                if (!contentNode.isTextual()) {
                    throw new RunException(
                            RunErrorCode.MATERIAL_CONTENT_EMPTY,
                            "raw_docs[" + i + "].content 必须是非空有效文本"
                    );
                }
                validateDocContentText(contentNode.textValue());
                out.add(RawDocInput.of(source, contentNode.textValue()));
            } else {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "raw_docs[" + i + "] 必须是字符串或对象"
                );
            }
        }
        return out;
    }

    private static void validateDocContentText(String content) {
        try {
            SrcRuntimeService.validateAndCountCodePoints(content);
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.MATERIAL_CONTENT_EMPTY) {
                throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, ex.getMessage(), ex);
            }
            throw new IllegalStateException("校验文档正文出现未预期 SrcErrorCode: " + ex.code(), ex);
        }
    }

    private static List<String> parseMaterialsLayer2(JsonNode matsNode) {
        if (matsNode == null || !matsNode.isArray()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "materials 必须是 JSON 数组");
        }
        List<String> out = new ArrayList<>(matsNode.size());
        for (int i = 0; i < matsNode.size(); i++) {
            JsonNode mp = matsNode.get(i);
            if (mp == null || !mp.isTextual()) {
                throw new RunException(
                        RunErrorCode.MATERIAL_POSITION_INVALID,
                        "materials[" + i + "] 必须是素材位置字符串"
                );
            }
            try {
                MaterialPosition.parse(mp.textValue());
            } catch (LexException ex) {
                throw new RunException(
                        RunErrorCode.MATERIAL_POSITION_INVALID,
                        "materials[" + i + "] 素材位置词法不合法: " + mp.textValue(),
                        ex
                );
            }
            out.add(mp.textValue());
        }
        return out;
    }

    private static String parseModelInstanceLayer2(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "model_instance 必须是字符串");
        }
        return RunRuntimeService.validateModelInstanceLayer2(node.textValue());
    }

    private static String parsePromptVersionLayer2(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual()) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "prompt_version 必须是字符串");
        }
        return RunRuntimeService.validatePromptVersionLayer2(node.textValue());
    }

    private static FakeAiScript parseFakeAiLayer2(JsonNode node) {
        try {
            return FakeAiScriptValidator.validate(node);
        } catch (AiException ex) {
            throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, ex.getMessage(), ex);
        }
    }

    // ==================== 状态快照挂载与后状态强不变量核验 ====================

    private static void attachStates(CallContext ctx, JsonNode before, JsonNode after) {
        ObjectNode states = NF.objectNode();
        states.set("before", before);
        states.set("after", after);
        ctx.attach(STATE_ATTACHMENT, states);
    }

    public static Optional<PostStateVerifier.PostStateMismatch> verifyPostState(
            String capability,
            JsonNode input,
            JsonNode response,
            Map<String, JsonNode> attachments
    ) {
        JsonNode states = attachments != null ? attachments.get(STATE_ATTACHMENT) : null;
        if (states == null) {
            return Optional.of(new PostStateVerifier.PostStateMismatch(
                    "能力没有挂上操作前后的第 8 层运行状态快照",
                    "<无>",
                    "<无>"
            ));
        }
        return verifyPostState(capability, input, response, states.get("before"), states.get("after"));
    }

    public static Optional<PostStateVerifier.PostStateMismatch> verifyPostState(
            String capability,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        return RunStateExpectation
                .verify(capability, input, response, before, after)
                .map(m -> new PostStateVerifier.PostStateMismatch(
                        m.summary(),
                        JsonResultComparator.formatJson(m.expectedState()),
                        JsonResultComparator.formatJson(m.actualState())
                ));
    }

    private static ObjectNode okPayload(ObjectNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode error(String capability, RunErrorCode code) {
        RunErrorCode checked = RunErrorCode.requireAllowed(capability, code);
        ObjectNode root = NF.objectNode();
        root.put("error", checked.name());
        return root;
    }
}
