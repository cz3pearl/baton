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
import me.mzj.baton.lang.run.DependencyPredicates.ParamBindingException;
import me.mzj.baton.lang.run.ExecutionScheduleContext;
import me.mzj.baton.lang.run.PlanSnapshotIndex;
import me.mzj.baton.lang.run.PlanSnapshotIndex.CheckPlanEntry;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.2 第 7 层单值（必填/可选）内置值字段运行单元核心服务（{@code unit.value_field}）：
 * <ul>
 *   <li>严格按第 0–3 层优先级核对入参、实例状态、R6 内置定义部件拦截、依据参数绑定、字段种类与待处理状态、实例素材非空与模型启用状态；</li>
 *   <li>写事务外只读预查目标复合实例与所属执行不可变主键，进入单连接写事务后首条 SQL 直接按主键 {@code FOR UPDATE}
 *       锁定所属 {@code run_execution}，全程在同一 JDBC {@link Connection} 上执行素材读取、引文唯一定位、{@code ai_cache}
 *       （带 {@code Savepoint}）与 {@code ai_call_log} 写入、问题记录与字段落表；</li>
 *   <li>支持 {@code "抽取"} 与可枚举/布尔 {@code "选择"}、{@code found: false} 可选/必填分支、6 类内置值规范字面量类型检查、
 *       按需 {@code EvalEnvironment} 表达式字段校验与自然语言字段校验、外部未完结依赖 {@code deferred_checks}、相对时间
 *       {@code "不清楚"} 不重试直交用户、其余 {@code "不清楚"} 携带 {@code previous_problem} 自动重试 1 次及 {@code p1 -> p2}
 *       因果链收口，目标实例 {@code status} 恒保持 {@code "处理中"}；</li>
 *   <li>仅当调用期触发三类 AI 错误（{@code FAKE_AI_NO_MATCH}、{@code AI_INVOCATION_FAILED}、{@code AI_OUTPUT_INVALID}）时提交失败留痕，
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

    private static final String PRECHECK_INSTANCE_SQL =
            "SELECT id, execution_id, node_kind FROM run_instance WHERE ident = ?";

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

            ObjectNode paramsObj = null;
            if (body.has("params")) {
                JsonNode pRaw = body.get("params");
                try {
                    DependencyPredicates.validateParamsLayer2(pRaw);
                } catch (ParamBindingException ex) {
                    throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
                }
                paramsObj = (ObjectNode) pRaw;
            }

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

            ObjectNode paramsObj = null;
            if (rawParams != null && !rawParams.isEmpty()) {
                paramsObj = NF.objectNode();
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
            }

            String effectiveMi = modelInstance == null
                    ? AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE
                    : modelInstance;
            if (!AiModelRoutingConfig.isValidKeyIdent64(effectiveMi)) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "model_instance 格式不合法: " + effectiveMi
                );
            }

            String effectivePv = promptVersion == null ? "v1" : promptVersion;
            if (!PromptTemplateLoader.isValidPromptVersion(effectivePv)) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "prompt_version 格式不合法: " + effectivePv
                );
            }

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

    private ValueFieldResult executeValueFieldSingleTx(
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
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
            try {
                ValueFieldResult result = executeOnLockedConnection(
                        conn,
                        prechecked.executionRowId(),
                        instanceId,
                        fieldIdent,
                        rawParamsObj,
                        modelInstance,
                        promptVersion,
                        backend
                );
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
                restoreAutoCommitQuietly(conn, originalAutoCommit);
            }
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)) {
                throw UnitException.precheck(
                        UnitErrorCode.STORAGE_CONFLICT,
                        "数据库存储列宽超限: " + ex.getMessage(),
                        ex
                );
            }
            throw new DbAccessException("执行 unit.value_field 访问数据库失败: " + ex.getMessage(), ex);
        }
    }

    private ValueFieldResult executeOnLockedConnection(
            Connection conn,
            long executionRowId,
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        // 写事务首条 SQL：按主键排他锁定所属 run_execution
        ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(conn, executionRowId)
                .orElseThrow(() -> UnitException.precheck(
                        UnitErrorCode.INSTANCE_NOT_FOUND,
                        "未找到复合实例所属执行: " + instanceId
                ));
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
        ResolvedModelProvider resolvedProvider;
        try {
            resolvedProvider = AiRuntimeService.checkModelEnabledOnConnection(conn, modelInstance);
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
                backend
        );

        InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        List<ProblemSnapshot> allProblems = ctx.queryProblems();
        List<ProblemSnapshot> newProblems = List.copyOf(allProblems.subList(prevProblemCount, allProblems.size()));
        return new ValueFieldResult(finalInst, deferredChecks, newProblems);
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
    // 3. 单值内置值字段抽取/选择、类型检查、字段校验与“不清楚”自动重试 1 次主循环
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
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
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

        ProblemSnapshot prevProbSnap = null;
        ProblemSnapshot p1ForRetry = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            boolean isRetryRound = (attempt == 1);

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
                primaryAi = invokeExtractOrSelectAi(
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
                primaryAi = invokeExtractOrSelectAi(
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

                // 必填未找到 -> 记 "缺失" 问题（首轮直交用户不触发自动重试；第 2 轮重试未找到则关联 p1 作为 p2 结案）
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
                        isRetryRound && p1ForRetry != null ? p1ForRetry.problemId() : null
                ));
                if (isRetryRound && p1ForRetry != null) {
                    finalizeRetryFailureChain(ctx, p1ForRetry.problemId(), retryAction, pMiss, List.of(fieldPos));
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
            ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    ProblemKind.UNCLEAR.label(),
                    fieldPos,
                    null,
                    failInfo.foundAt(),
                    failInfo.judgment(),
                    isRetryRound && p1ForRetry != null ? p1ForRetry.problemId() : null
            ));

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
                boolean extReady = true;
                for (String usedFid : cPlan.usedFields()) {
                    if (!usedFid.equals(fid) && !DependencyPredicates.isFieldValueReady(ctx, inst, usedFid)) {
                        extReady = false;
                        break;
                    }
                }
                if (extReady) {
                    for (String pid : refs.paramHeads()) {
                        BoundParam bp = boundParams.get(pid);
                        if (bp == null || !DependencyPredicates.isParamValueReady(ctx, bp)) {
                            extReady = false;
                            break;
                        }
                    }
                }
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
                boolean extReady = true;
                for (BracePath bpPath : bracePaths) {
                    String head = bpPath.segments().get(0);
                    if (head.equals(fid)) {
                        continue;
                    }
                    if (head.startsWith("$")) {
                        BoundParam bp = boundParams.get(head.substring(1));
                        if (bp == null || !DependencyPredicates.isParamValueReady(ctx, bp)) {
                            extReady = false;
                            break;
                        }
                    } else if (!DependencyPredicates.isFieldValueReady(ctx, inst, head)) {
                        extReady = false;
                        break;
                    }
                }
                if (!extReady) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(candVal), null);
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

                ObjectNode fldMeta = NF.objectNode();
                fldMeta.put("name", fieldDef.name());
                if (fieldDef.description() != null) {
                    fldMeta.put("description", fieldDef.description());
                }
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
    // 4. 单连接 AI 调用与引文定位钩子、问题交出与重试失败因果链辅助
    // =========================================================================

    private PrimaryAiOutcome invokeExtractOrSelectAi(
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
        return new IllegalStateException("执行 unit.value_field 时发生未预期受检异常: " + t.getMessage(), t);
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
