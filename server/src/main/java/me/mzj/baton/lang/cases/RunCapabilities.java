package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import me.mzj.baton.lang.run.ExecutionStateSnapshot;
import me.mzj.baton.lang.run.RawDocInput;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.run.RunRuntimeService;
import me.mzj.baton.lang.run.SkeletonRunResult;
import me.mzj.baton.lang.run.StepScript;
import me.mzj.baton.lang.run.StepScriptValidator;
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
 * 验证台第 8 层（{@code 8 实例与环节}，{@link CapabilityLayer#INSTANCE_AND_STAGE}）步骤 5.1 执行器骨架与字段依赖调度能力的
 * JSON 适配（{@code docs/tests/README.md} 三、9）：
 * {@code run.start_skeleton}、{@code run.resume_skeleton}、{@code run.get_state}（关联用例组 {@code TC-RUN-EXEC}）。
 * <p>
 * 三个能力均为有状态能力，严格按第 0–3 层及同层参数检查优先级运行；不经 {@link CallContext#call} 串联下层独立提交写库能力，
 * 直接通过 {@link RunRuntimeService} 在单个数据库写事务（或 {@code REPEATABLE_READ} 一致性只读回滚事务）内执行，
 * 确保推进中途遇到 {@code STEP_SCRIPT_INVALID}、{@code STEP_SCRIPT_NO_MATCH}、{@code STORAGE_CONFLICT} 等任何异常均整单原子回滚
 * （{@code after == before}，零 {@code run_ident} 消耗、零脏写残留），并在返回后执行 {@link RunStateExpectation} 强不变量核验。
 */
public final class RunCapabilities {

    public static final String START_SKELETON = RunErrorCode.CAP_START_SKELETON;
    public static final String RESUME_SKELETON = RunErrorCode.CAP_RESUME_SKELETON;
    public static final String GET_STATE = RunErrorCode.CAP_GET_STATE;

    /** 附件名：{@code {"before": 状态快照, "after": 状态快照}}。 */
    public static final String STATE_ATTACHMENT = RunStateExpectation.STATE_ATTACHMENT;

    public static final String RUN_EXEC_GROUP = "TC-RUN-EXEC";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> START_ALLOWED_KEYS = Set.of(
            "execution_id",
            "raw_docs",
            "materials",
            "step_script"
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
        checkStartBodyLayer1(body);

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

    private static void checkStartBodyLayer1(ObjectNode body) {
        if (body.isEmpty()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "启动请求体不能为空对象");
        }
        requireNoNullOrEmptyContainerDirectValues(body);
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!START_ALLOWED_KEYS.contains(key)) {
                throw new RunException(RunErrorCode.FORMAT_KEY_UNKNOWN, "请求含未声明的键: " + key);
            }
        }
        if (!body.has("execution_id") || !body.has("step_script")) {
            throw new RunException(RunErrorCode.FORMAT_KEY_MISSING, "请求缺少必填键 execution_id 或 step_script");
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
