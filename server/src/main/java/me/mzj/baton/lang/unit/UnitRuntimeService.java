package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiCallResult;
import me.mzj.baton.lang.ai.AiCallSpec;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.AiModelRoutingConfig;
import me.mzj.baton.lang.ai.AiOutputPostValidator;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.AiRuntimeService.ResolvedModelProvider;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptEngine;
import me.mzj.baton.lang.ai.FakeAiScriptValidator;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.eval.EvalResult;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.DependencyTreeResolver;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProbErrorCode;
import me.mzj.baton.lang.prob.ProbException;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.RecordProblemInput;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.run.BoundParam;
import me.mzj.baton.lang.run.DependencyPredicates;
import me.mzj.baton.lang.run.DependencyPredicates.ChildArgumentBinding;
import me.mzj.baton.lang.run.DependencyPredicates.ComputedChildArguments;
import me.mzj.baton.lang.run.DependencyPredicates.ParamBindingException;
import me.mzj.baton.lang.run.ExecutionScheduleContext;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.run.PlanSnapshotIndex;
import me.mzj.baton.lang.run.PlanSnapshotIndex.CheckPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.DependencyEdge;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.QuoteLocationResult;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxFormatter;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.unit.UnitValueCodec.BracePath;
import me.mzj.baton.lang.unit.UnitValueCodec.ExprReferencedHeads;
import me.mzj.baton.lang.unit.UnitValueCodec.ResolvedPathBinding;
import me.mzj.baton.lang.unit.UnitValueCodec.SelfOverride;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 步骤 5.2–5.3 第 7 层运行单元核心服务（{@code unit.value_field} 与 {@code unit.composite_field}）：
 * <ul>
 *   <li>严格按第 0–3 层优先级核对入参、实例状态、R6 内置定义部件拦截、依据参数绑定、字段种类与待处理状态、
 *       入边依赖解锁（{@code unit.composite_field}）、实例素材非空与模型启用状态；</li>
 *   <li>写事务外只读预查目标复合实例与所属执行不可变主键，进入单连接写事务后首条 SQL 直接按主键 {@code FOR UPDATE}
 *       锁定所属 {@code run_execution}，全程在同一 JDBC {@link Connection} 上执行素材读取、引文唯一定位、{@code ai_cache}
 *       （带 {@code Savepoint}）与 {@code ai_call_log} 写入、问题记录、子实例创建绑定与字段落表；</li>
 *   <li>{@code unit.value_field}：支持 {@code "抽取"} 与可枚举/布尔 {@code "选择"}、{@code found: false} 可选/必填分支、
 *       6 类内置值规范字面量类型检查、表达式与自然语言字段校验、{@code deferred_checks} 与最多 1 次同级自动重试；</li>
 *   <li>{@code unit.composite_field}：支持最多 2 轮 {@code "定位出处"} + 进入子实例前的自然语言字段校验与同级自动重试、
 *       {@code found: false} 零标识消耗的可选置空/必填缺失直交用户、创建子实例与全形态传参求值、{@code enter_child} 永久固定
 *       {@code "53_only"} 递归推进（含子实例内兄弟字段暂缓校验解锁复核与局部重抽）及子实例落地后的字段校验判定；</li>
 *   <li>仅当调用期触发三类 AI 错误（{@code FAKE_AI_NO_MATCH}、{@code AI_INVOCATION_FAILED}、{@code AI_OUTPUT_INVALID}）时提交已落表留痕，
 *       其余一切错误（含 {@code STORAGE_CONFLICT}）整事务原子回滚（{@code after == before}）。</li>
 * </ul>
 */
public final class UnitRuntimeService {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final List<String> VALUE_FIELD_REQUIRED_KEYS = List.of(
            "instance_id",
            "field",
            "fake_ai"
    );
    private static final Set<String> VALUE_FIELD_ALLOWED_KEYS = Set.of(
            "instance_id",
            "field",
            "params",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> COMPOSITE_FIELD_REQUIRED_KEYS = List.of(
            "instance_id",
            "field",
            "fake_ai"
    );
    private static final Set<String> COMPOSITE_FIELD_ALLOWED_KEYS = Set.of(
            "instance_id",
            "field",
            "params",
            "enter_child",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final String PRECHECK_INSTANCE_SQL =
            "SELECT id, execution_id, node_kind FROM run_instance WHERE ident = ?";

    /**
     * 跨执行全局共享表（{@code ai_cache} 唯一二级索引 {@code uk_ai_cache_fingerprint} 间隙锁与 {@code run_ident} 全表序号锁）
     * 防死锁互斥锁：在已获取各自 {@code run_execution} 主键 {@code FOR UPDATE} 行锁之后获取，并持有至当前单连接事务
     * {@code commit()} / {@code rollback()} 完成，既保留同执行在数据库 {@code FOR UPDATE} 上的真实排他竞争与跨执行 MVCC
     * 快照下的 {@code Savepoint} 唯一键回退路径，又彻底消除多笔 AI 缓存插入与子实例分配之间的 InnoDB 间隙锁及跨表锁序死锁。
     */
    private static final ReentrantLock CROSS_EXECUTION_SHARED_LEDGER_LOCK = new ReentrantLock();

    private final DataSource dataSource;
    private final AiRuntimeService aiService;
    private final SrcRuntimeService srcService;
    private final InstRuntimeService instService;
    private final ProbRuntimeService probService;

    public UnitRuntimeService(DataSource dataSource) {
        this(
                dataSource,
                new AiRuntimeService(Objects.requireNonNull(dataSource, "dataSource")),
                new SrcRuntimeService(dataSource),
                new InstRuntimeService(dataSource),
                new ProbRuntimeService(dataSource)
        );
    }

    public UnitRuntimeService(
            DataSource dataSource,
            AiRuntimeService aiService,
            SrcRuntimeService srcService,
            InstRuntimeService instService,
            ProbRuntimeService probService
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.aiService = Objects.requireNonNull(aiService, "aiService");
        this.srcService = Objects.requireNonNull(srcService, "srcService");
        this.instService = Objects.requireNonNull(instService, "instService");
        this.probService = Objects.requireNonNull(probService, "probService");
    }

    /**
     * 验证台 {@code unit.value_field} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public ValueFieldResult valueFieldFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.value_field 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, VALUE_FIELD_REQUIRED_KEYS, VALUE_FIELD_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② field -> ③ params -> ④ model_instance / prompt_version -> ⑤ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            String fieldIdent = requireIdentifierLex(body.get("field"));

            ObjectNode paramsObj = validateOptionalParamsLayer2(body);
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeValueFieldSingleTx(
                    instanceId,
                    fieldIdent,
                    paramsObj,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_VALUE_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.value_field} 入口（支持注入 {@code RealModelInvocationBackend} 或任意 {@link AiInvocationBackend}）。
     */
    public ValueFieldResult valueField(
            String instanceId,
            String field,
            Map<String, JsonNode> rawParams,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            validateProgrammaticInstanceAndFieldLex(instanceId, field);
            ObjectNode paramsObj = validateProgrammaticParamsLayer2(rawParams);
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeValueFieldSingleTx(
                    instanceId,
                    field,
                    paramsObj,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_VALUE_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 验证台 {@code unit.composite_field} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public CompositeFieldResult compositeFieldFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.composite_field 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, COMPOSITE_FIELD_REQUIRED_KEYS, COMPOSITE_FIELD_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② field -> ③ params -> ④ enter_child -> ⑤ model_instance / prompt_version -> ⑥ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            String fieldIdent = requireIdentifierLex(body.get("field"));
            ObjectNode paramsObj = validateOptionalParamsLayer2(body);

            boolean enterChild = true;
            if (body.has("enter_child")) {
                JsonNode ecNode = body.get("enter_child");
                if (ecNode == null || !ecNode.isBoolean()) {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "enter_child 必须是 JSON 布尔值"
                    );
                }
                enterChild = ecNode.booleanValue();
            }

            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeCompositeFieldSingleTx(
                    instanceId,
                    fieldIdent,
                    paramsObj,
                    enterChild,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_COMPOSITE_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.composite_field} 入口（支持注入 {@code RealModelInvocationBackend} 或任意 {@link AiInvocationBackend}；
     * {@code enterChild} 传 {@code null} 时按默认 {@code true} 处理）。
     */
    public CompositeFieldResult compositeField(
            String instanceId,
            String field,
            Map<String, JsonNode> rawParams,
            Boolean enterChild,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            validateProgrammaticInstanceAndFieldLex(instanceId, field);
            ObjectNode paramsObj = validateProgrammaticParamsLayer2(rawParams);
            boolean effectiveEnterChild = enterChild == null || enterChild;
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeCompositeFieldSingleTx(
                    instanceId,
                    field,
                    paramsObj,
                    effectiveEnterChild,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_COMPOSITE_FIELD, ex.errorCode());
            throw ex;
        }
    }

    // =========================================================================
    // 1. 第 1–2 层结构与词法校验
    // =========================================================================

    private static void checkBodyLayer1(
            ObjectNode body,
            List<String> requiredKeys,
            Set<String> allowedKeys,
            boolean hasState
    ) {
        // 第 1 层 ①：未带 state 时的顶层空对象 {}，或任一已传业务键取值为 null / {} / []
        if (!hasState && body.isEmpty()) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                    "请求体不能为空对象"
            );
        }
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            JsonNode val = entry.getValue();
            if (val == null
                    || val.isNull()
                    || (val.isObject() && val.isEmpty())
                    || (val.isArray() && val.isEmpty())) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "属性 " + entry.getKey() + " 取值不能为 null、空对象或空数组"
                );
            }
        }

        // 第 1 层 ②：含未知键
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            if (!allowedKeys.contains(entry.getKey())) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_KEY_UNKNOWN,
                        "未知请求参数键: " + entry.getKey()
                );
            }
        }

        // 第 1 层 ③：缺少必填键
        for (String req : requiredKeys) {
            if (!body.has(req)) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_KEY_MISSING,
                        "缺少必填请求参数键: " + req
                );
            }
        }
    }

    private static ObjectNode validateOptionalParamsLayer2(ObjectNode body) {
        if (!body.has("params")) {
            return null;
        }
        JsonNode pRaw = body.get("params");
        try {
            DependencyPredicates.validateParamsLayer2(pRaw);
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }
        return (ObjectNode) pRaw;
    }

    private static void validateProgrammaticInstanceAndFieldLex(String instanceId, String field) {
        if (instanceId == null || !LexChars.isInstanceId(instanceId)) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_ID_INVALID,
                    "instance_id 词法不合法: " + instanceId
            );
        }
        if (field == null || !LexChars.isIdentifier(field)) {
            throw UnitException.precheck(
                    UnitErrorCode.IDENTIFIER_INVALID,
                    "field 词法不合法: " + field
            );
        }
    }

    private static ObjectNode validateProgrammaticParamsLayer2(Map<String, JsonNode> rawParams) {
        if (rawParams == null || rawParams.isEmpty()) {
            return null;
        }
        ObjectNode paramsObj = NF.objectNode();
        for (Map.Entry<String, JsonNode> entry : rawParams.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                throw UnitException.precheck(
                        UnitErrorCode.PARAM_BINDING_INVALID,
                        "params 键值不能为 null"
                );
            }
            paramsObj.set(entry.getKey(), entry.getValue());
        }
        try {
            DependencyPredicates.validateParamsLayer2(paramsObj);
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }
        return paramsObj;
    }

    private static String validateProgrammaticModelInstance(String modelInstance) {
        String effectiveMi = modelInstance == null
                ? AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE
                : modelInstance;
        if (!AiModelRoutingConfig.isValidKeyIdent64(effectiveMi)) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "model_instance 格式不合法: " + effectiveMi
            );
        }
        return effectiveMi;
    }

    private static String validateProgrammaticPromptVersion(String promptVersion) {
        String effectivePv = promptVersion == null ? "v1" : promptVersion;
        if (!PromptTemplateLoader.isValidPromptVersion(effectivePv)) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "prompt_version 格式不合法: " + effectivePv
            );
        }
        return effectivePv;
    }

    private static String requireInstanceIdLex(JsonNode node) {
        if (node == null || !node.isTextual() || !LexChars.isInstanceId(node.textValue())) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_ID_INVALID,
                    "instance_id 必须是合法实例标识"
            );
        }
        return node.textValue();
    }

    private static String requireIdentifierLex(JsonNode node) {
        if (node == null || !node.isTextual() || !LexChars.isIdentifier(node.textValue())) {
            throw UnitException.precheck(
                    UnitErrorCode.IDENTIFIER_INVALID,
                    "field 必须是合法标识符"
            );
        }
        return node.textValue();
    }

    private static String validateModelInstanceLayer2(JsonNode node) {
        if (node == null) {
            return AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE;
        }
        if (!node.isTextual() || !AiModelRoutingConfig.isValidKeyIdent64(node.textValue())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "model_instance 格式不合法"
            );
        }
        return node.textValue();
    }

    private static String validatePromptVersionLayer2(JsonNode node) {
        if (node == null) {
            return "v1";
        }
        if (!node.isTextual() || !PromptTemplateLoader.isValidPromptVersion(node.textValue())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "prompt_version 格式不合法"
            );
        }
        return node.textValue();
    }

    private static FakeAiScript validateFakeAiLayer2(JsonNode node) {
        try {
            return FakeAiScriptValidator.validate(node);
        } catch (AiException ex) {
            throw UnitException.precheck(UnitErrorCode.FAKE_AI_SCRIPT_INVALID, ex.getMessage(), ex);
        }
    }

    // =========================================================================
    // 2. 单连接事务与第 3 层前置核对
    // =========================================================================

    private record PrecheckedInstanceMeta(long instanceRowId, long executionRowId) {
    }

    @FunctionalInterface
    private interface LockedConnectionWork<T> {
        T execute(Connection conn, long lockedExecutionRowId, ExecutionMetadataRow lockedMeta) throws SQLException;
    }

    private PrecheckedInstanceMeta precheckCompositeInstanceReadOnly(String instanceId) {
        if (instanceId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
            return null;
        }
        return JdbcTransactions.read(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(PRECHECK_INSTANCE_SQL)) {
                ps.setString(1, instanceId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    long instRowId = rs.getLong(1);
                    long execRowId = rs.getLong(2);
                    String nodeKind = rs.getString(3);
                    if (!"COMPOSITE".equals(nodeKind)) {
                        return null;
                    }
                    return new PrecheckedInstanceMeta(instRowId, execRowId);
                }
            }
        });
    }

    private <T> T runInSingleUnitTransaction(
            String capabilityLabel,
            String instanceId,
            LockedConnectionWork<T> work
    ) {
        PrecheckedInstanceMeta prechecked = precheckCompositeInstanceReadOnly(instanceId);
        if (prechecked == null) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            boolean crossExecLocked = false;
            try {
                // 写事务首条 SQL：按主键排他锁定所属 run_execution
                ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(
                                conn,
                                prechecked.executionRowId()
                        )
                        .orElseThrow(() -> UnitException.precheck(
                                UnitErrorCode.INSTANCE_NOT_FOUND,
                                "未找到复合实例所属执行: " + instanceId
                        ));
                CROSS_EXECUTION_SHARED_LEDGER_LOCK.lock();
                crossExecLocked = true;
                T result = work.execute(conn, prechecked.executionRowId(), lockedMeta);
                conn.commit();
                return result;
            } catch (UnitException uex) {
                if (uex.isInvocationAiAborted()) {
                    conn.commit();
                } else {
                    safeRollback(conn);
                }
                throw uex;
            } catch (Throwable t) {
                safeRollback(conn);
                throw translateNonUnitThrowable(t);
            } finally {
                try {
                    restoreAutoCommitQuietly(conn, originalAutoCommit);
                } finally {
                    if (crossExecLocked) {
                        CROSS_EXECUTION_SHARED_LEDGER_LOCK.unlock();
                    }
                }
            }
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)) {
                throw UnitException.precheck(
                        UnitErrorCode.STORAGE_CONFLICT,
                        "数据库存储列宽超限: " + ex.getMessage(),
                        ex
                );
            }
            throw new DbAccessException("执行 " + capabilityLabel + " 访问数据库失败: " + ex.getMessage(), ex);
        }
    }

    private record LockedHostContext(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams
    ) {
    }

    private LockedHostContext prepareLockedHostAndBindParamsLayer3(
            Connection conn,
            long lockedExecutionRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            ObjectNode rawParamsObj
    ) throws SQLException {
        long executionRowId = findExecutionRowIdOfCompositeOrThrow(conn, instanceId);
        if (executionRowId != lockedExecutionRowId) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }
        ExecutionRecord execRecord = lockedMeta.record();

        // 第 3 层 ①–③：在加载计划与核对 params 之前先校验实例存在性、不可变性（G4）与 R6 内置类型拦截
        List<InstanceSnapshot> initialComposites =
                InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(conn, executionRowId);
        InstanceSnapshot targetInitial = null;
        for (InstanceSnapshot snap : initialComposites) {
            if (instanceId.equals(snap.instanceId())) {
                targetInitial = snap;
                break;
            }
        }
        if (targetInitial == null) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }
        if (targetInitial.status() == InstanceStatus.COMPLETED || targetInitial.voided()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_IMMUTABLE,
                    "已完成或已作废实例不可修改 (G4): " + instanceId
            );
        }
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(targetInitial.type())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "内置定义部件复合实例不接受运行单元调用: " + targetInitial.type()
            );
        }

        // 获取保存的执行计划快照，或在同一连接已定稿类型库上即时推导
        PlanSnapshotIndex planIndex = loadOrDerivePlanOnConnection(conn, execRecord);
        ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                conn,
                executionRowId,
                execRecord,
                planIndex,
                srcService,
                instService,
                probService
        );

        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(instanceId));
        CompositeTypeDef typeDef = ctx.requireCompositeTypeDef(inst.type());
        TypePlanEntry typePlan = planIndex.typePlan(inst.type());
        if (typePlan == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + inst.type());
        }

        // 第 3 层 ④：核对并绑定 params
        Map<String, BoundParam> boundParams;
        try {
            boundParams = DependencyPredicates.validateAndBindParamsLayer3(ctx, typeDef, typePlan, rawParamsObj);
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }

        return new LockedHostContext(ctx, inst, typeDef, typePlan, boundParams);
    }

    private static long findExecutionRowIdOfCompositeOrThrow(Connection conn, String instanceId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(PRECHECK_INSTANCE_SQL)) {
            ps.setString(1, instanceId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !"COMPOSITE".equals(rs.getString(3))) {
                    throw UnitException.precheck(
                            UnitErrorCode.INSTANCE_NOT_FOUND,
                            "未找到复合实例: " + instanceId
                    );
                }
                return rs.getLong(2);
            }
        }
    }

    private static ResolvedModelProvider resolveEnabledModelOrThrowLayer3(Connection conn, String modelInstance)
            throws SQLException {
        try {
            return AiRuntimeService.checkModelEnabledOnConnection(conn, modelInstance);
        } catch (AiException ex) {
            throw switch (ex.code()) {
                case MODEL_INSTANCE_NOT_FOUND -> UnitException.precheck(
                        UnitErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        ex.getMessage(),
                        ex
                );
                case MODEL_INSTANCE_DISABLED -> UnitException.precheck(
                        UnitErrorCode.MODEL_INSTANCE_DISABLED,
                        ex.getMessage(),
                        ex
                );
                default -> UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        ex.getMessage(),
                        ex
                );
            };
        }
    }

    private ValueFieldResult executeValueFieldSingleTx(
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_VALUE_FIELD,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeValueFieldOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        instanceId,
                        fieldIdent,
                        rawParamsObj,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private ValueFieldResult executeValueFieldOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        LockedHostContext host = prepareLockedHostAndBindParamsLayer3(
                conn,
                lockedExecRowId,
                lockedMeta,
                instanceId,
                rawParamsObj
        );
        ExecutionScheduleContext ctx = host.ctx();
        InstanceSnapshot inst = host.inst();
        CompositeTypeDef typeDef = host.typeDef();
        TypePlanEntry typePlan = host.typePlan();
        Map<String, BoundParam> boundParams = host.boundParams();

        // 第 3 层 ⑤a：字段声明存在
        FieldDef fieldDef = findDeclaredField(typeDef, fieldIdent);
        if (fieldDef == null) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_DECLARED,
                    "类型 " + inst.type() + " 未声明字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑤b：必须为单值（必填/可选）内置值类型字段（严格优先于 FIELD_NOT_PENDING 与 INSTANCE_MATERIAL_EMPTY）
        FieldPlanEntry fieldPlan = typePlan.field(fieldIdent);
        if (fieldPlan == null) {
            throw new StateRejectedException("执行计划类型 " + inst.type() + " 缺少字段条目: " + fieldIdent);
        }
        if ((fieldDef.quantity() != Quantity.REQUIRED && fieldDef.quantity() != Quantity.OPTIONAL)
                || !"内置值类型".equals(fieldPlan.valueKind())) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_KIND_MISMATCH,
                    "unit.value_field 仅支持必填或可选的内置值类型字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑤c：字段当前状态必须为 "待处理"
        FieldStateSnapshot fieldState = UnitValueCodec.findFieldState(inst, fieldIdent);
        if (fieldState == null || fieldState.status() != FieldStatus.PENDING) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_PENDING,
                    "目标字段当前不处于待处理状态: " + fieldIdent
            );
        }

        // 第 3 层 ⑥：实例必须绑定至少一段素材片段
        if (inst.materials().isEmpty()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                    "目标实例尚未绑定任何素材片段: " + instanceId
            );
        }

        // 第 3 层 ⑦：核对模型实例存在且已启用
        ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        int prevProblemCount = ctx.queryProblems().size();

        List<DeferredCheckEntry> deferredChecks = runSingleValueFieldCore(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                fieldPlan,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend,
                null,
                true,
                null
        );

        InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        List<ProblemSnapshot> allProblems = ctx.queryProblems();
        List<ProblemSnapshot> newProblems = List.copyOf(allProblems.subList(prevProblemCount, allProblems.size()));
        return new ValueFieldResult(finalInst, deferredChecks, newProblems);
    }

    private CompositeFieldResult executeCompositeFieldSingleTx(
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            boolean enterChild,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_COMPOSITE_FIELD,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeCompositeFieldOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        instanceId,
                        fieldIdent,
                        rawParamsObj,
                        enterChild,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private CompositeFieldResult executeCompositeFieldOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            boolean enterChild,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        LockedHostContext host = prepareLockedHostAndBindParamsLayer3(
                conn,
                lockedExecRowId,
                lockedMeta,
                instanceId,
                rawParamsObj
        );
        ExecutionScheduleContext ctx = host.ctx();
        InstanceSnapshot inst = host.inst();
        CompositeTypeDef typeDef = host.typeDef();
        TypePlanEntry typePlan = host.typePlan();
        Map<String, BoundParam> boundParams = host.boundParams();

        // 第 3 层 ⑤：字段在宿主复合类型中已声明
        FieldDef fieldDef = findDeclaredField(typeDef, fieldIdent);
        if (fieldDef == null) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_DECLARED,
                    "类型 " + inst.type() + " 未声明字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑥：字段须为单值（必填/可选）静态复合字段
        FieldPlanEntry fieldPlan = typePlan.field(fieldIdent);
        if (fieldPlan == null) {
            throw new StateRejectedException("执行计划类型 " + inst.type() + " 缺少字段条目: " + fieldIdent);
        }
        if ((fieldDef.quantity() != Quantity.REQUIRED && fieldDef.quantity() != Quantity.OPTIONAL)
                || !"静态复合类型".equals(fieldPlan.valueKind())) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_KIND_MISMATCH,
                    "unit.composite_field 仅支持必填或可选的静态复合类型字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑦：字段当前状态须为 "待处理"（严格优先于 DEPENDENCY_NOT_READY）
        FieldStateSnapshot fieldState = UnitValueCodec.findFieldState(inst, fieldIdent);
        if (fieldState == null || fieldState.status() != FieldStatus.PENDING) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_PENDING,
                    "目标字段当前不处于待处理状态: " + fieldIdent
            );
        }

        // 第 3 层 ⑧：字段入边依赖与传参来源均已完结解锁（严格位于 FIELD_NOT_PENDING 之后、INSTANCE_MATERIAL_EMPTY 之前）
        if (!DependencyPredicates.areFieldDependenciesReady(ctx, inst, typePlan, fieldIdent, boundParams)) {
            throw UnitException.precheck(
                    UnitErrorCode.DEPENDENCY_NOT_READY,
                    "目标复合字段的入边依赖或传参来源尚未完结就绪: " + fieldIdent
            );
        }

        // 第 3 层 ⑨：宿主实例已绑定素材非空
        if (inst.materials().isEmpty()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                    "目标实例尚未绑定任何素材片段: " + instanceId
            );
        }

        // 第 3 层 ⑩：模型实例存在且已启用
        ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        int prevProblemCount = ctx.queryProblems().size();

        CompositeCoreOutcome outcome = runCompositeFieldCore(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                enterChild,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend
        );

        InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        InstanceSnapshot finalChild = outcome.childInstanceId() != null
                ? Objects.requireNonNull(ctx.findComposite(outcome.childInstanceId()))
                : null;
        List<ProblemSnapshot> allProblems = ctx.queryProblems();
        List<ProblemSnapshot> newProblems = List.copyOf(allProblems.subList(prevProblemCount, allProblems.size()));
        return new CompositeFieldResult(
                finalInst,
                finalChild,
                outcome.childArgs(),
                outcome.deferredChecks(),
                newProblems
        );
    }

    private static PlanSnapshotIndex loadOrDerivePlanOnConnection(
            Connection conn,
            ExecutionRecord execRecord
    ) throws SQLException {
        try {
            StoredPlanSnapshotRow stored = LinkRuntimeService.queryStoredPlanSnapshotByIdent(
                    conn,
                    execRecord.executionId()
            );
            return PlanSnapshotIndex.fromPlan(stored.plan());
        } catch (LinkException ex) {
            if (ex.code() != LinkErrorCode.PLAN_NOT_FOUND) {
                throw new StateRejectedException(
                        "读取执行 " + execRecord.executionId() + " 的计划快照失败: " + ex.getMessage(),
                        ex
                );
            }
            JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
            StaticTypeRef entryRef = LinkRuntimeService.parseVersionedStaticEntryType(execRecord.entryType());
            LinkCheckResult linkRes = DependencyTreeResolver.resolveAndCheck(catalog, entryRef);
            if (!linkRes.linked()) {
                throw new StateRejectedException(
                        "执行 " + execRecord.executionId() + " 未提供 plan 且当前已定稿类型库无法通过 L1/L2: "
                                + linkRes.problems()
                );
            }
            return PlanSnapshotIndex.fromPlan(ExecutionPlanBuilder.build(linkRes));
        }
    }

    // =========================================================================
    // 3. 单值内置值字段（5.2）核心执行逻辑（含局部重抽单轮模式支持）
    // =========================================================================

    private record CheckFailureInfo(
            FoundAtInput foundAt,
            JudgmentInput judgment,
            boolean noRetryRelTime
    ) {
    }

    private record FieldChecksOutcome(
            boolean passed,
            List<DeferredCheckEntry> deferredChecks,
            CheckFailureInfo failureInfo
    ) {
        static FieldChecksOutcome ok(List<DeferredCheckEntry> deferred) {
            return new FieldChecksOutcome(true, deferred, null);
        }

        static FieldChecksOutcome fail(CheckFailureInfo failureInfo) {
            return new FieldChecksOutcome(false, List.of(), failureInfo);
        }
    }

    private record PreChildNlOutcome(
            boolean passed,
            Set<String> executedAts,
            CheckFailureInfo failureInfo
    ) {
        static PreChildNlOutcome ok(Set<String> executedAts) {
            return new PreChildNlOutcome(true, Collections.unmodifiableSet(new LinkedHashSet<>(executedAts)), null);
        }

        static PreChildNlOutcome fail(CheckFailureInfo failureInfo) {
            return new PreChildNlOutcome(false, Set.of(), failureInfo);
        }
    }

    private record CompositeCoreOutcome(
            String childInstanceId,
            List<ChildArgumentBinding> childArgs,
            List<DeferredCheckEntry> deferredChecks
    ) {
    }

    private record PrimaryAiOutcome(
            JsonNode output,
            String locatedPos
    ) {
    }

    private record NlCheckAiOutcome(
            JsonNode output,
            List<String> evidencePositions
    ) {
    }

    private List<DeferredCheckEntry> runSingleValueFieldCore(
            ExecutionScheduleContext ctx,
            InstanceSnapshot initialInst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            ProblemSnapshot initialPrevProblem,
            boolean allowAutoRetry,
            ProblemSnapshot causeProblemForNoRetry
    ) throws SQLException {
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(initialInst.instanceId()));
        String fid = fieldDef.identifier().value();
        String fname = fieldDef.name();
        Quantity fq = fieldDef.quantity();
        String fillMode = fieldPlan.fillMode();
        boolean isSelectMode = "选择".equals(fillMode);
        String retryAction = isSelectMode ? "重新选择" : "重新抽取";
        String fieldPos = inst.position() + "/" + fid;

        List<String> materialPositions = new ArrayList<>(inst.materials().size());
        List<String> materialTexts = new ArrayList<>(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            materialPositions.add(m.position());
            MaterialReadResult slice = srcService.readDocOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    m.position()
            );
            materialTexts.add(slice.text());
        }

        ProblemSnapshot prevProbSnap = initialPrevProblem;
        ProblemSnapshot p1ForRetry = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            boolean isRetryRound = (attempt == 1);
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));

            PrimaryAiOutcome primaryAi;
            if (isSelectMode) {
                ArrayNode optionsNode = buildValueSelectOptions(fieldDef);
                ObjectNode aiInput = NF.objectNode();
                aiInput.set("materials", toTextArrayNode(materialTexts));
                ObjectNode fieldObj = NF.objectNode();
                fieldObj.put("name", fname);
                fieldObj.put("description", fieldDef.description());
                aiInput.set("field", fieldObj);
                aiInput.set("options", optionsNode);
                if (prevProbSnap != null) {
                    aiInput.set("previous_problem", UnitValueCodec.projectPreviousProblem(prevProbSnap));
                }
                primaryAi = invokePrimaryFieldAi(
                        ctx,
                        inst,
                        AiCallKind.SELECT.label(),
                        fid,
                        aiInput,
                        materialPositions,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
            } else {
                ObjectNode aiInput = NF.objectNode();
                aiInput.set("materials", toTextArrayNode(materialTexts));
                ObjectNode fieldObj = NF.objectNode();
                fieldObj.put("name", fname);
                if (fieldDef.description() != null) {
                    fieldObj.put("description", fieldDef.description());
                }
                ObjectNode typeObj = NF.objectNode();
                typeObj.put("base", fieldDef.type().format());
                fieldObj.set("type", typeObj);
                aiInput.set("field", fieldObj);
                aiInput.set("params", UnitValueCodec.buildParamsForExtract(ctx, typeDef, boundParams));
                aiInput.set(
                        "prior_fields",
                        UnitValueCodec.buildPriorFieldsForExtract(ctx, inst, typeDef, typePlan, fid)
                );
                if (prevProbSnap != null) {
                    aiInput.set("previous_problem", UnitValueCodec.projectPreviousProblem(prevProbSnap));
                }
                primaryAi = invokePrimaryFieldAi(
                        ctx,
                        inst,
                        AiCallKind.EXTRACT.label(),
                        fid,
                        aiInput,
                        materialPositions,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
            }

            JsonNode aiOut = primaryAi.output();
            if (!aiOut.get("found").booleanValue()) {
                if (fq == Quantity.OPTIONAL) {
                    if (p1ForRetry != null) {
                        ctx.appendProblemStepOnConnection(p1ForRetry.problemId(), retryAction, "自动重试通过");
                        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                                ctx.executionId(),
                                p1ForRetry.problemId(),
                                "自动解决",
                                null,
                                null,
                                null
                        ));
                    }
                    ctx.putFieldOnConnection(new PutFieldInput(
                            inst.instanceId(),
                            fid,
                            FieldStatus.CONFIRMED,
                            null,
                            null,
                            false,
                            null,
                            false,
                            null
                    ));
                    return List.of();
                }

                // 必填未找到 -> 记 "缺失" 问题（首轮直交用户不触发自动重试；重试轮或局部重抽关联 cause_p 作为 p2 结案）
                ProblemSnapshot causeP = isRetryRound ? p1ForRetry : causeProblemForNoRetry;
                ProblemSnapshot pMiss = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.MISSING.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("抽取查找"),
                        JudgmentInput.ofJudgment(
                                "未找到",
                                null,
                                "本实例素材中未找到字段" + fname + "的内容"
                        ),
                        causeP != null ? causeP.problemId() : null
                ));
                if (causeP != null) {
                    finalizeRetryFailureChain(ctx, causeP.problemId(), retryAction, pMiss, List.of(fieldPos));
                } else {
                    handProblemDirectlyToUser(
                            ctx,
                            pMiss.problemId(),
                            "本实例素材未找到内容，转交用户引导补充",
                            List.of(fieldPos)
                    );
                }
                return List.of();
            }

            String locatedPos = Objects.requireNonNull(primaryAi.locatedPos(), "found==true 时必须有定位出处");
            String quoteText = aiOut.get("quote").textValue();
            String candVal = isSelectMode
                    ? aiOut.get("selected").textValue()
                    : aiOut.get("value").textValue();

            // 步骤 A：6 类内置值规范字面量类型检查（无外层引号）
            String targetTypeName = fieldDef.type().format();
            boolean typeOk = InstRuntimeService.isBuiltinLiteralValueValid(targetTypeName, candVal, false);

            CheckFailureInfo failInfo = null;
            List<DeferredCheckEntry> deferred = List.of();
            if (!typeOk) {
                failInfo = new CheckFailureInfo(
                        FoundAtInput.ofVerification("类型检查"),
                        JudgmentInput.ofJudgment(
                                "类型不符",
                                List.of(locatedPos),
                                "提取内容不符合目标值类型的规范字面量写法"
                        ),
                        false
                );
            } else {
                FieldChecksOutcome checkOutcome = evaluateValueFieldChecks(
                        ctx,
                        inst,
                        typeDef,
                        typePlan,
                        boundParams,
                        fieldDef,
                        candVal,
                        quoteText,
                        materialPositions,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                if (!checkOutcome.passed()) {
                    failInfo = checkOutcome.failureInfo();
                } else {
                    deferred = checkOutcome.deferredChecks();
                }
            }

            if (failInfo == null) {
                // 通过类型检查与全部可立即判定的字段校验：写入 run_field_value 并确认字段
                ExtractionInput extractionInput = new ExtractionInput(
                        ValueKind.LITERAL,
                        candVal,
                        null,
                        null,
                        new SourceInput(ValueSourceKind.ORIGINAL, null, List.of(locatedPos)),
                        FieldStatus.CONFIRMED,
                        null,
                        null
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        inst.instanceId(),
                        fid,
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        extractionInput,
                        false,
                        null
                ));
                if (p1ForRetry != null) {
                    ctx.appendProblemStepOnConnection(p1ForRetry.problemId(), retryAction, "自动重试通过");
                    ctx.resolveProblemOnConnection(new ResolveProblemInput(
                            ctx.executionId(),
                            p1ForRetry.problemId(),
                            "自动解决",
                            null,
                            null,
                            null
                    ));
                }
                return deferred;
            }

            // 本轮类型检查或字段校验未通过 -> 记 "不清楚" 问题
            ProblemSnapshot causeP = isRetryRound ? p1ForRetry : causeProblemForNoRetry;
            ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    ProblemKind.UNCLEAR.label(),
                    fieldPos,
                    null,
                    failInfo.foundAt(),
                    failInfo.judgment(),
                    causeP != null ? causeP.problemId() : null
            ));

            if (!allowAutoRetry) {
                Objects.requireNonNull(causeProblemForNoRetry, "allowAutoRetry==false 时必须携带 causeProblemForNoRetry");
                finalizeRetryFailureChain(
                        ctx,
                        causeProblemForNoRetry.problemId(),
                        retryAction,
                        prob,
                        List.of(fieldPos)
                );
                return List.of();
            }

            if (!isRetryRound && failInfo.noRetryRelTime()) {
                handProblemDirectlyToUser(
                        ctx,
                        prob.problemId(),
                        "相对时间先后无法确定，不自动重试，直接请用户确认",
                        List.of(fieldPos)
                );
                return List.of();
            }

            if (!isRetryRound) {
                p1ForRetry = prob;
                prevProbSnap = prob;
                continue;
            }

            finalizeRetryFailureChain(ctx, p1ForRetry.problemId(), retryAction, prob, List.of(fieldPos));
            return List.of();
        }

        return List.of();
    }

    private FieldChecksOutcome evaluateValueFieldChecks(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            String candVal,
            String candQuote,
            List<String> materialPositions,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String fid = fieldDef.identifier().value();
        List<CheckDef> checkDefs = fieldDef.fieldChecks();
        List<CheckPlanEntry> checkPlans = typePlan.fieldChecks(fid);
        if (checkDefs.size() != checkPlans.size()) {
            throw new StateRejectedException(
                    "执行计划字段校验条数 (" + checkPlans.size() + ") 与类型定义 (" + checkDefs.size() + ") 不一致: "
                            + inst.type() + "#" + fid
            );
        }

        List<DeferredCheckEntry> deferred = new ArrayList<>();
        boolean isOpt = (fieldDef.quantity() == Quantity.OPTIONAL);

        for (int i = 0; i < checkDefs.size(); i++) {
            CheckDef cDef = checkDefs.get(i);
            CheckPlanEntry cPlan = checkPlans.get(i);

            if ("表达式".equals(cPlan.form())) {
                ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cDef.content());
                boolean extReady = areExternalExprRefsReady(ctx, inst, boundParams, fid, cPlan, refs);
                if (!extReady) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                ObjectNode selfBind = NF.objectNode();
                selfBind.put("type", fieldDef.type().format());
                selfBind.put("value", candVal);
                if (isOpt) {
                    selfBind.put("optional", true);
                }

                EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                        ctx,
                        inst,
                        typeDef,
                        boundParams,
                        cDef.content(),
                        null,
                        fid,
                        selfBind
                );
                if (evalRes != EvalResult.TRUE) {
                    return FieldChecksOutcome.fail(new CheckFailureInfo(
                            FoundAtInput.ofCheck(cPlan.at(), null),
                            JudgmentInput.ofSystemExpr(cDef.content(), evalRes.label()),
                            evalRes == EvalResult.UNCLEAR
                    ));
                }
            } else {
                List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(cDef.content());
                if (!areExternalNlBraceRefsReady(ctx, inst, boundParams, fid, bracePaths)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(candVal), null);
                ArrayNode nlBindings = buildNlBindingsArray(ctx, inst, typeDef, boundParams, bracePaths, selfOverride);

                ObjectNode fldMeta = buildFieldMetaJson(fieldDef);
                ObjectNode currentObj = NF.objectNode();
                currentObj.put("value", candVal);
                currentObj.put("quote", candQuote);

                ObjectNode nlInput = NF.objectNode();
                nlInput.set("field", fldMeta);
                nlInput.put("scope", "本身");
                nlInput.put("check_text", cDef.content());
                nlInput.set("current", currentObj);
                nlInput.set("bindings", nlBindings);

                NlCheckAiOutcome nlAi = invokeFieldCheckNlAi(
                        ctx,
                        inst,
                        fid,
                        nlInput,
                        materialPositions,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                JsonNode nlOut = nlAi.output();
                if ("否".equals(nlOut.get("conclusion").textValue())) {
                    List<String> evList = nlAi.evidencePositions().isEmpty()
                            ? null
                            : nlAi.evidencePositions();
                    return FieldChecksOutcome.fail(new CheckFailureInfo(
                            FoundAtInput.ofCheck(cPlan.at(), null),
                            JudgmentInput.ofJudgment(
                                    "否",
                                    evList,
                                    nlOut.get("reason").textValue()
                            ),
                            false
                    ));
                }
            }
        }

        return FieldChecksOutcome.ok(List.copyOf(deferred));
    }

    // =========================================================================
    // 4. 单值静态复合字段（5.3）核心执行、前置/落地后字段校验与 "53_only" 递归推进引擎
    // =========================================================================

    private CompositeCoreOutcome runCompositeFieldCore(
            ExecutionScheduleContext ctx,
            InstanceSnapshot initialInst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            boolean enterChild,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(initialInst.instanceId()));
        String fid = fieldDef.identifier().value();
        String fname = fieldDef.name();
        Quantity fq = fieldDef.quantity();
        String targetTypeName = fieldDef.type().format();
        CompositeTypeDef targetTypeDef = ctx.requireCompositeTypeDef(targetTypeName);
        TypePlanEntry targetTypePlan = ctx.planIndex().typePlan(targetTypeName);
        if (targetTypePlan == null) {
            throw new StateRejectedException("执行计划缺少下层静态复合类型安排: " + targetTypeName);
        }
        String fieldPos = inst.position() + "/" + fid;

        List<String> materialPositions = new ArrayList<>(inst.materials().size());
        List<String> materialTexts = new ArrayList<>(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            materialPositions.add(m.position());
            MaterialReadResult slice = srcService.readDocOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    m.position()
            );
            materialTexts.add(slice.text());
        }

        ProblemSnapshot prevProbSnap = null;
        ProblemSnapshot p1ForRetry = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            boolean isRetryRound = (attempt == 1);
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));

            ObjectNode fldMeta = buildFieldMetaJson(fieldDef);
            ObjectNode ttMeta = NF.objectNode();
            ttMeta.put("name", targetTypeDef.name());
            if (targetTypeDef.description() != null) {
                ttMeta.put("description", targetTypeDef.description());
            }
            ttMeta.put("sentence", targetTypeDef.sentence());

            ObjectNode aiInput = NF.objectNode();
            aiInput.set("materials", toTextArrayNode(materialTexts));
            aiInput.set("field", fldMeta);
            aiInput.set("target_type", ttMeta);
            if (prevProbSnap != null) {
                aiInput.set("previous_problem", UnitValueCodec.projectPreviousProblem(prevProbSnap));
            }

            PrimaryAiOutcome locateAi = invokePrimaryFieldAi(
                    ctx,
                    inst,
                    AiCallKind.LOCATE_SOURCE.label(),
                    fid,
                    aiInput,
                    materialPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );

            JsonNode aiOut = locateAi.output();
            if (!aiOut.get("found").booleanValue()) {
                if (fq == Quantity.OPTIONAL) {
                    if (p1ForRetry != null) {
                        ctx.appendProblemStepOnConnection(p1ForRetry.problemId(), "重新定位出处", "自动重试通过");
                        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                                ctx.executionId(),
                                p1ForRetry.problemId(),
                                "自动解决",
                                null,
                                null,
                                null
                        ));
                    }
                    ctx.putFieldOnConnection(new PutFieldInput(
                            inst.instanceId(),
                            fid,
                            FieldStatus.CONFIRMED,
                            null,
                            null,
                            false,
                            null,
                            false,
                            null
                    ));
                    return new CompositeCoreOutcome(null, null, List.of());
                }

                ProblemSnapshot pMiss = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.MISSING.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("抽取查找"),
                        JudgmentInput.ofJudgment(
                                "未找到",
                                null,
                                "本实例素材中未定位到复合字段" + fname + "的出处"
                        ),
                        isRetryRound && p1ForRetry != null ? p1ForRetry.problemId() : null
                ));
                if (isRetryRound && p1ForRetry != null) {
                    finalizeRetryFailureChain(ctx, p1ForRetry.problemId(), "重新定位出处", pMiss, List.of(fieldPos));
                } else {
                    handProblemDirectlyToUser(
                            ctx,
                            pMiss.problemId(),
                            "本实例素材未找到内容，转交用户引导补充",
                            List.of(fieldPos)
                    );
                }
                return new CompositeCoreOutcome(null, null, List.of());
            }

            String locatedPos = Objects.requireNonNull(locateAi.locatedPos(), "found==true 时必须有定位出处");
            String quoteText = aiOut.get("quote").textValue();

            PreChildNlOutcome preOutcome = checkPreChildCompositeNlFieldChecks(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    quoteText,
                    materialPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (!preOutcome.passed()) {
                CheckFailureInfo failInfo = preOutcome.failureInfo();
                ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.UNCLEAR.label(),
                        fieldPos,
                        null,
                        failInfo.foundAt(),
                        failInfo.judgment(),
                        isRetryRound && p1ForRetry != null ? p1ForRetry.problemId() : null
                ));
                if (!isRetryRound) {
                    p1ForRetry = prob;
                    prevProbSnap = prob;
                    continue;
                }
                finalizeRetryFailureChain(ctx, p1ForRetry.problemId(), "重新定位出处", prob, List.of(fieldPos));
                return new CompositeCoreOutcome(null, null, List.of());
            }

            // 前置自然语言校验全部通过：若曾发生自动重定位则结案 p1，随后创建子实例并确认绑定父字段
            Set<String> executedPreAts = preOutcome.executedAts();
            if (p1ForRetry != null) {
                ctx.appendProblemStepOnConnection(p1ForRetry.problemId(), "重新定位出处", "自动重试通过");
                ctx.resolveProblemOnConnection(new ResolveProblemInput(
                        ctx.executionId(),
                        p1ForRetry.problemId(),
                        "自动解决",
                        null,
                        null,
                        null
                ));
            }

            InstanceSnapshot createdChild = ctx.createChildOnConnection(
                    inst.instanceId(),
                    fid,
                    null,
                    targetTypeName,
                    List.of(locatedPos)
            );
            String childId = createdChild.instanceId();

            ExtractionInput childBinding = new ExtractionInput(
                    ValueKind.COMPOSITE,
                    null,
                    childId,
                    null,
                    new SourceInput(ValueSourceKind.ORIGINAL, null, List.of(locatedPos)),
                    FieldStatus.CONFIRMED,
                    null,
                    null
            );
            ctx.putFieldOnConnection(new PutFieldInput(
                    inst.instanceId(),
                    fid,
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    true,
                    childBinding,
                    false,
                    null
            ));

            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            ComputedChildArguments computedArgs = DependencyPredicates.computeChildArguments(
                    ctx,
                    inst,
                    typeDef,
                    boundParams,
                    fieldDef,
                    targetTypePlan
            );

            if (enterChild) {
                advanceInstanceByMode53Only(
                        ctx,
                        childId,
                        computedArgs.boundParams(),
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
            }

            // 子实例落表并可选推进后：判定单值复合字段自身的表达式与延后自然语言 field_checks
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            FieldChecksOutcome postOutcome = evaluatePostLandedFieldChecks(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    executedPreAts,
                    null,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (!postOutcome.passed()) {
                recordAndHandPostLandedCompositeCheckFailure(ctx, fieldPos, postOutcome.failureInfo());
                return new CompositeCoreOutcome(childId, computedArgs.childArgs(), List.of());
            }

            return new CompositeCoreOutcome(childId, computedArgs.childArgs(), postOutcome.deferredChecks());
        }

        return new CompositeCoreOutcome(null, null, List.of());
    }

    private PreChildNlOutcome checkPreChildCompositeNlFieldChecks(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            String quoteText,
            List<String> materialPositions,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String fid = fieldDef.identifier().value();
        List<CheckDef> checkDefs = fieldDef.fieldChecks();
        List<CheckPlanEntry> checkPlans = typePlan.fieldChecks(fid);
        if (checkDefs.size() != checkPlans.size()) {
            throw new StateRejectedException(
                    "执行计划字段校验条数 (" + checkPlans.size() + ") 与类型定义 (" + checkDefs.size() + ") 不一致: "
                            + inst.type() + "#" + fid
            );
        }

        Set<String> executedAts = new LinkedHashSet<>();
        ObjectNode fldMeta = buildFieldMetaJson(fieldDef);

        for (int i = 0; i < checkDefs.size(); i++) {
            CheckDef cDef = checkDefs.get(i);
            CheckPlanEntry cPlan = checkPlans.get(i);
            if ("表达式".equals(cPlan.form())) {
                continue;
            }

            List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(cDef.content());
            boolean usesSelfSubfield = false;
            for (BracePath bpPath : bracePaths) {
                if (bpPath.segments().get(0).equals(fid) && bpPath.segments().size() >= 2) {
                    usesSelfSubfield = true;
                    break;
                }
            }
            if (usesSelfSubfield) {
                continue;
            }

            if (!areExternalNlBraceRefsReady(ctx, inst, boundParams, fid, bracePaths)) {
                // 外部依赖未就绪：前置阶段不阻塞创建子实例，亦不记入 executedAts，留待子实例落地后统一判定或记入 deferred_checks
                continue;
            }

            SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(quoteText), null);
            ArrayNode nlBindings = buildNlBindingsArray(ctx, inst, typeDef, boundParams, bracePaths, selfOverride);

            ObjectNode currentObj = NF.objectNode();
            currentObj.put("quote", quoteText);

            ObjectNode nlInput = NF.objectNode();
            nlInput.set("field", fldMeta.deepCopy());
            nlInput.put("scope", cPlan.scope());
            nlInput.put("check_text", cDef.content());
            nlInput.set("current", currentObj);
            nlInput.set("bindings", nlBindings);

            NlCheckAiOutcome nlAi = invokeFieldCheckNlAi(
                    ctx,
                    inst,
                    fid,
                    nlInput,
                    materialPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            JsonNode nlOut = nlAi.output();
            if ("否".equals(nlOut.get("conclusion").textValue())) {
                List<String> evList = nlAi.evidencePositions().isEmpty()
                        ? null
                        : nlAi.evidencePositions();
                return PreChildNlOutcome.fail(new CheckFailureInfo(
                        FoundAtInput.ofCheck(cPlan.at(), null),
                        JudgmentInput.ofJudgment(
                                "否",
                                evList,
                                nlOut.get("reason").textValue()
                        ),
                        false
                ));
            }
            executedAts.add(cPlan.at());
        }

        return PreChildNlOutcome.ok(executedAts);
    }

    private FieldChecksOutcome evaluatePostLandedFieldChecks(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            Set<String> skipCheckAts,
            Set<String> onlyCheckAts,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String fid = fieldDef.identifier().value();
        Quantity fq = fieldDef.quantity();
        FieldStateSnapshot fRec = Objects.requireNonNull(UnitValueCodec.findFieldState(inst, fid));
        List<CheckDef> checkDefs = fieldDef.fieldChecks();
        List<CheckPlanEntry> checkPlans = typePlan.fieldChecks(fid);
        if (checkDefs.size() != checkPlans.size()) {
            throw new StateRejectedException(
                    "执行计划字段校验条数 (" + checkPlans.size() + ") 与类型定义 (" + checkDefs.size() + ") 不一致: "
                            + inst.type() + "#" + fid
            );
        }

        if (fq == Quantity.OPTIONAL && fRec.status() == FieldStatus.CONFIRMED && fRec.result() == null) {
            return FieldChecksOutcome.ok(List.of());
        }

        boolean selfReady = DependencyPredicates.isFieldValueReady(ctx, inst, fid);
        List<DeferredCheckEntry> deferred = new ArrayList<>();
        List<String> hostMaterialPositions = new ArrayList<>(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            hostMaterialPositions.add(m.position());
        }

        for (int i = 0; i < checkDefs.size(); i++) {
            CheckDef cDef = checkDefs.get(i);
            CheckPlanEntry cPlan = checkPlans.get(i);
            String at = cPlan.at();
            if (skipCheckAts != null && skipCheckAts.contains(at)) {
                continue;
            }
            if (onlyCheckAts != null && !onlyCheckAts.contains(at)) {
                continue;
            }

            if ("表达式".equals(cPlan.form())) {
                ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cDef.content());
                boolean extReady = areExternalExprRefsReady(ctx, inst, boundParams, fid, cPlan, refs);
                if (!(selfReady && extReady)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                        ctx,
                        inst,
                        typeDef,
                        boundParams,
                        cDef.content(),
                        null,
                        null,
                        null
                );
                if (evalRes != EvalResult.TRUE) {
                    return FieldChecksOutcome.fail(new CheckFailureInfo(
                            FoundAtInput.ofCheck(at, null),
                            JudgmentInput.ofSystemExpr(cDef.content(), evalRes.label()),
                            evalRes == EvalResult.UNCLEAR
                    ));
                }
            } else {
                List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(cDef.content());
                boolean extReady = areExternalNlBraceRefsReady(ctx, inst, boundParams, fid, bracePaths);
                if (!(selfReady && extReady)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                ExtractionResultSnapshot er = Objects.requireNonNull(fRec.result());
                String quoteText = srcService.readDocOnConnection(
                        ctx.connection(),
                        ctx.executionRowId(),
                        ctx.executionId(),
                        er.source().materials().get(0)
                ).text();
                JsonNode curValNode = UnitValueCodec.encodeInstanceFieldForAi(ctx, inst, fid);
                InstanceSnapshot compInst = resolveErTargetCompInst(ctx, er);
                SelfOverride selfOverride = new SelfOverride(fid, curValNode, compInst);
                ArrayNode nlBindings = buildNlBindingsArray(
                        ctx,
                        inst,
                        typeDef,
                        boundParams,
                        bracePaths,
                        selfOverride
                );

                ObjectNode fldMeta = buildFieldMetaJson(fieldDef);
                ObjectNode currentObj = NF.objectNode();
                currentObj.put("value", curValNode.textValue());
                currentObj.put("quote", quoteText);

                ObjectNode nlInput = NF.objectNode();
                nlInput.set("field", fldMeta);
                nlInput.put("scope", "本身");
                nlInput.put("check_text", cDef.content());
                nlInput.set("current", currentObj);
                nlInput.set("bindings", nlBindings);

                NlCheckAiOutcome nlAi = invokeFieldCheckNlAi(
                        ctx,
                        inst,
                        fid,
                        nlInput,
                        hostMaterialPositions,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                JsonNode nlOut = nlAi.output();
                if ("否".equals(nlOut.get("conclusion").textValue())) {
                    List<String> evList = nlAi.evidencePositions().isEmpty()
                            ? null
                            : nlAi.evidencePositions();
                    return FieldChecksOutcome.fail(new CheckFailureInfo(
                            FoundAtInput.ofCheck(at, null),
                            JudgmentInput.ofJudgment(
                                    "否",
                                    evList,
                                    nlOut.get("reason").textValue()
                            ),
                            false
                    ));
                }
            }
        }

        return FieldChecksOutcome.ok(List.copyOf(deferred));
    }

    private void advanceInstanceByMode53Only(
            ExecutionScheduleContext ctx,
            String instId,
            Map<String, BoundParam> boundParams,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instId));
        CompositeTypeDef tDef = ctx.requireCompositeTypeDef(curInst.type());
        TypePlanEntry tPlan = Objects.requireNonNull(
                ctx.planIndex().typePlan(curInst.type()),
                "执行计划缺少类型安排: " + curInst.type()
        );
        Map<String, FieldDef> fDefMap = indexDeclaredFields(tDef);

        for (String subFid : tPlan.fieldOrder()) {
            curInst = Objects.requireNonNull(ctx.findComposite(instId));
            FieldStateSnapshot subState = UnitValueCodec.findFieldState(curInst, subFid);
            if (subState == null || subState.status() != FieldStatus.PENDING) {
                continue;
            }
            FieldDef subFDef = Objects.requireNonNull(fDefMap.get(subFid));
            FieldPlanEntry subFPlan = Objects.requireNonNull(tPlan.field(subFid));
            String vk = subFPlan.valueKind();

            // "53_only" 永久固定推进过滤：仅按 S4 推进单值内置值类型字段（5.2）与单值静态复合类型字段（5.3）
            if (subFDef.quantity() == Quantity.LIST
                    || (!"内置值类型".equals(vk) && !"静态复合类型".equals(vk))) {
                continue;
            }
            if (!DependencyPredicates.areFieldDependenciesReady(ctx, curInst, tPlan, subFid, boundParams)) {
                continue;
            }

            if ("内置值类型".equals(vk)) {
                runSingleValueFieldCore(
                        ctx,
                        curInst,
                        tDef,
                        tPlan,
                        boundParams,
                        subFDef,
                        subFPlan,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend,
                        null,
                        true,
                        null
                );
            } else {
                runCompositeFieldCore(
                        ctx,
                        curInst,
                        tDef,
                        tPlan,
                        boundParams,
                        subFDef,
                        true,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
            }

            curInst = Objects.requireNonNull(ctx.findComposite(instId));
            FieldStateSnapshot afterSubState = UnitValueCodec.findFieldState(curInst, subFid);
            if (afterSubState != null && afterSubState.status() == FieldStatus.CONFIRMED) {
                unlockDeferredSiblingFieldChecksOnInst(
                        ctx,
                        instId,
                        tDef,
                        tPlan,
                        boundParams,
                        subFid,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
            }
        }
    }

    private void unlockDeferredSiblingFieldChecksOnInst(
            ExecutionScheduleContext ctx,
            String instId,
            CompositeTypeDef tDef,
            TypePlanEntry tPlan,
            Map<String, BoundParam> boundParams,
            String newlyConfirmedFid,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instId));
        if (!DependencyPredicates.isFieldValueReady(ctx, curInst, newlyConfirmedFid)) {
            return;
        }
        Map<String, FieldDef> fDefMap = indexDeclaredFields(tDef);
        Set<String> newlyConfirmedSet = Set.of(newlyConfirmedFid);

        for (String prevFid : tPlan.fieldOrder()) {
            if (prevFid.equals(newlyConfirmedFid)) {
                break;
            }
            curInst = Objects.requireNonNull(ctx.findComposite(instId));
            FieldStateSnapshot prevState = UnitValueCodec.findFieldState(curInst, prevFid);
            if (prevState == null || prevState.status() != FieldStatus.CONFIRMED) {
                continue;
            }
            FieldDef prevFDef = Objects.requireNonNull(fDefMap.get(prevFid));
            List<CheckDef> prevCDefs = prevFDef.fieldChecks();
            List<CheckPlanEntry> prevCPlans = tPlan.fieldChecks(prevFid);
            Set<String> targetAts = new HashSet<>();
            for (int i = 0; i < prevCDefs.size(); i++) {
                if (fieldCheckReferencesAny(prevCDefs.get(i), prevCPlans.get(i), newlyConfirmedSet)) {
                    targetAts.add(prevCPlans.get(i).at());
                }
            }
            if (targetAts.isEmpty()) {
                continue;
            }

            FieldChecksOutcome fcOutcome = evaluatePostLandedFieldChecks(
                    ctx,
                    curInst,
                    tDef,
                    tPlan,
                    boundParams,
                    prevFDef,
                    Set.of(),
                    targetAts,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (!fcOutcome.passed()) {
                CheckFailureInfo fcFail = fcOutcome.failureInfo();
                String prevPos = curInst.position() + "/" + prevFid;
                ProblemSnapshot p1 = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.UNCLEAR.label(),
                        prevPos,
                        null,
                        fcFail.foundAt(),
                        fcFail.judgment(),
                        null
                ));
                if (!fcFail.noRetryRelTime() && canLocallyReextractUnusedSingleValueField(curInst, tPlan, prevFid)) {
                    FieldPlanEntry prevFPlan = Objects.requireNonNull(tPlan.field(prevFid));
                    String retryAct = "选择".equals(prevFPlan.fillMode()) ? "重新选择" : "重新抽取";
                    InstanceSnapshot resetInst = ctx.putFieldOnConnection(new PutFieldInput(
                            instId,
                            prevFid,
                            FieldStatus.PENDING,
                            null,
                            null,
                            false,
                            null,
                            false,
                            null
                    ));
                    runSingleValueFieldCore(
                            ctx,
                            resetInst,
                            tDef,
                            tPlan,
                            boundParams,
                            prevFDef,
                            prevFPlan,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            p1,
                            false,
                            p1
                    );
                    InstanceSnapshot afterReextract = Objects.requireNonNull(ctx.findComposite(instId));
                    FieldStateSnapshot afterPrevState = UnitValueCodec.findFieldState(afterReextract, prevFid);
                    if (afterPrevState != null && afterPrevState.status() == FieldStatus.CONFIRMED) {
                        ctx.appendProblemStepOnConnection(p1.problemId(), retryAct, "自动重试通过");
                        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                                ctx.executionId(),
                                p1.problemId(),
                                "自动解决",
                                null,
                                null,
                                null
                        ));
                    }
                } else {
                    String stepMsg = fcFail.noRetryRelTime()
                            ? "相对时间先后无法确定，不自动重试，直接请用户确认"
                            : "暂缓字段校验解锁后未通过，不原地重试，转交用户引导";
                    handProblemDirectlyToUser(ctx, p1.problemId(), stepMsg, List.of(prevPos));
                }
            }
        }
    }

    private static void recordAndHandPostLandedCompositeCheckFailure(
            ExecutionScheduleContext ctx,
            String fieldPos,
            CheckFailureInfo failInfo
    ) {
        ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                ctx.executionId(),
                ProblemKind.UNCLEAR.label(),
                fieldPos,
                null,
                failInfo.foundAt(),
                failInfo.judgment(),
                null
        ));
        String stepMsg = failInfo.noRetryRelTime()
                ? "相对时间先后无法确定，不自动重试，直接请用户确认"
                : "子实例已落地后的复合字段校验未通过，不原地重试，转交用户引导";
        handProblemDirectlyToUser(ctx, prob.problemId(), stepMsg, List.of(fieldPos));
    }

    private static boolean canLocallyReextractUnusedSingleValueField(
            InstanceSnapshot inst,
            TypePlanEntry typePlan,
            String fieldIdent
    ) {
        FieldPlanEntry fp = typePlan.field(fieldIdent);
        if (fp == null || fp.quantity() == Quantity.LIST || !"内置值类型".equals(fp.valueKind())) {
            return false;
        }
        for (DependencyEdge dep : typePlan.dependencies()) {
            if ("字段".equals(dep.fromKind()) && fieldIdent.equals(dep.fromField())) {
                FieldStateSnapshot consumerState = UnitValueCodec.findFieldState(inst, dep.toField());
                if (consumerState != null && consumerState.status() != FieldStatus.PENDING) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean fieldCheckReferencesAny(
            CheckDef cDef,
            CheckPlanEntry cPlan,
            Set<String> targetFieldIdents
    ) {
        if ("表达式".equals(cPlan.form())) {
            for (String ufid : cPlan.usedFields()) {
                if (targetFieldIdents.contains(ufid)) {
                    return true;
                }
            }
            return false;
        }
        List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(cDef.content());
        for (BracePath bp : bracePaths) {
            String head = bp.segments().get(0);
            if (!head.startsWith("$") && targetFieldIdents.contains(head)) {
                return true;
            }
        }
        return false;
    }

    private static boolean areExternalExprRefsReady(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            Map<String, BoundParam> boundParams,
            String selfFid,
            CheckPlanEntry cPlan,
            ExprReferencedHeads refs
    ) {
        for (String usedFid : cPlan.usedFields()) {
            if (!usedFid.equals(selfFid) && !DependencyPredicates.isFieldValueReady(ctx, inst, usedFid)) {
                return false;
            }
        }
        for (String pid : refs.paramHeads()) {
            BoundParam bp = boundParams.get(pid);
            if (bp == null || !DependencyPredicates.isParamValueReady(ctx, bp)) {
                return false;
            }
        }
        return true;
    }

    private static boolean areExternalNlBraceRefsReady(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            Map<String, BoundParam> boundParams,
            String selfFid,
            List<BracePath> bracePaths
    ) {
        for (BracePath bpPath : bracePaths) {
            String head = bpPath.segments().get(0);
            if (head.equals(selfFid)) {
                continue;
            }
            if (head.startsWith("$")) {
                BoundParam bp = boundParams.get(head.substring(1));
                if (bp == null || !DependencyPredicates.isParamValueReady(ctx, bp)) {
                    return false;
                }
            } else if (!DependencyPredicates.isFieldValueReady(ctx, inst, head)) {
                return false;
            }
        }
        return true;
    }

    private static ArrayNode buildNlBindingsArray(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            Map<String, BoundParam> boundParams,
            List<BracePath> bracePaths,
            SelfOverride selfOverride
    ) {
        ArrayNode nlBindings = NF.arrayNode(bracePaths.size());
        for (BracePath bpPath : bracePaths) {
            ResolvedPathBinding resolved = UnitValueCodec.resolvePathDisplayAndEncodedValue(
                    ctx,
                    inst,
                    typeDef,
                    boundParams,
                    bpPath.segments(),
                    selfOverride
            );
            ObjectNode bObj = NF.objectNode();
            bObj.put("ref", bpPath.rawRef());
            bObj.put("name", resolved.displayName());
            bObj.set("value", resolved.encodedValue());
            nlBindings.add(bObj);
        }
        return nlBindings;
    }

    private static ObjectNode buildFieldMetaJson(FieldDef fieldDef) {
        ObjectNode fldMeta = NF.objectNode();
        fldMeta.put("name", fieldDef.name());
        if (fieldDef.description() != null) {
            fldMeta.put("description", fieldDef.description());
        }
        return fldMeta;
    }

    private static InstanceSnapshot resolveErTargetCompInst(
            ExecutionScheduleContext ctx,
            ExtractionResultSnapshot er
    ) {
        ValueKind vk = er.valueKind();
        if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
            return ctx.findComposite(er.childInstanceId());
        }
        if (vk == ValueKind.REF) {
            ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
            if (chased != null && chased.isComposite()) {
                return chased.compositeChild();
            }
        }
        return null;
    }

    // =========================================================================
    // 5. 单连接 AI 调用与引文定位钩子、问题交出与重试失败因果链辅助
    // =========================================================================

    private PrimaryAiOutcome invokePrimaryFieldAi(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            String callKindLabel,
            String fieldIdent,
            ObjectNode rawInput,
            List<String> scopePositions,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String logInstancePosition = requireValidLogInstancePosition(inst, fieldIdent);
        String[] locatedHolder = new String[1];
        AiOutputPostValidator postValidator = canonOut -> {
            if (canonOut.get("found").booleanValue()) {
                locatedHolder[0] = locateUniqueQuoteOrThrowAiInvalid(
                        ctx,
                        scopePositions,
                        canonOut.get("quote").textValue()
                );
            } else {
                locatedHolder[0] = null;
            }
        };
        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                callKindLabel,
                logInstancePosition,
                rawInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        return new PrimaryAiOutcome(callResult.output(), locatedHolder[0]);
    }

    private NlCheckAiOutcome invokeFieldCheckNlAi(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            String fieldIdent,
            ObjectNode rawInput,
            List<String> scopePositions,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String logInstancePosition = requireValidLogInstancePosition(inst, fieldIdent);
        List<String> evidencePositions = new ArrayList<>();
        AiOutputPostValidator postValidator = canonOut -> {
            evidencePositions.clear();
            JsonNode evArr = canonOut.get("evidence_quotes");
            if (evArr != null && evArr.isArray()) {
                for (JsonNode qtNode : evArr) {
                    evidencePositions.add(locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            scopePositions,
                            qtNode.textValue()
                    ));
                }
            }
        };
        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.FIELD_CHECK_NL.label(),
                logInstancePosition,
                rawInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        return new NlCheckAiOutcome(callResult.output(), List.copyOf(evidencePositions));
    }

    private AiCallResult invokeAiOnConnection(
            ExecutionScheduleContext ctx,
            String callKindLabel,
            String logInstancePosition,
            ObjectNode rawInput,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            AiOutputPostValidator postValidator
    ) throws SQLException {
        AiCallSpec spec = new AiCallSpec(
                callKindLabel,
                modelInstance,
                promptVersion,
                ctx.executionId(),
                logInstancePosition,
                rawInput
        );
        try {
            return aiService.callOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.execution().stage(),
                    spec,
                    provider,
                    backend,
                    postValidator
            );
        } catch (AiException ex) {
            throw switch (ex.code()) {
                case FAKE_AI_NO_MATCH -> UnitException.invocationAiAbort(
                        UnitErrorCode.FAKE_AI_NO_MATCH,
                        ex.getMessage(),
                        ex
                );
                case AI_INVOCATION_FAILED -> UnitException.invocationAiAbort(
                        UnitErrorCode.AI_INVOCATION_FAILED,
                        ex.getMessage(),
                        ex
                );
                case AI_OUTPUT_INVALID -> UnitException.invocationAiAbort(
                        UnitErrorCode.AI_OUTPUT_INVALID,
                        ex.getMessage(),
                        ex
                );
                default -> new IllegalStateException(
                        "单连接 AI 调用出现未预期的内部错误码: " + ex.code() + " (" + ex.getMessage() + ")",
                        ex
                );
            };
        }
    }

    private String locateUniqueQuoteOrThrowAiInvalid(
            ExecutionScheduleContext ctx,
            List<String> scopePositions,
            String quote
    ) {
        try {
            QuoteLocationResult loc = srcService.locateQuoteOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    scopePositions,
                    quote
            );
            return loc.position();
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.QUOTE_NOT_FOUND
                    || ex.code() == SrcErrorCode.QUOTE_AMBIGUOUS
                    || ex.code() == SrcErrorCode.QUOTE_INVALID) {
                throw new AiException(
                        AiErrorCode.AI_OUTPUT_INVALID,
                        "AI 输出引文未能在当前实例素材范围内唯一定位 (" + ex.code() + "): " + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        } catch (SQLException sqlEx) {
            throw ExecutionScheduleContext.translateSqlException(sqlEx);
        }
    }

    private static String requireValidLogInstancePosition(InstanceSnapshot inst, String fieldIdent) {
        String logInstancePosition = inst.position() + "/" + fieldIdent;
        if (logInstancePosition.length() > AiRuntimeService.MAX_INSTANCE_POSITION_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "ai_call_log.instance_position 超过 512 字符列宽上限: length=" + logInstancePosition.length()
            );
        }
        return logInstancePosition;
    }

    private static ArrayNode buildValueSelectOptions(FieldDef fieldDef) {
        String fid = fieldDef.identifier().value();
        for (CheckDef check : fieldDef.fieldChecks()) {
            if (ExecutionPlanBuilder.isBelongsToSetExpr(fid, check)) {
                ExprNode node = ExpressionParser.parse(check.content());
                while (node instanceof ExprNode.GroupExpr group) {
                    node = group.inner();
                }
                ExprNode.BinaryCondition bc = (ExprNode.BinaryCondition) node;
                ValueNode.LiteralNode litNode = (ValueNode.LiteralNode) bc.right();
                LiteralValue.SetLiteral setLit = (LiteralValue.SetLiteral) litNode.value();
                ArrayNode opts = NF.arrayNode(setLit.elements().size());
                if (setLit.elementKind() == LiteralKind.TEXT) {
                    for (LiteralValue elem : setLit.elements()) {
                        opts.add(((LiteralValue.TextLiteral) elem).value());
                    }
                } else {
                    for (LiteralValue elem : setLit.elements()) {
                        opts.add(SyntaxFormatter.formatValue(new ValueNode.LiteralNode(elem.kind(), elem)));
                    }
                }
                return opts;
            }
        }
        if (!"def/core/boolean".equals(fieldDef.type().format())) {
            throw new IllegalStateException("非可枚举集合且非布尔字段不应按 '选择' 模式填写: " + fid);
        }
        ArrayNode boolOpts = NF.arrayNode(2);
        boolOpts.add("是");
        boolOpts.add("否");
        return boolOpts;
    }

    private static DeferredCheckEntry makeDeferredEntry(CheckPlanEntry checkPlan) {
        return new DeferredCheckEntry(
                checkPlan.at(),
                checkPlan.scope(),
                checkPlan.form(),
                DeferredCheckEntry.DEFAULT_REASON
        );
    }

    private static void handProblemDirectlyToUser(
            ExecutionScheduleContext ctx,
            String problemId,
            String stepResult,
            List<String> involvedFields
    ) {
        ctx.appendProblemStepOnConnection(problemId, "交给用户", stepResult);
        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                ctx.executionId(),
                problemId,
                "交给用户",
                involvedFields,
                null,
                null
        ));
    }

    private static void finalizeRetryFailureChain(
            ExecutionScheduleContext ctx,
            String p1Id,
            String retryAction,
            ProblemSnapshot p2Snap,
            List<String> involvedFields
    ) {
        String p2Id = p2Snap.problemId();
        ctx.appendProblemStepOnConnection(p1Id, retryAction, "自动重试未解决，引出问题 " + p2Id);
        ctx.appendProblemStepOnConnection(p2Id, "交给用户", "自动处理1次后仍未解决，转交用户引导");
        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                ctx.executionId(),
                p2Id,
                "交给用户",
                involvedFields,
                null,
                null
        ));
    }

    private static ArrayNode toTextArrayNode(List<String> items) {
        ArrayNode arr = NF.arrayNode(items.size());
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    private static FieldDef findDeclaredField(CompositeTypeDef typeDef, String fieldIdent) {
        for (FieldDef f : typeDef.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    private static Map<String, FieldDef> indexDeclaredFields(CompositeTypeDef typeDef) {
        Map<String, FieldDef> map = new LinkedHashMap<>(typeDef.fields().size());
        for (FieldDef f : typeDef.fields()) {
            map.put(f.identifier().value(), f);
        }
        return map;
    }

    private static RuntimeException translateNonUnitThrowable(Throwable t) {
        if (t instanceof InstException iex && iex.code() == InstErrorCode.STORAGE_CONFLICT) {
            return UnitException.precheck(UnitErrorCode.STORAGE_CONFLICT, iex.getMessage(), iex);
        }
        if (t instanceof ProbException pex && pex.code() == ProbErrorCode.STORAGE_CONFLICT) {
            return UnitException.precheck(UnitErrorCode.STORAGE_CONFLICT, pex.getMessage(), pex);
        }
        if (t instanceof RunException rex && rex.errorCode() == RunErrorCode.STORAGE_CONFLICT) {
            return UnitException.precheck(UnitErrorCode.STORAGE_CONFLICT, rex.getMessage(), rex);
        }
        if (t instanceof SQLException sqlEx) {
            if (DbConstraintClassifier.isValueTooLong(sqlEx)) {
                return UnitException.precheck(
                        UnitErrorCode.STORAGE_CONFLICT,
                        "数据库存储列宽超限: " + sqlEx.getMessage(),
                        sqlEx
                );
            }
            return new DbAccessException("运行单元访问数据库失败: " + sqlEx.getMessage(), sqlEx);
        }
        if (t instanceof RuntimeException rex) {
            return rex;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("执行运行单元时发生未预期受检异常: " + t.getMessage(), t);
    }

    private static void safeRollback(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // 保留原始业务或数据库异常
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean originalAutoCommit) {
        try {
            if (conn.getAutoCommit() != originalAutoCommit) {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ignored) {
            // 连接即将归还连接池或关闭
        }
    }
}
