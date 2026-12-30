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
import me.mzj.baton.lang.ai.StrictJsonParser;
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
import me.mzj.baton.lang.inst.InstRuntimeService.RegeneratedStartInstance;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.DependencyTreeResolver;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.ValueTypeEntry;
import me.mzj.baton.lang.prob.ProbErrorCode;
import me.mzj.baton.lang.prob.ProbException;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemFoundAtKind;
import me.mzj.baton.lang.prob.ProblemJudgmentKind;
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
import me.mzj.baton.lang.run.ExecutionScheduleContext.LandedListItem;
import me.mzj.baton.lang.run.InstanceRenderContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.PlanSnapshotIndex;
import me.mzj.baton.lang.run.PlanSnapshotIndex.CheckPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.DependencyEdge;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.QuoteLocationResult;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxFormatter;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.RegenerateResult.RegeneratedFieldEntry;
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
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 步骤 5.2–5.5 第 7 层运行单元核心服务（{@code unit.value_field}、{@code unit.composite_field}、
 * {@code unit.list_field}、{@code unit.ref_field} 与 {@code unit.type_check}）：
 * <ul>
 *   <li>严格按第 0–3 层优先级核对入参、实例状态、R6 内置定义部件拦截、依据参数绑定、字段种类与待处理状态、
 *       入边依赖解锁（{@code unit.composite_field}、{@code unit.list_field}、{@code unit.ref_field}）、实例素材非空与模型启用状态；</li>
 *   <li>写事务外只读预查目标复合实例与所属执行不可变主键，进入单连接写事务后首条 SQL 直接按主键 {@code FOR UPDATE}
 *       锁定所属 {@code run_execution}，全程在同一 JDBC {@link Connection} 上执行素材读取、引文唯一定位、{@code ai_cache}
 *       （带 {@code Savepoint}）与 {@code ai_call_log} 写入、问题记录、子实例创建或列表项标识分配绑定与字段落表；</li>
 *   <li>{@code unit.value_field} 与 {@code unit.ref_field}：统一收敛于 {@code runSingleValueOrRefCore}，支持 {@code "抽取"}、
 *       可枚举/布尔 {@code "选择"} 及前序列表或按引用列表参数的去标识序号 {@code "选择"}（目标列表 0 项免调 AI、{@code E1} 槽位身份绑定、
 *       未完结复合目标校验暂缓、{@code deferred_checks} 与最多 1 次同级自动重试）；</li>
 *   <li>{@code unit.composite_field}：支持最多 2 轮 {@code "定位出处"} + 进入子实例前的自然语言字段校验与同级自动重试、
 *       创建子实例与全形态传参求值、{@code enter_child} 永久固定 {@code "53_only"} 递归推进及子实例落地后的字段校验判定；</li>
 *   <li>{@code unit.list_field}：支持值列表、引用列表与静态复合列表四步流程（{@code "列项"} -> {@code "列全核验"} 与项数上下界 ->
 *       逐项切片提取/选择与落地前校验 -> 最多 1 次 {@code "重新列项"} 与 {@code G1} 零废标识一次性落地）、{@code enter_children}
 *       永久固定 {@code "54_static"} 递归推进（含子实例内前序单值值/引用字段暂缓解锁局部重抽/重选）及落地后列表字段校验判定；</li>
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

    private static final List<String> LIST_FIELD_REQUIRED_KEYS = List.of(
            "instance_id",
            "field",
            "fake_ai"
    );
    private static final Set<String> LIST_FIELD_ALLOWED_KEYS = Set.of(
            "instance_id",
            "field",
            "params",
            "enter_children",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> REF_FIELD_REQUIRED_KEYS = List.of(
            "instance_id",
            "field",
            "fake_ai"
    );
    private static final Set<String> REF_FIELD_ALLOWED_KEYS = Set.of(
            "instance_id",
            "field",
            "params",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> TYPE_CHECK_REQUIRED_KEYS = List.of(
            "instance_id",
            "fake_ai"
    );
    private static final Set<String> TYPE_CHECK_ALLOWED_KEYS = Set.of(
            "instance_id",
            "params",
            "check_index",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> REGENERATE_REQUIRED_KEYS = List.of(
            "target_instance_id",
            "trigger",
            "fake_ai"
    );
    private static final Set<String> REGENERATE_ALLOWED_KEYS = Set.of(
            "target_instance_id",
            "trigger",
            "reason",
            "previous_problem_id",
            "root_params",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> RENDER_REQUIRED_KEYS = List.of(
            "instance_id"
    );
    private static final Set<String> RENDER_ALLOWED_KEYS = Set.of(
            "instance_id"
    );

    private static final List<String> RECONSTRUCT_REQUIRED_KEYS = List.of(
            "instance_id",
            "fake_ai"
    );
    private static final Set<String> RECONSTRUCT_ALLOWED_KEYS = Set.of(
            "instance_id",
            "bubble_unassigned",
            "root_params",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> LOOKUP_REQUIRED_KEYS = List.of(
            "instance_id",
            "field",
            "fake_ai"
    );
    private static final Set<String> LOOKUP_ALLOWED_KEYS = Set.of(
            "instance_id",
            "field",
            "params",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> GUIDE_QUESTION_REQUIRED_KEYS = List.of(
            "execution_id",
            "fake_ai"
    );
    private static final Set<String> GUIDE_QUESTION_ALLOWED_KEYS = Set.of(
            "execution_id",
            "root_params",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final List<String> IMPACT_SCOPE_REQUIRED_KEYS = List.of(
            "instance_id",
            "problem_id",
            "answer_doc",
            "question_text",
            "fake_ai"
    );
    private static final Set<String> IMPACT_SCOPE_ALLOWED_KEYS = Set.of(
            "instance_id",
            "problem_id",
            "asking_field",
            "answer_doc",
            "question_text",
            "model_instance",
            "prompt_version",
            "fake_ai"
    );

    private static final String TRIGGER_EXPLICIT = "显式重建";
    private static final String TRIGGER_CONTRADICTION = "类型校验矛盾";
    private static final Set<String> REGENERATE_TRIGGERS = Set.of(
            TRIGGER_EXPLICIT,
            TRIGGER_CONTRADICTION
    );

    private static final Set<ProblemKind> BLOCKING_FILLING_PROBLEM_KINDS = Set.of(
            ProblemKind.MISSING,
            ProblemKind.SOURCE_INVALID,
            ProblemKind.UNCLEAR,
            ProblemKind.CONTRADICTION,
            ProblemKind.OMISSION,
            ProblemKind.INCOMPLETE_LIST,
            ProblemKind.DEFINITION_FAILED,
            ProblemKind.DUPLICATE,
            ProblemKind.NON_CONVERGENT
    );

    private static final Set<String> STATIC_LIST_VALUE_KINDS = Set.of(
            "内置值类型",
            "静态复合类型",
            "引用"
    );

    private enum ChildRecurseMode {
        MODE_53_ONLY,
        MODE_54_STATIC,
        WITH_TYPE_CHECK_56
    }

    private static final String PRECHECK_INSTANCE_SQL =
            "SELECT id, execution_id, node_kind FROM run_instance WHERE ident = ?";

    /**
     * 跨执行全局共享表（{@code ai_cache} 唯一二级索引 {@code uk_ai_cache_fingerprint} 间隙锁与 {@code run_ident} 全表序号锁）
     * 防死锁公平互斥锁：在已获取各自 {@code run_execution} 主键 {@code FOR UPDATE} 行锁之后获取，并持有至当前单连接事务
     * {@code commit()} / {@code rollback()} 完成，供 {@link UnitRuntimeService} 与第 8 层 {@code RunRuntimeService} 共用同一把静态公平锁。
     */
    private static final ReentrantLock CROSS_EXECUTION_SHARED_LEDGER_LOCK = new ReentrantLock(true);

    public static ReentrantLock sharedCrossExecutionLedgerLock() {
        return CROSS_EXECUTION_SHARED_LEDGER_LOCK;
    }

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

    public AiRuntimeService aiService() {
        return aiService;
    }

    public SrcRuntimeService srcService() {
        return srcService;
    }

    public InstRuntimeService instService() {
        return instService;
    }

    public ProbRuntimeService probService() {
        return probService;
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

    /**
     * 验证台 {@code unit.list_field} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public ListFieldResult listFieldFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.list_field 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, LIST_FIELD_REQUIRED_KEYS, LIST_FIELD_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② field -> ③ params -> ④ enter_children -> ⑤ model_instance / prompt_version -> ⑥ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            String fieldIdent = requireIdentifierLex(body.get("field"));
            ObjectNode paramsObj = validateOptionalParamsLayer2(body);

            boolean enterChildren = true;
            if (body.has("enter_children")) {
                JsonNode ecNode = body.get("enter_children");
                if (ecNode == null || !ecNode.isBoolean()) {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "enter_children 必须是 JSON 布尔值"
                    );
                }
                enterChildren = ecNode.booleanValue();
            }

            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeListFieldSingleTx(
                    instanceId,
                    fieldIdent,
                    paramsObj,
                    enterChildren,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_LIST_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.list_field} 入口（支持注入 {@code RealModelInvocationBackend} 或任意 {@link AiInvocationBackend}；
     * {@code enterChildren} 传 {@code null} 时按默认 {@code true} 处理）。
     */
    public ListFieldResult listField(
            String instanceId,
            String field,
            Map<String, JsonNode> rawParams,
            Boolean enterChildren,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            validateProgrammaticInstanceAndFieldLex(instanceId, field);
            ObjectNode paramsObj = validateProgrammaticParamsLayer2(rawParams);
            boolean effectiveEnterChildren = enterChildren == null || enterChildren;
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeListFieldSingleTx(
                    instanceId,
                    field,
                    paramsObj,
                    effectiveEnterChildren,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_LIST_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 验证台 {@code unit.ref_field} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public RefFieldResult refFieldFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.ref_field 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, REF_FIELD_REQUIRED_KEYS, REF_FIELD_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② field -> ③ params -> ④ model_instance / prompt_version -> ⑤ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            String fieldIdent = requireIdentifierLex(body.get("field"));
            ObjectNode paramsObj = validateOptionalParamsLayer2(body);
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeRefFieldSingleTx(
                    instanceId,
                    fieldIdent,
                    paramsObj,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REF_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.ref_field} 入口（支持注入 {@code RealModelInvocationBackend} 或任意 {@link AiInvocationBackend}）。
     */
    public RefFieldResult refField(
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

            return executeRefFieldSingleTx(
                    instanceId,
                    field,
                    paramsObj,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REF_FIELD, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 验证台 {@code unit.type_check} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public TypeCheckResult typeCheckFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.type_check 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, TYPE_CHECK_REQUIRED_KEYS, TYPE_CHECK_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② params -> ③ check_index -> ④ model_instance / prompt_version -> ⑤ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            ObjectNode paramsObj = validateOptionalParamsLayer2(body);

            Integer checkIndex = null;
            if (body.has("check_index")) {
                JsonNode ciNode = body.get("check_index");
                if (ciNode == null
                        || !ciNode.isIntegralNumber()
                        || !ciNode.canConvertToInt()
                        || ciNode.intValue() < 1) {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "check_index 必须是 >= 1 的 32 位正整数"
                    );
                }
                checkIndex = ciNode.intValue();
            }

            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeTypeCheckSingleTx(
                    instanceId,
                    paramsObj,
                    checkIndex,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_TYPE_CHECK, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.type_check} 入口（支持注入任意 {@link AiInvocationBackend}；{@code checkIndex} 为 {@code null}
     * 时按 {@code 1..k} 全部判定，非 {@code null} 时须 {@code >= 1}）。
     */
    public TypeCheckResult typeCheck(
            String instanceId,
            Map<String, JsonNode> rawParams,
            Integer checkIndex,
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
            ObjectNode paramsObj = validateProgrammaticParamsLayer2(rawParams);
            if (checkIndex != null && checkIndex < 1) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "check_index 必须 >= 1: " + checkIndex
                );
            }
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeTypeCheckSingleTx(
                    instanceId,
                    paramsObj,
                    checkIndex,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_TYPE_CHECK, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 验证台 {@code unit.regenerate} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public RegenerateResult regenerateFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.regenerate 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, REGENERATE_REQUIRED_KEYS, REGENERATE_ALLOWED_KEYS, hasState);

            // 第 2 层：① target_instance_id -> ② trigger -> ③ reason -> ④ previous_problem_id
            //        -> ⑤ root_params -> ⑥ model_instance / prompt_version -> ⑦ fake_ai
            String targetInstanceId = requireInstanceIdLex(body.get("target_instance_id"));
            String trigger = validateRegenerateTriggerLayer2(body.get("trigger"));
            String reason = body.has("reason")
                    ? validateRegenerateReasonLayer2(body.get("reason"), trigger)
                    : null;
            String previousProblemId = body.has("previous_problem_id")
                    ? requireProblemIdLex(body.get("previous_problem_id"))
                    : null;
            ObjectNode rootParamsObj = validateOptionalRootParamsLayer2(body);
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeRegenerateSingleTx(
                    targetInstanceId,
                    trigger,
                    reason,
                    previousProblemId,
                    rootParamsObj,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REGENERATE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.regenerate} 入口（支持注入任意 {@link AiInvocationBackend}）。
     */
    public RegenerateResult regenerate(
            String targetInstanceId,
            String trigger,
            String reason,
            String previousProblemId,
            Map<String, JsonNode> rawRootParams,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            ValidatedRegenerateArgs args = validateProgrammaticRegenerateLayer2(
                    targetInstanceId,
                    trigger,
                    reason,
                    previousProblemId,
                    rawRootParams,
                    modelInstance,
                    promptVersion
            );
            return executeRegenerateSingleTx(
                    args.targetInstanceId(),
                    args.trigger(),
                    args.reason(),
                    args.previousProblemId(),
                    args.rootParamsObj(),
                    args.modelInstance(),
                    args.promptVersion(),
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REGENERATE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 在调用方已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上执行 {@code unit.regenerate}
     *（供同事务编排及步骤 5.8 第 8 层执行器复用）。
     */
    public RegenerateResult regenerateOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String targetInstanceId,
            String trigger,
            String reason,
            String previousProblemId,
            Map<String, JsonNode> rawRootParams,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(backend, "backend");
        try {
            ValidatedRegenerateArgs args = validateProgrammaticRegenerateLayer2(
                    targetInstanceId,
                    trigger,
                    reason,
                    previousProblemId,
                    rawRootParams,
                    modelInstance,
                    promptVersion
            );
            ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(
                            conn,
                            lockedExecutionRowId
                    )
                    .orElseThrow(() -> UnitException.precheck(
                            UnitErrorCode.INSTANCE_NOT_FOUND,
                            "未找到复合实例所属执行: " + targetInstanceId
                    ));
            return executeRegenerateOnLockedConnection(
                    conn,
                    lockedExecutionRowId,
                    lockedMeta,
                    args.targetInstanceId(),
                    args.trigger(),
                    args.reason(),
                    args.previousProblemId(),
                    args.rootParamsObj(),
                    args.modelInstance(),
                    args.promptVersion(),
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_REGENERATE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 验证台 {@code unit.render} JSON 入口（纯只读按值渲染，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public RenderResult renderFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.render 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, RENDER_REQUIRED_KEYS, RENDER_ALLOWED_KEYS, hasState);

            // 第 2 层：instance_id 词法校验
            String instanceId = requireInstanceIdLex(body.get("instance_id"));

            // 第 3 层：REPEATABLE_READ 一致性只读快照 + 无条件回滚
            return executeRenderReadSnapshot(instanceId);
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RENDER, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.render} 只读按值渲染入口（开启一致性只读快照事务并在末尾无条件回滚）。
     */
    public RenderResult render(String instanceId) {
        try {
            if (instanceId == null || !LexChars.isInstanceId(instanceId)) {
                throw UnitException.precheck(
                        UnitErrorCode.INSTANCE_ID_INVALID,
                        "instance_id 词法不合法: " + instanceId
                );
            }
            return executeRenderReadSnapshot(instanceId);
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RENDER, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 在调用方给定的事务连接上执行 {@code unit.render} 纯只读按值渲染（不读取 {@code run_plan}，
     * 允许活跃、{@code "已完成"}、{@code voided == true} 及全部 7 种 {@code R6} 内置 {@code def/core/*} 复合实例）。
     */
    public RenderResult renderOnConnection(Connection conn, String instanceId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        try {
            if (instanceId == null || !LexChars.isInstanceId(instanceId)) {
                throw UnitException.precheck(
                        UnitErrorCode.INSTANCE_ID_INVALID,
                        "instance_id 词法不合法: " + instanceId
                );
            }
            if (instanceId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                throw UnitException.precheck(
                        UnitErrorCode.INSTANCE_NOT_FOUND,
                        "未找到复合实例: " + instanceId
                );
            }
            long executionRowId = findExecutionRowIdOfCompositeOrThrow(conn, instanceId);
            InstanceRenderContext renderCtx = InstanceRenderContext.onConnection(conn, executionRowId);
            InstanceSnapshot target = renderCtx.findComposite(instanceId);
            if (target == null) {
                throw UnitException.precheck(
                        UnitErrorCode.INSTANCE_NOT_FOUND,
                        "未找到复合实例: " + instanceId
                );
            }
            String rendered = InstanceSentenceRenderer.renderCompositeInstance(renderCtx, instanceId);
            return new RenderResult(
                    target.instanceId(),
                    target.position(),
                    target.type(),
                    rendered
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RENDER, ex.errorCode());
            throw ex;
        }
    }

    private RenderResult executeRenderReadSnapshot(String instanceId) {
        if (instanceId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }
        return JdbcTransactions.readConsistentSnapshot(
                dataSource,
                conn -> renderOnConnection(conn, instanceId)
        );
    }

    /**
     * 验证台 {@code unit.reconstruct} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public ReconstructResult reconstructFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.reconstruct 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, RECONSTRUCT_REQUIRED_KEYS, RECONSTRUCT_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② bubble_unassigned -> ③ root_params -> ④ model_instance / prompt_version -> ⑤ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));

            boolean bubbleUnassigned = true;
            if (body.has("bubble_unassigned")) {
                JsonNode bNode = body.get("bubble_unassigned");
                if (bNode == null || !bNode.isBoolean()) {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "bubble_unassigned 必须是 JSON 布尔值"
                    );
                }
                bubbleUnassigned = bNode.booleanValue();
            }

            ObjectNode rootParamsObj = validateOptionalRootParamsLayer2(body);
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeReconstructSingleTx(
                    instanceId,
                    bubbleUnassigned,
                    rootParamsObj,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RECONSTRUCT, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.reconstruct} 入口（支持注入任意 {@link AiInvocationBackend}；
     * {@code bubbleUnassigned} 为 {@code null} 时按默认 {@code true} 处理）。
     */
    public ReconstructResult reconstruct(
            String instanceId,
            Boolean bubbleUnassigned,
            Map<String, JsonNode> rawRootParams,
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
            boolean effectiveBubble = bubbleUnassigned == null || bubbleUnassigned;
            ObjectNode rootParamsObj = validateProgrammaticParamsLayer2(rawRootParams);
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeReconstructSingleTx(
                    instanceId,
                    effectiveBubble,
                    rootParamsObj,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RECONSTRUCT, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 验证台 {@code unit.guide_question} JSON 入口（步骤 6.2，第 D 级运行态，假 AI 脚本驱动）。
     */
    public GuideQuestionResult guideQuestionFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.guide_question 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, GUIDE_QUESTION_REQUIRED_KEYS, GUIDE_QUESTION_ALLOWED_KEYS, hasState);

            // 第 2 层：① execution_id -> ② root_params -> ③ model_instance / prompt_version -> ④ fake_ai
            JsonNode execIdNode = body.get("execution_id");
            if (execIdNode == null || !execIdNode.isTextual() || !LexChars.isInstanceId(execIdNode.textValue())) {
                throw UnitException.precheck(
                        UnitErrorCode.EXECUTION_ID_INVALID,
                        "execution_id 词法不合法"
                );
            }
            String executionId = execIdNode.textValue();
            ObjectNode rootParamsObj = validateOptionalRootParamsLayer2(body);
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeGuideQuestionSingleTx(
                    executionId,
                    rootParamsObj,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_GUIDE_QUESTION, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.guide_question} 入口（支持注入任意 {@link AiInvocationBackend}）。
     */
    public GuideQuestionResult guideQuestion(
            String executionId,
            Map<String, JsonNode> rawRootParams,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            if (executionId == null || !LexChars.isInstanceId(executionId)) {
                throw UnitException.precheck(
                        UnitErrorCode.EXECUTION_ID_INVALID,
                        "execution_id 词法不合法: " + executionId
                );
            }
            ObjectNode rootParamsObj = validateProgrammaticParamsLayer2(rawRootParams);
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeGuideQuestionSingleTx(
                    executionId,
                    rootParamsObj,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_GUIDE_QUESTION, ex.errorCode());
            throw ex;
        }
    }

    private GuideQuestionResult executeGuideQuestionSingleTx(
            String executionId,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        if (executionId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.EXECUTION_NOT_FOUND,
                    "未找到执行记录: " + executionId
            );
        }
        Long precheckedExecRowId = JdbcTransactions.read(
                dataSource,
                conn -> LinkRuntimeService.findExecutionRowIdByIdent(conn, executionId)
        );
        if (precheckedExecRowId == null) {
            throw UnitException.precheck(
                    UnitErrorCode.EXECUTION_NOT_FOUND,
                    "未找到执行记录: " + executionId
            );
        }

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            boolean crossExecLocked = false;
            try {
                ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(
                                conn,
                                precheckedExecRowId
                        )
                        .orElseThrow(() -> UnitException.precheck(
                                UnitErrorCode.EXECUTION_NOT_FOUND,
                                "未找到执行记录: " + executionId
                        ));
                if (!lockedMeta.record().executionId().equals(executionId)) {
                    throw UnitException.precheck(
                            UnitErrorCode.EXECUTION_NOT_FOUND,
                            "未找到执行记录: " + executionId
                    );
                }

                CROSS_EXECUTION_SHARED_LEDGER_LOCK.lock();
                crossExecLocked = true;

                GuideQuestionResult result = executeGuideQuestionOnLockedConnection(
                        conn,
                        precheckedExecRowId,
                        lockedMeta,
                        rawRootParamsObj,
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
            throw new DbAccessException("执行 unit.guide_question 访问数据库失败: " + ex.getMessage(), ex);
        }
    }

    private GuideQuestionResult executeGuideQuestionOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        ExecutionRecord execRecord = lockedMeta.record();
        // 第 3 层 ②：status == "执行中"
        if (execRecord.status() != ExecutionStatus.RUNNING) {
            throw UnitException.precheck(
                    UnitErrorCode.EXECUTION_STATE_INVALID,
                    "仅处于 '执行中' 的执行允许生成引导问题，当前状态为 " + execRecord.status().label()
            );
        }

        // 第 3 层 ③：先检查存活根实例存在性（严格先于计划加载与 root_params 语义核对）
        List<InstanceSnapshot> composites =
                InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(conn, lockedExecRowId);
        InstanceSnapshot activeRootInitial = null;
        for (InstanceSnapshot snap : composites) {
            if (snap.nodeKind() == InstanceNodeKind.COMPOSITE
                    && snap.parentInstanceId() == null
                    && !snap.voided()) {
                if (activeRootInitial != null) {
                    throw new StateRejectedException("执行 " + execRecord.executionId() + " 存在多个未作废根实例");
                }
                activeRootInitial = snap;
            }
        }
        if (activeRootInitial == null) {
            throw UnitException.precheck(
                    UnitErrorCode.ROOT_INSTANCE_NOT_FOUND,
                    "当前执行不存在未作废的存活根实例: " + execRecord.executionId()
            );
        }

        PlanSnapshotIndex planIndex = loadOrDerivePlanOnConnection(conn, execRecord);
        ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                conn,
                lockedExecRowId,
                execRecord,
                planIndex,
                srcService,
                instService,
                probService
        );
        InstanceSnapshot activeRoot = Objects.requireNonNull(ctx.findActiveRootInstance());
        CompositeTypeDef rootDef = ctx.requireCompositeTypeDef(activeRoot.type());
        TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
        if (rootTp == null) {
            throw new StateRejectedException("执行计划中未包含根实例类型条目: " + activeRoot.type());
        }

        // 第 3 层 ④：根实例参数语义核对
        try {
            DependencyPredicates.validateAndBindParamsLayer3(ctx, rootDef, rootTp, rawRootParamsObj);
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }

        // 第 3 层 ⑤：按字段交错活跃树先序定位首项待引导问题（严格先于模型存在/启用检查）
        GuideTargetSelector.SelectedGuideTarget selected = GuideTargetSelector.selectNextAwaitingGuideTarget(ctx);
        if (selected == null) {
            throw UnitException.precheck(
                    UnitErrorCode.NO_GUIDANCE_PENDING,
                    "当前执行活跃实例树不存在待引导问题: " + execRecord.executionId()
            );
        }

        // 第 3 层 ⑥：核对模型存在且已启用
        ResolvedModelProvider provider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        return invokeGuideQuestionOnSelectedTarget(
                ctx,
                selected,
                rawRootParamsObj,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
    }

    /**
     * 在已持有执行锁、选定首项待引导目标并通过模型校验后，执行位置列宽预检、字段模式推导（含 0 候选引用降级开放题）
     * 与 {@code "生成引导问题"} 单连接 AI 调用（供内核 {@code unit.guide_question} 与业务 HTTP 接口同源调用）。
     */
    public GuideQuestionResult invokeGuideQuestionOnSelectedTarget(
            ExecutionScheduleContext ctx,
            GuideTargetSelector.SelectedGuideTarget selected,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        InstanceSnapshot askingInst = selected.hostInstance();
        String askingField = selected.askingField();
        List<String> askedQuestions = selected.askedQuestions();
        ProblemSnapshot probSnap = selected.problem();
        String askingPos = askingInst.position();

        // 第 3 层 ⑦：调用 AI 前预检 askingPos + "/" + askingField <= 512，超限整单回滚零副作用
        String logInstancePosition = requireValidLogInstancePosition(askingInst, askingField);

        Map<String, BoundParam> askingBound;
        try {
            askingBound = DependencyPredicates.deriveAllBoundParamsAlongAncestors(
                            ctx,
                            askingInst,
                            rawRootParamsObj
                    )
                    .get(askingInst.instanceId());
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }

        CompositeTypeDef askDef = ctx.requireCompositeTypeDef(askingInst.type());
        TypePlanEntry askTp = Objects.requireNonNull(ctx.planIndex().typePlan(askingInst.type()));
        FieldDef fDef = Objects.requireNonNull(findDeclaredField(askDef, askingField));
        FieldPlanEntry fPlan = Objects.requireNonNull(askTp.field(askingField));

        Quantity fq = fDef.quantity();
        String vk = fPlan.valueKind();
        String effFillMode = "抽取";
        ArrayNode effOptions = null;
        String effBaseType = null;

        if (fq != Quantity.LIST) {
            if ("引用".equals(vk)) {
                List<RefCandidate> cands = getRefTargetCandidates(ctx, askingInst, fDef, askingBound);
                if (!cands.isEmpty()) {
                    effFillMode = "选择";
                    effOptions = buildRefSelectOptions(cands);
                }
            } else if ("内置值类型".equals(vk)) {
                if ("选择".equals(fPlan.fillMode())) {
                    effFillMode = "选择";
                    effOptions = buildValueSelectOptions(fDef);
                } else {
                    effFillMode = "抽取";
                    effBaseType = fDef.type().format();
                }
            }
        }

        ObjectNode fldObj = NF.objectNode();
        fldObj.put("name", fDef.name());
        if (fDef.description() != null) {
            fldObj.put("description", fDef.description());
        }
        fldObj.put("fill_mode", effFillMode);
        if ("抽取".equals(effFillMode)) {
            if (effBaseType != null) {
                ObjectNode typeObj = NF.objectNode();
                typeObj.put("base", effBaseType);
                fldObj.set("type", typeObj);
            }
        } else {
            fldObj.set("options", effOptions);
        }

        ArrayNode askedArr = NF.arrayNode(askedQuestions.size());
        for (String q : askedQuestions) {
            askedArr.add(q);
        }

        ObjectNode aiInput = NF.objectNode();
        aiInput.set("problem", UnitValueCodec.projectPreviousProblem(probSnap, true));
        aiInput.set("field", fldObj);
        aiInput.set("asked_questions", askedArr);

        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.GENERATE_GUIDE_QUESTION.label(),
                logInstancePosition,
                aiInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                null
        );
        JsonNode aiOut = callResult.output();
        ArrayNode outOptions = "选择".equals(effFillMode)
                ? ((ArrayNode) aiOut.get("options")).deepCopy()
                : null;

        return new GuideQuestionResult(
                ctx.executionId(),
                probSnap.problemId(),
                askingInst.instanceId(),
                askingPos,
                askingField,
                effFillMode,
                askedQuestions,
                aiOut.get("question").textValue(),
                outOptions
        );
    }

    /**
     * {@code "影响范围判定"} 同连接 AI 调用结果（供第 7 层 {@code unit.impact_scope} 与第 8 层 {@code run.answer_with_impact} 单一真源复用）。
     */
    public record ImpactScopeAiOutcome(
            JsonNode output,
            boolean propagate,
            String reason,
            List<String> evidencePositions,
            InstanceSnapshot targetInstance
    ) {
    }

    private record ImpactAnswerDocRow(
            long rowId,
            MaterialSourceKind sourceKind,
            String content
    ) {
    }

    /**
     * 验证台 {@code unit.impact_scope} JSON 入口（步骤 6.3，第 D 级运行态，假 AI 脚本驱动）。
     */
    public ImpactScopeResult impactScopeFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.impact_scope 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, IMPACT_SCOPE_REQUIRED_KEYS, IMPACT_SCOPE_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② problem_id -> ③ asking_field -> ④ answer_doc -> ⑤ question_text -> ⑥ model/prompt -> ⑦ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            String problemId = requireProblemIdLex(body.get("problem_id"));
            String explicitAskingField = body.has("asking_field")
                    ? requireIdentifierLex(body.get("asking_field"))
                    : null;
            MaterialPosition answerDocMp = validateAnswerDocLayer2(body.get("answer_doc"));
            String questionText = validateQuestionTextLayer2(body.get("question_text"));
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeImpactScopeSingleTx(
                    instanceId,
                    problemId,
                    explicitAskingField,
                    answerDocMp,
                    questionText,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.impact_scope} 入口（支持注入任意 {@link AiInvocationBackend}）。
     */
    public ImpactScopeResult impactScope(
            String instanceId,
            String problemId,
            String askingField,
            String answerDoc,
            String questionText,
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
            if (problemId == null || ProbRuntimeService.tryParseProblemId(problemId) == null) {
                throw UnitException.precheck(
                        UnitErrorCode.PROBLEM_ID_INVALID,
                        "problem_id 词法不合法: " + problemId
                );
            }
            if (askingField != null && !LexChars.isIdentifier(askingField)) {
                throw UnitException.precheck(
                        UnitErrorCode.IDENTIFIER_INVALID,
                        "asking_field 词法不合法: " + askingField
                );
            }
            MaterialPosition answerDocMp = parseWholeAnswerDocOrThrow(answerDoc);
            if (!InstRuntimeService.isPlainTextValid(questionText, true)) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "question_text 必须是非空白且不含控制字符的文本"
                );
            }
            String effectiveMi = validateProgrammaticModelInstance(modelInstance);
            String effectivePv = validateProgrammaticPromptVersion(promptVersion);

            return executeImpactScopeSingleTx(
                    instanceId,
                    problemId,
                    askingField,
                    answerDocMp,
                    questionText,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, ex.errorCode());
            throw ex;
        }
    }

    private ImpactScopeResult executeImpactScopeSingleTx(
            String instanceId,
            String problemId,
            String explicitAskingField,
            MaterialPosition answerDocMp,
            String questionText,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_IMPACT_SCOPE,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeImpactScopeOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        instanceId,
                        problemId,
                        explicitAskingField,
                        answerDocMp,
                        questionText,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private ImpactScopeResult executeImpactScopeOnLockedConnection(
            Connection conn,
            long lockedExecutionRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            String problemId,
            String explicitAskingField,
            MaterialPosition answerDocMp,
            String questionText,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        long executionRowId = findExecutionRowIdOfCompositeOrThrow(conn, instanceId);
        if (executionRowId != lockedExecutionRowId) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }
        ExecutionRecord execRecord = lockedMeta.record();

        // 第 3 层 ①–③：实例存在性 -> G4 不可变拦截 -> R6 内置类型拦截
        List<InstanceSnapshot> initialComposites =
                InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(conn, executionRowId);
        InstanceSnapshot askingInitial = null;
        for (InstanceSnapshot snap : initialComposites) {
            if (instanceId.equals(snap.instanceId())) {
                askingInitial = snap;
                break;
            }
        }
        if (askingInitial == null) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }
        if (askingInitial.status() == InstanceStatus.COMPLETED || askingInitial.voided()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_IMMUTABLE,
                    "已完成或已作废实例不可执行影响范围判定 (G4): " + instanceId
            );
        }
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(askingInitial.type())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "内置定义部件复合实例不接受运行单元调用: " + askingInitial.type()
            );
        }

        // 第 3 层 ④：加载或即时推导执行计划快照，并在本执行问题列表中查找 problem_id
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
        InstanceSnapshot askingInst = Objects.requireNonNull(ctx.findComposite(instanceId));

        ProblemSnapshot probSnap = null;
        for (ProblemSnapshot p : ctx.queryProblems()) {
            if (p.problemId().equals(problemId)) {
                probSnap = p;
                break;
            }
        }
        if (probSnap == null) {
            throw UnitException.precheck(
                    UnitErrorCode.PROBLEM_NOT_FOUND,
                    "本执行中未找到问题记录: " + problemId
            );
        }

        // 第 3 层 ⑤：问题必须处于当前活跃树上的未结待引导状态，且其宿主复合实例精确等于 instance_id
        GuideTargetSelector.AwaitingGuideProblemInfo pInfo =
                GuideTargetSelector.resolveAwaitingGuideProblemInfo(ctx, problemId);
        if (pInfo == null || !pInfo.hostInstance().instanceId().equals(instanceId)) {
            throw UnitException.precheck(
                    UnitErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                    "目标问题当前不处于实例 " + instanceId + " 上的活跃待引导状态: " + problemId
            );
        }

        // 第 3 层 ⑥：确定当次提问字段 chosenAf
        TypePlanEntry askTp = planIndex.typePlan(askingInst.type());
        if (askTp == null) {
            throw new StateRejectedException("执行计划中未包含提问实例类型条目: " + askingInst.type());
        }
        final String chosenAf;
        if (explicitAskingField != null) {
            if (!askTp.fieldOrder().contains(explicitAskingField)) {
                throw UnitException.precheck(
                        UnitErrorCode.FIELD_NOT_DECLARED,
                        "提问实例类型 " + askingInst.type() + " 未声明字段: " + explicitAskingField
                );
            }
            if (!pInfo.fields().contains(explicitAskingField)) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "字段 " + explicitAskingField + " 不属于问题 " + problemId + " 的待引导字段集合"
                );
            }
            chosenAf = explicitAskingField;
        } else {
            List<AnnotationRowSnapshot> execAnns = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                    conn,
                    executionRowId
            );
            chosenAf = GuideTargetSelector.selectFieldAndHistoryForProblem(
                            ctx.queryProblems(),
                            execAnns,
                            probSnap,
                            pInfo.fields()
                    )
                    .askingField();
        }

        // 第 3 层 ⑦：核对 answer_doc 在本执行素材文档表中存在、来源为 "用户补充"、尚未绑定既有注解且字段名未超列宽
        String answerDocPos = answerDocMp.format();
        ImpactAnswerDocRow docRow = queryMaterialDocForImpactOnConnection(conn, executionRowId, answerDocMp.doc());
        if (docRow == null) {
            throw UnitException.precheck(
                    UnitErrorCode.MATERIAL_DOC_NOT_FOUND,
                    "本执行中未找到素材文档: " + answerDocPos
            );
        }
        if (docRow.sourceKind() != MaterialSourceKind.USER_SUPPLEMENT) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "answer_doc 来源必须为 '用户补充': " + answerDocPos
            );
        }
        if (isMaterialDocOccupiedByAnnotationOnConnection(conn, executionRowId, docRow.rowId())) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "同一执行内同一补充素材文档不可重复关联人工注解: " + answerDocPos
            );
        }
        if (chosenAf.length() > RunAnnotationRepository.MAX_ASKING_FIELD_IDENT_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "asking_field 超过 128 列宽上限: " + chosenAf.length()
            );
        }

        // 第 3 层 ⑧：核对模型实例存在且已启用
        ResolvedModelProvider provider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        // 第 3 层 ⑨：构造活跃业务复合祖先链并调用 "影响范围判定"（在 [answerDocPos] 单文档内唯一定位依据）
        ImpactScopeAiOutcome impactAi = invokeImpactScopeAiOnConnection(
                ctx,
                askingInst,
                answerDocPos,
                docRow.content(),
                questionText,
                modelInstance,
                promptVersion,
                provider,
                backend
        );

        // 第 3 层 ⑩：写入不带重生成起止 ID 的 NO_PROPAGATE 或 PROPAGATED 人工注解
        long askingInstRowId = queryCompositeInstanceRowIdOnConnection(conn, executionRowId, askingInst.instanceId());
        long problemRowId = queryProblemRowIdOnConnection(conn, executionRowId, probSnap.problemNo());
        if (!impactAi.propagate()) {
            AnnotationRowSnapshot annSnap = RunAnnotationRepository.insertOnConnection(
                    conn,
                    executionRowId,
                    ctx.executionId(),
                    askingInstRowId,
                    askingInst.instanceId(),
                    askingInst.position(),
                    chosenAf,
                    problemRowId,
                    probSnap.problemId(),
                    docRow.rowId(),
                    answerDocPos,
                    questionText,
                    AnnotationImpactStatus.NO_PROPAGATE,
                    null,
                    null,
                    null,
                    null,
                    impactAi.reason(),
                    null,
                    null,
                    null,
                    null
            );
            return new ImpactScopeResult(
                    annSnap,
                    false,
                    askingInst.instanceId(),
                    askingInst.position()
            );
        }

        InstanceSnapshot targetInst = Objects.requireNonNull(impactAi.targetInstance());
        long targetInstRowId = queryCompositeInstanceRowIdOnConnection(conn, executionRowId, targetInst.instanceId());
        AnnotationRowSnapshot annSnap = RunAnnotationRepository.insertOnConnection(
                conn,
                executionRowId,
                ctx.executionId(),
                askingInstRowId,
                askingInst.instanceId(),
                askingInst.position(),
                chosenAf,
                problemRowId,
                probSnap.problemId(),
                docRow.rowId(),
                answerDocPos,
                questionText,
                AnnotationImpactStatus.PROPAGATED,
                targetInstRowId,
                targetInst.instanceId(),
                targetInst.position(),
                impactAi.evidencePositions(),
                impactAi.reason(),
                null,
                null,
                null,
                null
        );
        return new ImpactScopeResult(
                annSnap,
                true,
                targetInst.instanceId(),
                targetInst.position()
        );
    }

    /**
     * 构造自 {@code askingInst} 沿 {@code parentInstanceId} 向上的未作废业务复合祖先链并调用 {@code "影响范围判定"} AI
     *（{@code evidence_quotes} 严格仅在 {@code [answerDocPos]} 单文档范围内唯一定位并保序去重；供第 7 层与第 8 层同源调用）。
     */
    public ImpactScopeAiOutcome invokeImpactScopeAiOnConnection(
            ExecutionScheduleContext ctx,
            InstanceSnapshot askingInst,
            String answerDocPos,
            String answerText,
            String questionText,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(askingInst, "askingInst");
        Objects.requireNonNull(answerDocPos, "answerDocPos");
        Objects.requireNonNull(answerText, "answerText");
        Objects.requireNonNull(questionText, "questionText");

        String logInstancePosition = requireValidLogInstanceLevelPosition(askingInst);

        List<InstanceSnapshot> chain = new ArrayList<>();
        InstanceSnapshot cur = askingInst;
        Set<String> visited = new HashSet<>();
        while (cur != null && visited.add(cur.instanceId())) {
            if (cur.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(cur.type())) {
                break;
            }
            chain.add(cur);
            String parentId = cur.parentInstanceId();
            cur = parentId != null ? ctx.findComposite(parentId) : null;
        }

        ArrayNode instItems = NF.arrayNode(chain.size());
        Map<String, InstanceSnapshot> instByPos = new LinkedHashMap<>(chain.size());
        for (InstanceSnapshot cInst : chain) {
            CompositeTypeDef cDef = ctx.requireCompositeTypeDef(cInst.type());
            String cPos = cInst.position();
            instByPos.put(cPos, cInst);
            ObjectNode item = NF.objectNode();
            item.put("position", cPos);
            item.put("type_name", cDef.name());
            if (cDef.description() != null) {
                item.put("type_description", cDef.description());
            }
            item.put("rendered_sentence", InstanceSentenceRenderer.renderCompositeInstance(ctx, cInst.instanceId()));
            instItems.add(item);
        }

        ObjectNode aiInput = NF.objectNode();
        aiInput.put("annotation_text", answerText);
        aiInput.put("question_text", questionText);
        aiInput.set("instances", instItems);

        List<String> scopePositions = List.of(answerDocPos);
        List<String> evidencePositionsHolder = new ArrayList<>();
        AiOutputPostValidator postValidator = canonOut -> {
            evidencePositionsHolder.clear();
            if (canonOut.get("propagate").booleanValue()) {
                List<String> rawLocated = new ArrayList<>();
                for (JsonNode qtNode : canonOut.get("evidence_quotes")) {
                    rawLocated.add(locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            scopePositions,
                            qtNode.textValue()
                    ));
                }
                evidencePositionsHolder.addAll(dedupPreserveOrder(rawLocated));
            }
        };

        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.DETERMINE_IMPACT_SCOPE.label(),
                logInstancePosition,
                aiInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        JsonNode impOut = callResult.output();
        boolean propagate = impOut.get("propagate").booleanValue();
        String reason = impOut.get("reason").textValue();
        if (!propagate) {
            return new ImpactScopeAiOutcome(impOut, false, reason, null, null);
        }
        String targetPos = impOut.get("target_position").textValue();
        InstanceSnapshot targetInst = Objects.requireNonNull(
                instByPos.get(targetPos),
                "影响范围判定输出的 target_position 未命中当次祖先链: " + targetPos
        );
        return new ImpactScopeAiOutcome(
                impOut,
                true,
                reason,
                List.copyOf(evidencePositionsHolder),
                targetInst
        );
    }

    private static MaterialPosition validateAnswerDocLayer2(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw UnitException.precheck(
                    UnitErrorCode.MATERIAL_POSITION_INVALID,
                    "answer_doc 必须是合法素材位置字符串"
            );
        }
        return parseWholeAnswerDocOrThrow(node.textValue());
    }

    private static MaterialPosition parseWholeAnswerDocOrThrow(String rawAnswerDoc) {
        if (rawAnswerDoc == null) {
            throw UnitException.precheck(
                    UnitErrorCode.MATERIAL_POSITION_INVALID,
                    "answer_doc 必须是合法素材位置字符串"
            );
        }
        final MaterialPosition mp;
        try {
            mp = MaterialPosition.parse(rawAnswerDoc);
        } catch (LexException ex) {
            throw UnitException.precheck(
                    UnitErrorCode.MATERIAL_POSITION_INVALID,
                    "answer_doc 素材位置词法不合法: " + rawAnswerDoc,
                    ex
            );
        }
        if (mp.hasRange()) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "answer_doc 必须是整份文档位置（不得携带起止区间）: " + rawAnswerDoc
            );
        }
        return mp;
    }

    private static String validateQuestionTextLayer2(JsonNode node) {
        if (node == null || !node.isTextual() || !InstRuntimeService.isPlainTextValid(node.textValue(), true)) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "question_text 必须是非空白且不含控制字符的文本"
            );
        }
        return node.textValue();
    }

    private static ImpactAnswerDocRow queryMaterialDocForImpactOnConnection(
            Connection conn,
            long executionRowId,
            int docNo
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, source_kind, content FROM run_material_doc WHERE execution_id = ? AND doc_no = ?"
        )) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, docNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ImpactAnswerDocRow(
                        rs.getLong(1),
                        MaterialSourceKind.fromCode(rs.getString(2)),
                        rs.getString(3)
                );
            }
        }
    }

    private static boolean isMaterialDocOccupiedByAnnotationOnConnection(
            Connection conn,
            long executionRowId,
            long materialDocRowId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM run_annotation WHERE execution_id = ? AND material_doc_id = ?"
        )) {
            ps.setLong(1, executionRowId);
            ps.setLong(2, materialDocRowId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static long queryCompositeInstanceRowIdOnConnection(
            Connection conn,
            long executionRowId,
            String instanceIdent
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_instance WHERE execution_id = ? AND ident = ? AND node_kind = 'COMPOSITE'"
        )) {
            ps.setLong(1, executionRowId);
            ps.setString(2, instanceIdent);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到复合实例物理行: " + instanceIdent);
                }
                return rs.getLong(1);
            }
        }
    }

    private static long queryProblemRowIdOnConnection(
            Connection conn,
            long executionRowId,
            int problemNo
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_problem WHERE execution_id = ? AND problem_no = ?"
        )) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, problemNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到问题物理行: p" + problemNo);
                }
                return rs.getLong(1);
            }
        }
    }

    private ReconstructResult executeReconstructSingleTx(
            String instanceId,
            boolean bubbleUnassigned,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_RECONSTRUCT,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeReconstructOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        instanceId,
                        bubbleUnassigned,
                        rawRootParamsObj,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private ReconstructResult executeReconstructOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            boolean bubbleUnassigned,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        long executionRowId = findExecutionRowIdOfCompositeOrThrow(conn, instanceId);
        if (executionRowId != lockedExecRowId) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + instanceId
            );
        }
        ExecutionRecord execRecord = lockedMeta.record();

        // 第 3 层 ①–③：实例存在且为复合实例 -> 可变性核对（G4） -> R6 内置定义部件复合类型拦截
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
                    "已完成或已作废实例不可执行还原检查 (G4): " + instanceId
            );
        }
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(targetInitial.type())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "内置定义部件复合实例不接受运行单元调用: " + targetInitial.type()
            );
        }

        // 第 3 层 ④：加载或即时推导执行计划，并沿活跃祖先链核对绑定每层依据参数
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
        InstanceSnapshot targetInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        if (planIndex.typePlan(targetInst.type()) == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + targetInst.type());
        }

        Map<String, Map<String, BoundParam>> paramsByInst;
        try {
            paramsByInst = new LinkedHashMap<>(
                    DependencyPredicates.deriveAllBoundParamsAlongAncestors(ctx, targetInst, rawRootParamsObj)
            );
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }

        // 第 3 层 ⑤：目标实例已绑定素材非空
        if (targetInst.materials().isEmpty()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                    "目标实例尚未绑定任何素材片段: " + instanceId
            );
        }

        // 第 3 层 ⑥：核对模型实例存在且已启用
        ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        ReconCoordinator coordinator = new ReconCoordinator(this);
        return coordinator.executeUnitReconstruct(
                ctx,
                targetInst,
                paramsByInst,
                bubbleUnassigned,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend
        );
    }

    /**
     * 验证台 {@code unit.lookup} JSON 入口（假 AI 脚本驱动，输入为剥离顶层 {@code state} 后的请求体对象）。
     */
    public LookupResult lookupFromJson(JsonNode rawBody, boolean hasState) {
        try {
            if (rawBody == null || !rawBody.isObject()) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                        "unit.lookup 顶层输入必须是 JSON 对象"
                );
            }
            ObjectNode body = (ObjectNode) rawBody;
            checkBodyLayer1(body, LOOKUP_REQUIRED_KEYS, LOOKUP_ALLOWED_KEYS, hasState);

            // 第 2 层：① instance_id -> ② field -> ③ params -> ④ model_instance / prompt_version -> ⑤ fake_ai
            String instanceId = requireInstanceIdLex(body.get("instance_id"));
            String fieldIdent = requireIdentifierLex(body.get("field"));
            ObjectNode paramsObj = validateOptionalParamsLayer2(body);
            String modelInstance = validateModelInstanceLayer2(body.get("model_instance"));
            String promptVersion = validatePromptVersionLayer2(body.get("prompt_version"));
            FakeAiScript script = validateFakeAiLayer2(body.get("fake_ai"));

            return executeLookupSingleTx(
                    instanceId,
                    fieldIdent,
                    paramsObj,
                    modelInstance,
                    promptVersion,
                    new FakeAiScriptEngine(script)
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_LOOKUP, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code unit.lookup} 入口（支持注入 {@code RealModelInvocationBackend} 或任意 {@link AiInvocationBackend}）。
     */
    public LookupResult lookup(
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

            return executeLookupSingleTx(
                    instanceId,
                    field,
                    paramsObj,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (UnitException ex) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_LOOKUP, ex.errorCode());
            throw ex;
        }
    }

    private ValueSourceKind resolveNormalExtractSourceKind(ExecutionScheduleContext ctx, List<String> materialPositions)
            throws SQLException {
        for (String mp : materialPositions) {
            MaterialReadResult slice = srcService.readDocOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    mp
            );
            if (slice.source() == MaterialSourceKind.USER_SUPPLEMENT) {
                return ValueSourceKind.USER_SUPPLEMENT;
            }
        }
        return ValueSourceKind.ORIGINAL;
    }

    // =========================================================================
    // 0b. 开放供第 8 层 Stage5ExecutionEngine 在同一未提交 Connection 上复用的无事务包装核心委托入口
    // =========================================================================

    /**
     * 同连接推进单值内置值字段或单值引用字段（供第 8 层执行引擎复用，不另开事务）。
     */
    public List<DeferredCheckEntry> runSingleValueOrRefOnConnection(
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
        return runSingleValueOrRefCore(
                ctx,
                initialInst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                fieldPlan,
                modelInstance,
                promptVersion,
                provider,
                backend,
                initialPrevProblem,
                allowAutoRetry,
                causeProblemForNoRetry
        );
    }

    /**
     * 单值必填内置值字段与单值必填引用字段完整三步查找链（本实例抽取/选择 -> 逐层祖先回查 -> 单次推断与推断核验）结果记录。
     */
    public record LookupChainOutcome(
            String resolution,
            List<DeferredCheckEntry> deferredChecks
    ) {
        public LookupChainOutcome {
            Objects.requireNonNull(resolution, "resolution");
            if (!LookupResult.ALLOWED_RESOLUTIONS.contains(resolution)) {
                throw new IllegalArgumentException("非法查找链 resolution: " + resolution);
            }
            deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        }
    }

    /**
     * 同连接推进单值必填内置值字段或单值必填引用字段完整三步查找链（供第 7 层 {@code unit.lookup} 与第 8 层引擎同源复用）。
     */
    public LookupChainOutcome runLookupChainOnConnection(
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
            ProblemSnapshot initialPrevProblem
    ) throws SQLException {
        return runLookupChainCore(
                ctx,
                initialInst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                fieldPlan,
                modelInstance,
                promptVersion,
                provider,
                backend,
                initialPrevProblem
        );
    }

    /**
     * 同连接推进单值静态复合字段（{@code enterChild == false} 时仅定位出处、判定前置自然语言校验、
     * 创建直接子实例并判定父字段自身就绪校验，不内联递归推进子实例）。
     */
    public CompositeCoreOutcome runCompositeFieldOnConnection(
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
            AiInvocationBackend backend,
            ProblemSnapshot initialPrevProblem
    ) throws SQLException {
        return runCompositeFieldCore(
                ctx,
                initialInst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                enterChild,
                enterChild ? ChildRecurseMode.WITH_TYPE_CHECK_56 : null,
                modelInstance,
                promptVersion,
                provider,
                backend,
                initialPrevProblem,
                null
        );
    }

    /**
     * 同连接推进列表字段（{@code enterChildren == false} 时对静态复合列表仅一次性落表创建直接子实例并判定列表自身就绪校验，
     * 不内联递归推进子实例）。
     */
    public ListCoreOutcome runListFieldOnConnection(
            ExecutionScheduleContext ctx,
            InstanceSnapshot initialInst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan,
            boolean enterChildren,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            ProblemSnapshot initialPrevProblem
    ) throws SQLException {
        return runListFieldCore(
                ctx,
                initialInst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                fieldPlan,
                enterChildren,
                enterChildren ? ChildRecurseMode.WITH_TYPE_CHECK_56 : null,
                modelInstance,
                promptVersion,
                provider,
                backend,
                initialPrevProblem,
                null
        );
    }

    /**
     * 同连接判定已确认字段上尚未执行或需复核的落地后 {@code field_checks}。
     */
    public FieldChecksOutcome evaluatePostLandedFieldChecksOnConnection(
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
        return evaluatePostLandedFieldChecks(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                skipCheckAts,
                onlyCheckAts,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
    }

    /**
     * 同连接求值单条已满足判定时机的 {@code type_check}。
     */
    public SingleTypeCheckEvalOutcome evaluateSingleReadyTypeCheckOnConnection(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            CheckDef tcDef,
            CheckPlanEntry tcPlan,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        return evaluateSingleReadyTypeCheck(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                tcDef,
                tcPlan,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
    }

    /**
     * 同连接对无已处理下游消费者的单值值/引用字段执行单次局部重抽与兄弟校验/类型校验复核（返回完整复核防重集合）。
     */
    public LocalReextractOutcome executeLocalReextractForContradictionOnConnection(
            ExecutionScheduleContext ctx,
            String instanceId,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            ProblemSnapshot p1Snap,
            List<String> invFields,
            int upToTcIdx1Based,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        return executeLocalReextractForContradiction(
                ctx,
                instanceId,
                typeDef,
                typePlan,
                boundParams,
                p1Snap,
                invFields,
                upToTcIdx1Based,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
    }

    /**
     * 供第 8 层执行引擎在单连接内执行三步无冲突作废重建的数据库级准备步骤：
     * ① 作废旧起点子树（释放列表项活跃槽位）；
     * ② 创建空 {@code "处理中"} 新起点实例 {@code C'}，将 {@code COMPLETED} 活跃祖先切回 {@code PROCESSING}、原位换绑紧邻父字段，
     *    并沿依赖关系作废及重置受波及后序字段；
     * ③ 统一回填 {@code voided_by = C'} 并返回新实例标识、全部新置作废标识及各层祖先受影响字段信息（不内联推进 {@code C'}，交由引擎第一阶段统一调度）。
     */
    public EngineRegeneratePrepareOutcome prepareRegenerateForEngineOnConnection(
            ExecutionScheduleContext ctx,
            InstanceSnapshot targetInst,
            String startVoidReason
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(targetInst, "targetInst");
        Objects.requireNonNull(startVoidReason, "startVoidReason");
        if (startVoidReason.length() > InstRuntimeService.MAX_VOID_REASON_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "作废原因超过 255 字符列宽上限: length=" + startVoidReason.length()
            );
        }

        String propVoidReason = "因上游依赖重新生成而作废";
        Connection conn = ctx.connection();
        long execRowId = ctx.executionRowId();

        List<InstanceSnapshot> ancestors = new ArrayList<>();
        String curParentId = targetInst.parentInstanceId();
        while (curParentId != null) {
            InstanceSnapshot pSnap = Objects.requireNonNull(ctx.findComposite(curParentId));
            ancestors.add(pSnap);
            curParentId = pSnap.parentInstanceId();
        }

        // ① 第一步：作废旧起点子树（active_marker = NULL, voided_by = NULL）
        List<Long> newlyVoidedRowIds = new ArrayList<>(instService.voidActiveSubtreeRowsOnConnection(
                conn,
                execRowId,
                targetInst.instanceId(),
                startVoidReason,
                null
        ));

        // ② 第二步：创建空 PROCESSING 新起点实例、切回祖先状态、原位换绑父字段并沿依赖传播重置受影响后序字段
        RegeneratedStartInstance newStart = instService.createRegeneratedStartInstanceOnConnection(
                conn,
                execRowId,
                targetInst.instanceId()
        );
        String newId = newStart.ident();

        for (InstanceSnapshot anc : ancestors) {
            if (anc.status() == InstanceStatus.COMPLETED) {
                instService.reopenCompletedInstanceToProcessingOnConnection(conn, execRowId, anc.instanceId());
            }
        }

        if (!ancestors.isEmpty()) {
            InstanceSnapshot p1 = ancestors.get(0);
            instService.rebindParentFieldToRegeneratedChildOnConnection(
                    conn,
                    execRowId,
                    p1.instanceId(),
                    targetInst.parentField(),
                    targetInst.itemSeq(),
                    newStart.rowId()
            );
        }
        ctx.invalidateInstancesCache();

        List<EngineAncestorResetEntry> ancestorResets = new ArrayList<>(ancestors.size());
        boolean childWholeRegenerated = true;
        Set<String> childAffectedFields = null;
        String originFidInParent = targetInst.parentField();

        for (InstanceSnapshot ancMeta : ancestors) {
            String pInstId = ancMeta.instanceId();
            InstanceSnapshot pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
            TypePlanEntry pTp = Objects.requireNonNull(ctx.planIndex().typePlan(pInst.type()));

            Set<String> affectedFields = new LinkedHashSet<>();
            affectedFields.add(originFidInParent);

            List<String> pFieldOrder = pTp.fieldOrder();
            int originFoIdx = pFieldOrder.indexOf(originFidInParent);
            for (int fi = originFoIdx + 1; fi < pFieldOrder.size(); fi++) {
                String fAfter = pFieldOrder.get(fi);
                boolean isAffected = false;
                for (DependencyEdge dep : pTp.dependencies()) {
                    if (!fAfter.equals(dep.toField()) || !"字段".equals(dep.fromKind())) {
                        continue;
                    }
                    String ff = dep.fromField();
                    if (!affectedFields.contains(ff)) {
                        continue;
                    }
                    if (ff.equals(originFidInParent) && !childWholeRegenerated) {
                        List<String> fpSegs = dep.fromPath();
                        if (fpSegs.size() >= 2 && !childAffectedFields.contains(fpSegs.get(1))) {
                            continue;
                        }
                    }
                    isAffected = true;
                    break;
                }
                if (!isAffected) {
                    continue;
                }

                FieldStateSnapshot curRec = Objects.requireNonNull(UnitValueCodec.findFieldState(pInst, fAfter));
                boolean wasUntouchedPending = curRec.status() == FieldStatus.PENDING
                        && curRec.result() == null
                        && (curRec.items() == null || curRec.items().isEmpty());
                if (!wasUntouchedPending) {
                    List<Long> propVoided = instService.voidAndResetFieldForPropagationOnConnection(
                            conn,
                            execRowId,
                            pInstId,
                            fAfter,
                            propVoidReason,
                            newStart.rowId()
                    );
                    newlyVoidedRowIds.addAll(propVoided);
                    ctx.invalidateInstancesCache();
                    pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                }
                affectedFields.add(fAfter);
            }

            ancestorResets.add(new EngineAncestorResetEntry(
                    pInstId,
                    originFidInParent,
                    Collections.unmodifiableSet(new LinkedHashSet<>(affectedFields))
            ));
            childWholeRegenerated = false;
            childAffectedFields = Set.copyOf(affectedFields);
            originFidInParent = pInst.parentField();
        }

        // ③ 第三步：按 run_instance.id ASC 统一回填 voided_by = C'
        List<String> voidedIds = instService.backfillVoidedByAndListIdentsOrderedOnConnection(
                conn,
                execRowId,
                newlyVoidedRowIds,
                newStart.rowId()
        );
        ctx.invalidateInstancesCache();

        return new EngineRegeneratePrepareOutcome(newId, voidedIds, List.copyOf(ancestorResets));
    }

    /**
     * 供同包 {@link ReconCoordinator} 在 {@code unit.reconstruct} 首轮检出遗漏时执行单次三步作废重建。
     */
    RegenerateCoreOutcome executeRegenerateCoreForOmission(
            ExecutionScheduleContext ctx,
            InstanceSnapshot targetInst,
            Map<String, Map<String, BoundParam>> paramsByInst,
            String startVoidReason,
            List<String> injectFields,
            ProblemSnapshot injectProbSnap,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        return executeRegenerateCore(
                ctx,
                targetInst,
                paramsByInst,
                startVoidReason,
                injectFields,
                injectProbSnap,
                null,
                ChildRecurseMode.WITH_TYPE_CHECK_56,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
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

    private static ObjectNode validateOptionalRootParamsLayer2(ObjectNode body) {
        if (!body.has("root_params")) {
            return null;
        }
        JsonNode pRaw = body.get("root_params");
        try {
            DependencyPredicates.validateParamsLayer2(pRaw);
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }
        return (ObjectNode) pRaw;
    }

    private static String validateRegenerateTriggerLayer2(JsonNode node) {
        if (node == null || !node.isTextual() || !REGENERATE_TRIGGERS.contains(node.textValue())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "trigger 必须是 '显式重建' 或 '类型校验矛盾'"
            );
        }
        return node.textValue();
    }

    private static String validateRegenerateReasonLayer2(JsonNode node, String trigger) {
        if (TRIGGER_CONTRADICTION.equals(trigger)) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "trigger 为 '类型校验矛盾' 时禁止传入 reason"
            );
        }
        if (node == null || !node.isTextual() || !InstRuntimeService.isPlainTextValid(node.textValue(), false)) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "reason 必须是不含英文双引号与控制字符的合法普通文本"
            );
        }
        return node.textValue();
    }

    private static String requireProblemIdLex(JsonNode node) {
        if (node == null || !node.isTextual() || ProbRuntimeService.tryParseProblemId(node.textValue()) == null) {
            throw UnitException.precheck(
                    UnitErrorCode.PROBLEM_ID_INVALID,
                    "previous_problem_id 必须是合法问题标识 (p1, p2, ...)"
            );
        }
        return node.textValue();
    }

    private record ValidatedRegenerateArgs(
            String targetInstanceId,
            String trigger,
            String reason,
            String previousProblemId,
            ObjectNode rootParamsObj,
            String modelInstance,
            String promptVersion
    ) {
    }

    private static ValidatedRegenerateArgs validateProgrammaticRegenerateLayer2(
            String targetInstanceId,
            String trigger,
            String reason,
            String previousProblemId,
            Map<String, JsonNode> rawRootParams,
            String modelInstance,
            String promptVersion
    ) {
        if (targetInstanceId == null || !LexChars.isInstanceId(targetInstanceId)) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_ID_INVALID,
                    "target_instance_id 词法不合法: " + targetInstanceId
            );
        }
        if (trigger == null || !REGENERATE_TRIGGERS.contains(trigger)) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "trigger 必须是 '显式重建' 或 '类型校验矛盾': " + trigger
            );
        }
        if (reason != null) {
            if (TRIGGER_CONTRADICTION.equals(trigger) || !InstRuntimeService.isPlainTextValid(reason, false)) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "reason 不合法或在 '类型校验矛盾' 触发下不允许传入"
                );
            }
        }
        if (previousProblemId != null && ProbRuntimeService.tryParseProblemId(previousProblemId) == null) {
            throw UnitException.precheck(
                    UnitErrorCode.PROBLEM_ID_INVALID,
                    "previous_problem_id 词法不合法: " + previousProblemId
            );
        }
        ObjectNode rootParamsObj = validateProgrammaticParamsLayer2(rawRootParams);
        String effectiveMi = validateProgrammaticModelInstance(modelInstance);
        String effectivePv = validateProgrammaticPromptVersion(promptVersion);
        return new ValidatedRegenerateArgs(
                targetInstanceId,
                trigger,
                reason,
                previousProblemId,
                rootParamsObj,
                effectiveMi,
                effectivePv
        );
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

        List<DeferredCheckEntry> deferredChecks = runSingleValueOrRefCore(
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
                enterChild ? ChildRecurseMode.MODE_53_ONLY : null,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend,
                null,
                null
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

    private ListFieldResult executeListFieldSingleTx(
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            boolean enterChildren,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_LIST_FIELD,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeListFieldOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        instanceId,
                        fieldIdent,
                        rawParamsObj,
                        enterChildren,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private ListFieldResult executeListFieldOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            boolean enterChildren,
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

        // 第 3 层 ⑥：字段须为列表（内置值列表、静态复合列表或引用列表），严格优先于 ⑦–⑩
        FieldPlanEntry fieldPlan = typePlan.field(fieldIdent);
        if (fieldPlan == null) {
            throw new StateRejectedException("执行计划类型 " + inst.type() + " 缺少字段条目: " + fieldIdent);
        }
        if (fieldDef.quantity() != Quantity.LIST || !STATIC_LIST_VALUE_KINDS.contains(fieldPlan.valueKind())) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_KIND_MISMATCH,
                    "unit.list_field 仅支持内置值类型、静态复合类型或引用列表字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑦：字段当前状态须为 "待处理"
        FieldStateSnapshot fieldState = UnitValueCodec.findFieldState(inst, fieldIdent);
        if (fieldState == null || fieldState.status() != FieldStatus.PENDING) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_PENDING,
                    "目标列表字段当前不处于待处理状态: " + fieldIdent
            );
        }

        // 第 3 层 ⑧：字段入边依赖与传参来源均已完结解锁
        if (!DependencyPredicates.areFieldDependenciesReady(ctx, inst, typePlan, fieldIdent, boundParams)) {
            throw UnitException.precheck(
                    UnitErrorCode.DEPENDENCY_NOT_READY,
                    "目标列表字段的入边依赖或传参来源尚未完结就绪: " + fieldIdent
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

        ListCoreOutcome outcome = runListFieldCore(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                fieldPlan,
                enterChildren,
                enterChildren ? ChildRecurseMode.MODE_54_STATIC : null,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend
        );

        InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        List<InstanceSnapshot> finalChildren = null;
        if (outcome.isCompListLanded()) {
            List<InstanceSnapshot> childSnaps = new ArrayList<>(outcome.childInstanceIds().size());
            for (String cid : outcome.childInstanceIds()) {
                childSnaps.add(Objects.requireNonNull(ctx.findComposite(cid)));
            }
            finalChildren = List.copyOf(childSnaps);
        }
        List<ProblemSnapshot> allProblems = ctx.queryProblems();
        List<ProblemSnapshot> newProblems = List.copyOf(allProblems.subList(prevProblemCount, allProblems.size()));
        return new ListFieldResult(
                finalInst,
                finalChildren,
                outcome.deferredChecks(),
                newProblems
        );
    }

    private RefFieldResult executeRefFieldSingleTx(
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_REF_FIELD,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeRefFieldOnLockedConnection(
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

    private RefFieldResult executeRefFieldOnLockedConnection(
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

        // 第 3 层 ⑤：字段在宿主复合类型中已声明
        FieldDef fieldDef = findDeclaredField(typeDef, fieldIdent);
        if (fieldDef == null) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_DECLARED,
                    "类型 " + inst.type() + " 未声明字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑥：字段须为单值（必填/可选）引用字段，严格优先于 ⑦–⑩
        FieldPlanEntry fieldPlan = typePlan.field(fieldIdent);
        if (fieldPlan == null) {
            throw new StateRejectedException("执行计划类型 " + inst.type() + " 缺少字段条目: " + fieldIdent);
        }
        if ((fieldDef.quantity() != Quantity.REQUIRED && fieldDef.quantity() != Quantity.OPTIONAL)
                || !"引用".equals(fieldPlan.valueKind())) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_KIND_MISMATCH,
                    "unit.ref_field 仅支持必填或可选的单值引用字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑦：字段当前状态须为 "待处理"
        FieldStateSnapshot fieldState = UnitValueCodec.findFieldState(inst, fieldIdent);
        if (fieldState == null || fieldState.status() != FieldStatus.PENDING) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_PENDING,
                    "目标引用字段当前不处于待处理状态: " + fieldIdent
            );
        }

        // 第 3 层 ⑧：被引用目标列表字段已确认（或按引用列表参数已绑定）
        if (!DependencyPredicates.areFieldDependenciesReady(ctx, inst, typePlan, fieldIdent, boundParams)) {
            throw UnitException.precheck(
                    UnitErrorCode.DEPENDENCY_NOT_READY,
                    "目标单值引用字段的被引用列表尚未完结解锁: " + fieldIdent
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

        List<DeferredCheckEntry> deferredChecks = runSingleValueOrRefCore(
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
        return new RefFieldResult(finalInst, deferredChecks, newProblems);
    }

    private LookupResult executeLookupSingleTx(
            String instanceId,
            String fieldIdent,
            ObjectNode rawParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_LOOKUP,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeLookupOnLockedConnection(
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

    private LookupResult executeLookupOnLockedConnection(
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
        LockedHostContext host = prepareLockedHostAndBindParamsForLookupLayer3(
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

        // 第 3 层 ⑥：字段必须为单值必填（Quantity.REQUIRED）内置值类型或引用字段（严格优先于 ⑦–⑩）
        FieldPlanEntry fieldPlan = typePlan.field(fieldIdent);
        if (fieldPlan == null) {
            throw new StateRejectedException("执行计划类型 " + inst.type() + " 缺少字段条目: " + fieldIdent);
        }
        if (fieldDef.quantity() != Quantity.REQUIRED
                || (!"内置值类型".equals(fieldPlan.valueKind()) && !"引用".equals(fieldPlan.valueKind()))) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_KIND_MISMATCH,
                    "unit.lookup 仅支持单值必填内置值类型或单值必填引用字段: " + fieldIdent
            );
        }

        // 第 3 层 ⑦：字段当前状态必须为 "待处理"（严格优先于 DEPENDENCY_NOT_READY）
        FieldStateSnapshot fieldState = UnitValueCodec.findFieldState(inst, fieldIdent);
        if (fieldState == null || fieldState.status() != FieldStatus.PENDING) {
            throw UnitException.precheck(
                    UnitErrorCode.FIELD_NOT_PENDING,
                    "目标字段当前不处于待处理状态: " + fieldIdent
            );
        }

        // 第 3 层 ⑧：字段入边依赖与传参来源均已完结解锁（严格优先于 INSTANCE_MATERIAL_EMPTY）
        if (!DependencyPredicates.areFieldDependenciesReady(ctx, inst, typePlan, fieldIdent, boundParams)) {
            throw UnitException.precheck(
                    UnitErrorCode.DEPENDENCY_NOT_READY,
                    "目标字段的入边依赖或被引用列表尚未完结解锁: " + fieldIdent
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

        LookupChainOutcome outcome = runLookupChainCore(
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
                null
        );

        InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        List<ProblemSnapshot> allProblems = ctx.queryProblems();
        List<ProblemSnapshot> newProblems = List.copyOf(allProblems.subList(prevProblemCount, allProblems.size()));
        return new LookupResult(finalInst, outcome.resolution(), outcome.deferredChecks(), newProblems);
    }

    private LockedHostContext prepareLockedHostAndBindParamsForLookupLayer3(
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

        // 第 3 层 ①–③：实例存在且为复合实例 -> 可变性核对（G4） -> R6 内置类型拦截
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

        // 第 3 层 ④：显式提供 params 或目标为根实例时直接绑定；省略 params 且目标为非根子实例时尝试沿活跃祖先链自动推导传参
        Map<String, BoundParam> boundParams = null;
        if (rawParamsObj != null || inst.parentInstanceId() == null) {
            try {
                boundParams = DependencyPredicates.validateAndBindParamsLayer3(ctx, typeDef, typePlan, rawParamsObj);
            } catch (ParamBindingException ex) {
                throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
            }
        } else {
            boundParams = tryAutoDeriveLookupChildParamsAlongActiveAncestors(ctx, planIndex, inst);
            if (boundParams == null) {
                try {
                    boundParams = DependencyPredicates.validateAndBindParamsLayer3(ctx, typeDef, typePlan, null);
                } catch (ParamBindingException ex) {
                    throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
                }
            }
        }

        return new LockedHostContext(ctx, inst, typeDef, typePlan, boundParams);
    }

    private static Map<String, BoundParam> tryAutoDeriveLookupChildParamsAlongActiveAncestors(
            ExecutionScheduleContext ctx,
            PlanSnapshotIndex planIndex,
            InstanceSnapshot inst
    ) {
        try {
            List<InstanceSnapshot> chainAnc = new ArrayList<>();
            Set<String> seenIds = new HashSet<>();
            InstanceSnapshot curA = inst;
            while (curA != null && seenIds.add(curA.instanceId())) {
                chainAnc.add(curA);
                String pidA = curA.parentInstanceId();
                curA = pidA != null ? ctx.findComposite(pidA) : null;
            }
            Collections.reverse(chainAnc);

            InstanceSnapshot rootA = chainAnc.get(0);
            if (rootA.voided()
                    || rootA.parentInstanceId() != null
                    || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(rootA.type())) {
                return null;
            }
            TypePlanEntry rootTp = planIndex.typePlan(rootA.type());
            if (rootTp == null) {
                return null;
            }
            CompositeTypeDef rootDef = ctx.requireCompositeTypeDef(rootA.type());
            Map<String, BoundParam> curBound = DependencyPredicates.validateAndBindParamsLayer3(
                    ctx,
                    rootDef,
                    rootTp,
                    null
            );

            for (int aIdx = 0; aIdx < chainAnc.size() - 1; aIdx++) {
                InstanceSnapshot pa = chainAnc.get(aIdx);
                InstanceSnapshot ca = chainAnc.get(aIdx + 1);
                if (pa.voided()
                        || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(pa.type())
                        || ca.parentField() == null) {
                    return null;
                }
                TypePlanEntry paTp = planIndex.typePlan(pa.type());
                TypePlanEntry caTp = planIndex.typePlan(ca.type());
                if (paTp == null || caTp == null) {
                    return null;
                }
                if (!DependencyPredicates.areFieldDependenciesReady(ctx, pa, paTp, ca.parentField(), curBound)) {
                    return null;
                }
                CompositeTypeDef paDef = ctx.requireCompositeTypeDef(pa.type());
                FieldDef pfDef = findDeclaredField(paDef, ca.parentField());
                if (pfDef == null) {
                    return null;
                }
                curBound = DependencyPredicates.computeChildArguments(
                        ctx,
                        pa,
                        paDef,
                        curBound,
                        pfDef,
                        caTp
                ).boundParams();
            }
            return curBound;
        } catch (ParamBindingException ex) {
            return null;
        }
    }

    private TypeCheckResult executeTypeCheckSingleTx(
            String instanceId,
            ObjectNode rawParamsObj,
            Integer checkIndex,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_TYPE_CHECK,
                instanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeTypeCheckOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        instanceId,
                        rawParamsObj,
                        checkIndex,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private TypeCheckResult executeTypeCheckOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String instanceId,
            ObjectNode rawParamsObj,
            Integer checkIndex,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        // 第 3 层 ①–④：INSTANCE_NOT_FOUND -> INSTANCE_IMMUTABLE -> R6 FORMAT_VALUE_INVALID -> PARAM_BINDING_INVALID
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

        List<CheckDef> tcDefs = typeDef.typeChecks();
        List<CheckPlanEntry> tcPlans = typePlan.typeChecks();
        if (tcDefs.size() != tcPlans.size()) {
            throw new StateRejectedException(
                    "执行计划类型校验条数 (" + tcPlans.size() + ") 与类型定义 (" + tcDefs.size() + ") 不一致: "
                            + inst.type()
            );
        }

        // 第 3 层 ⑤：check_index 超出当前类型声明的 type_checks 条数（含类型无 type_checks 时传 >= 1）
        if (checkIndex != null && checkIndex > tcDefs.size()) {
            throw UnitException.precheck(
                    UnitErrorCode.CHECK_NOT_DECLARED,
                    "类型 " + inst.type() + " 未声明第 " + checkIndex + " 条类型校验（共 " + tcDefs.size() + " 条）"
            );
        }

        // 第 3 层 ⑥：目标实例已绑定素材非空
        if (inst.materials().isEmpty()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                    "目标实例尚未绑定任何素材片段: " + instanceId
            );
        }

        // 第 3 层 ⑦：核对模型实例存在且已启用
        ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        int prevProblemCount = ctx.queryProblems().size();
        String instPos = inst.position();

        List<Integer> indicesToRun;
        if (checkIndex != null) {
            indicesToRun = List.of(checkIndex);
        } else {
            List<Integer> range = new ArrayList<>(tcDefs.size());
            for (int i = 1; i <= tcDefs.size(); i++) {
                range.add(i);
            }
            indicesToRun = range;
        }

        List<TypeCheckResult.CheckItemResult> checkResults = new ArrayList<>(indicesToRun.size());

        for (int idx1 : indicesToRun) {
            inst = Objects.requireNonNull(ctx.findComposite(instanceId));
            CheckDef tcDef = tcDefs.get(idx1 - 1);
            CheckPlanEntry tcPlan = tcPlans.get(idx1 - 1);
            String cForm = tcPlan.form();

            if (!isTypeCheckReady(ctx, inst, typePlan, boundParams, tcDef, tcPlan)) {
                checkResults.add(new TypeCheckResult.CheckItemResult(
                        idx1,
                        tcPlan.at(),
                        cForm,
                        "暂缓",
                        null,
                        null,
                        null,
                        null
                ));
                continue;
            }

            SingleTypeCheckEvalOutcome tcRes = evaluateSingleReadyTypeCheck(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    tcDef,
                    tcPlan,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend
            );
            if (tcRes.passed()) {
                checkResults.add(new TypeCheckResult.CheckItemResult(
                        idx1,
                        tcPlan.at(),
                        cForm,
                        "通过",
                        tcRes.evalResult(),
                        null,
                        null,
                        null
                ));
                continue;
            }

            // 不通过：在实例位置记录实例级问题 p1，按四分支处置
            ProblemSnapshot p1 = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    tcRes.problemKind().label(),
                    instPos,
                    null,
                    tcRes.foundAt(),
                    tcRes.judgment(),
                    null
            ));
            String p1Id = p1.problemId();

            // 分支 ①：相对时间先后无法确定得 "不清楚" -> 不自动重抽，直接交用户确认
            if (tcRes.problemKind() == ProblemKind.UNCLEAR) {
                List<String> targets = tcRes.invFields().isEmpty() ? typePlan.fieldOrder() : tcRes.invFields();
                List<String> invPos = toFieldInstancePositions(instPos, targets);
                handProblemDirectlyToUser(
                        ctx,
                        p1Id,
                        "相对时间先后无法确定，不自动重试，直接请用户确认",
                        invPos
                );
                checkResults.add(new TypeCheckResult.CheckItemResult(
                        idx1,
                        tcPlan.at(),
                        cForm,
                        "未通过（待引导）",
                        tcRes.evalResult(),
                        p1Id,
                        null,
                        null
                ));
                continue;
            }

            // 分支 ②：纯参数矛盾（invFields 为空）-> 按 S4 顺序将本实例全部声明字段置待引导直交用户
            List<String> invFields = tcRes.invFields();
            if (invFields.isEmpty()) {
                List<String> allPos = toFieldInstancePositions(instPos, typePlan.fieldOrder());
                handProblemDirectlyToUser(
                        ctx,
                        p1Id,
                        "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                        allPos
                );
                checkResults.add(new TypeCheckResult.CheckItemResult(
                        idx1,
                        tcPlan.at(),
                        cForm,
                        "未通过（待引导）",
                        tcRes.evalResult(),
                        p1Id,
                        null,
                        null
                ));
                continue;
            }

            // 分支 ③：无已处理下游消费者的单值内置值/单值引用字段 -> 按 S4 局部重抽 1 次并复核
            if (canLocallyReextractUnusedFields(inst, typePlan, invFields)) {
                LocalReextractOutcome reextractOutcome = executeLocalReextractForContradiction(
                        ctx,
                        instanceId,
                        typeDef,
                        typePlan,
                        boundParams,
                        p1,
                        invFields,
                        idx1,
                        modelInstance,
                        promptVersion,
                        resolvedProvider,
                        backend
                );
                boolean resolved = reextractOutcome.resolved();
                String finalEvalRes = tcRes.evalResult() == null
                        ? null
                        : (resolved && "表达式".equals(cForm) ? "成立" : tcRes.evalResult());
                checkResults.add(new TypeCheckResult.CheckItemResult(
                        idx1,
                        tcPlan.at(),
                        cForm,
                        resolved ? "重试后通过" : "未通过（待引导）",
                        finalEvalRes,
                        p1Id,
                        reextractOutcome.retriedFields(),
                        resolved
                ));
                continue;
            }

            // 分支 ④：5.5 单元其余情况（涉及已被下游使用的字段，或涉及列表/复合字段）-> 暂时交给用户
            List<String> invPos = toFieldInstancePositions(instPos, invFields);
            handProblemDirectlyToUser(
                    ctx,
                    p1Id,
                    "涉及字段已被使用或非单值字段，当前单元转交用户处理",
                    invPos
            );
            checkResults.add(new TypeCheckResult.CheckItemResult(
                    idx1,
                    tcPlan.at(),
                    cForm,
                    "未通过（待引导）",
                    tcRes.evalResult(),
                    p1Id,
                    null,
                    null
            ));
        }

        InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        List<ProblemSnapshot> allProblems = ctx.queryProblems();
        List<ProblemSnapshot> newProblems = List.copyOf(allProblems.subList(prevProblemCount, allProblems.size()));
        return new TypeCheckResult(finalInst, checkResults, newProblems);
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

    public record CheckFailureInfo(
            FoundAtInput foundAt,
            JudgmentInput judgment,
            boolean noRetryRelTime
    ) {
    }

    public record FieldChecksOutcome(
            boolean passed,
            List<DeferredCheckEntry> deferredChecks,
            Set<String> executedAts,
            CheckFailureInfo failureInfo
    ) {
        static FieldChecksOutcome ok(List<DeferredCheckEntry> deferred) {
            return ok(deferred, Set.of());
        }

        static FieldChecksOutcome ok(List<DeferredCheckEntry> deferred, Set<String> executedAts) {
            return new FieldChecksOutcome(
                    true,
                    List.copyOf(deferred),
                    Collections.unmodifiableSet(new LinkedHashSet<>(executedAts)),
                    null
            );
        }

        static FieldChecksOutcome fail(CheckFailureInfo failureInfo) {
            return fail(failureInfo, Set.of());
        }

        static FieldChecksOutcome fail(CheckFailureInfo failureInfo, Set<String> executedAts) {
            return new FieldChecksOutcome(
                    false,
                    List.of(),
                    Collections.unmodifiableSet(new LinkedHashSet<>(executedAts)),
                    failureInfo
            );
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

    public record CompositeCoreOutcome(
            String childInstanceId,
            List<ChildArgumentBinding> childArgs,
            List<DeferredCheckEntry> deferredChecks,
            Set<String> executedCheckAts
    ) {
        public CompositeCoreOutcome {
            deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
            executedCheckAts = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(executedCheckAts, "executedCheckAts")
            ));
        }
    }

    public record ListCoreOutcome(
            boolean isCompListLanded,
            List<String> childInstanceIds,
            List<DeferredCheckEntry> deferredChecks,
            Set<String> executedCheckAts
    ) {
        public ListCoreOutcome {
            deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
            executedCheckAts = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(executedCheckAts, "executedCheckAts")
            ));
        }
    }

    private record QuoteItem(
            boolean multi,
            List<String> quotes,
            List<String> positions
    ) {
        private QuoteItem {
            quotes = List.copyOf(Objects.requireNonNull(quotes, "quotes"));
            positions = List.copyOf(Objects.requireNonNull(positions, "positions"));
        }

        String joinedQuote() {
            return String.join("\n", quotes);
        }
    }

    private record LocateSourceAiOutcome(
            JsonNode output,
            List<String> locatedPositions
    ) {
    }

    private record RefCandidate(
            String itemId,
            String label
    ) {
    }

    private record PreLandedListCandItem(
            String val,
            String quote,
            String pos,
            boolean ready,
            InstanceSnapshot compInst
    ) {
    }

    private record ListRoundFailure(
            ProblemKind kind,
            FoundAtInput foundAt,
            JudgmentInput judgment,
            boolean noRetryRelTime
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

    private record ListItemsAiOutcome(
            JsonNode output,
            List<List<String>> itemPositionLists
    ) {
    }

    private record VerifyCompletenessAiOutcome(
            JsonNode output,
            List<String> evidencePositions
    ) {
    }

    public record SingleTypeCheckEvalOutcome(
            boolean passed,
            ProblemKind problemKind,
            List<String> invFields,
            FoundAtInput foundAt,
            JudgmentInput judgment,
            String evalResult
    ) {
        static SingleTypeCheckEvalOutcome passed(String evalResult) {
            return new SingleTypeCheckEvalOutcome(true, null, List.of(), null, null, evalResult);
        }

        static SingleTypeCheckEvalOutcome failed(
                ProblemKind problemKind,
                List<String> invFields,
                FoundAtInput foundAt,
                JudgmentInput judgment,
                String evalResult
        ) {
            return new SingleTypeCheckEvalOutcome(
                    false,
                    Objects.requireNonNull(problemKind, "problemKind"),
                    List.copyOf(Objects.requireNonNull(invFields, "invFields")),
                    Objects.requireNonNull(foundAt, "foundAt"),
                    Objects.requireNonNull(judgment, "judgment"),
                    evalResult
            );
        }
    }

    public record FieldCheckKey(String field, String checkAt) {
        public FieldCheckKey {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(checkAt, "checkAt");
        }
    }

    public record LocalReextractOutcome(
            boolean resolved,
            List<String> retriedFields,
            Set<FieldCheckKey> verifiedFieldChecks,
            Set<FieldCheckKey> deferredFieldChecks,
            Set<Integer> verifiedTypeChecks,
            Set<Integer> deferredTypeChecks,
            String failedOtherFid
    ) {
        public LocalReextractOutcome {
            retriedFields = List.copyOf(Objects.requireNonNull(retriedFields, "retriedFields"));
            verifiedFieldChecks = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(verifiedFieldChecks, "verifiedFieldChecks")
            ));
            deferredFieldChecks = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(deferredFieldChecks, "deferredFieldChecks")
            ));
            verifiedTypeChecks = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(verifiedTypeChecks, "verifiedTypeChecks")
            ));
            deferredTypeChecks = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(deferredTypeChecks, "deferredTypeChecks")
            ));
        }
    }

    public record EngineAncestorResetEntry(
            String ancestorInstanceId,
            String originFieldInParent,
            Set<String> affectedFields
    ) {
        public EngineAncestorResetEntry {
            Objects.requireNonNull(ancestorInstanceId, "ancestorInstanceId");
            Objects.requireNonNull(originFieldInParent, "originFieldInParent");
            affectedFields = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(affectedFields, "affectedFields")
            ));
        }
    }

    public record EngineRegeneratePrepareOutcome(
            String newInstanceId,
            List<String> voidedIds,
            List<EngineAncestorResetEntry> ancestorResets
    ) {
        public EngineRegeneratePrepareOutcome {
            Objects.requireNonNull(newInstanceId, "newInstanceId");
            voidedIds = List.copyOf(Objects.requireNonNull(voidedIds, "voidedIds"));
            ancestorResets = List.copyOf(Objects.requireNonNull(ancestorResets, "ancestorResets"));
        }
    }

    private List<DeferredCheckEntry> runSingleValueOrRefCore(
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
        boolean isRef = (fieldDef.refTarget() != null);
        String fillMode = fieldPlan.fillMode();
        boolean isSelectMode = "选择".equals(fillMode);
        String retryAction = isSelectMode ? "重新选择" : "重新抽取";
        String fieldPos = inst.position() + "/" + fid;

        // 单值引用特判：被引用目标列表已确认但为 0 项空列表时，不发起 "选择" AI 调用
        List<RefCandidate> refCandidates = null;
        if (isRef) {
            refCandidates = getRefTargetCandidates(ctx, inst, fieldDef, boundParams);
            if (refCandidates.isEmpty()) {
                if (fq == Quantity.OPTIONAL) {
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
                ProblemSnapshot pMiss = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.MISSING.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("抽取查找"),
                        JudgmentInput.ofJudgment(
                                "未找到",
                                null,
                                "被引用目标列表为空，无法填写必填引用字段" + fname
                        ),
                        causeProblemForNoRetry != null ? causeProblemForNoRetry.problemId() : null
                ));
                if (causeProblemForNoRetry != null) {
                    finalizeRetryFailureChain(
                            ctx,
                            causeProblemForNoRetry.problemId(),
                            retryAction,
                            pMiss,
                            List.of(fieldPos)
                    );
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
        }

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
                ArrayNode optionsNode = isRef
                        ? buildRefSelectOptions(refCandidates)
                        : buildValueSelectOptions(fieldDef);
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

            String candValOrRefId;
            if (isRef) {
                int selIdx = Integer.parseInt(aiOut.get("selected").textValue());
                candValOrRefId = refCandidates.get(selIdx - 1).itemId();
            } else if (isSelectMode) {
                candValOrRefId = aiOut.get("selected").textValue();
            } else {
                candValOrRefId = aiOut.get("value").textValue();
            }

            // 步骤 A：单值内置值字段执行 6 类规范字面量类型检查；单值引用字段已由序号精确绑定目标槽位
            boolean typeOk = true;
            if (!isRef) {
                String targetTypeName = fieldDef.type().format();
                typeOk = InstRuntimeService.isBuiltinLiteralValueValid(targetTypeName, candValOrRefId, false);
            }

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
                FieldChecksOutcome checkOutcome = evaluateSingleValueOrRefFieldChecks(
                        ctx,
                        inst,
                        typeDef,
                        typePlan,
                        boundParams,
                        fieldDef,
                        isRef,
                        candValOrRefId,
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
                List<String> locatedMats = List.of(locatedPos);
                ValueSourceKind srcKind = resolveNormalExtractSourceKind(ctx, locatedMats);
                ExtractionInput extractionInput = isRef
                        ? new ExtractionInput(
                                ValueKind.REF,
                                null,
                                null,
                                candValOrRefId,
                                new SourceInput(srcKind, null, locatedMats),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        )
                        : new ExtractionInput(
                                ValueKind.LITERAL,
                                candValOrRefId,
                                null,
                                null,
                                new SourceInput(srcKind, null, locatedMats),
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

    private FieldChecksOutcome evaluateSingleValueOrRefFieldChecks(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            boolean isRef,
            String candValOrRefId,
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

        InstanceSnapshot candCompInst = null;
        boolean candReady = true;
        if (isRef) {
            ChasedActiveItem chased = ctx.chaseActiveListItem(candValOrRefId);
            if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                candReady = false;
            } else if (chased.isComposite()) {
                candCompInst = chased.compositeChild();
                candReady = DependencyPredicates.isCompositeSubtreeDataReady(ctx, candCompInst);
            }
        }

        List<DeferredCheckEntry> deferred = new ArrayList<>();
        boolean isOpt = (fieldDef.quantity() == Quantity.OPTIONAL);

        for (int i = 0; i < checkDefs.size(); i++) {
            CheckDef cDef = checkDefs.get(i);
            CheckPlanEntry cPlan = checkPlans.get(i);

            if ("表达式".equals(cPlan.form())) {
                ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cDef.content());
                boolean extReady = areExternalExprRefsReady(ctx, inst, boundParams, fid, cPlan, refs);
                boolean selfReady = !refs.fieldHeads().contains(fid) || candReady;
                if (!(extReady && selfReady)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                String overrideFid = null;
                ObjectNode selfBind = null;
                if (refs.fieldHeads().contains(fid)) {
                    overrideFid = fid;
                    if (!isRef) {
                        selfBind = NF.objectNode();
                        selfBind.put("type", fieldDef.type().format());
                        selfBind.put("value", candValOrRefId);
                        if (isOpt) {
                            selfBind.put("optional", true);
                        }
                    } else {
                        selfBind = UnitValueCodec.refRowToEvalRefBinding(ctx, candValOrRefId, true, isOpt, null);
                    }
                }

                EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                        ctx,
                        inst,
                        typeDef,
                        boundParams,
                        cDef.content(),
                        null,
                        overrideFid,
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
                if (!candReady || !areExternalNlBraceRefsReady(ctx, inst, boundParams, fid, bracePaths)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                String curEncoded = isRef
                        ? UnitValueCodec.encodeRefTargetTopValue(ctx, candValOrRefId)
                        : candValOrRefId;
                SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(curEncoded), candCompInst);
                ArrayNode nlBindings = buildNlBindingsArray(ctx, inst, typeDef, boundParams, bracePaths, selfOverride);

                ObjectNode fldMeta = buildFieldMetaJson(fieldDef);
                ObjectNode currentObj = NF.objectNode();
                currentObj.put("value", curEncoded);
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
    // 3b. 单值必填内置值字段 / 单值必填引用字段完整三段查找链（6.1 unit.lookup）核心执行逻辑
    // =========================================================================

    private record LookupGenCallInput(
            String callKindLabel,
            ObjectNode input
    ) {
    }

    private record LookbackPrimaryAiOutcome(
            JsonNode output,
            List<String> matchedPositions
    ) {
    }

    private record InferAiOutcome(
            JsonNode output,
            List<String> evidencePositions
    ) {
    }

    private record DocInterval(
            int docNo,
            int start,
            int end
    ) {
    }

    private LookupChainOutcome runLookupChainCore(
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
            ProblemSnapshot initialPrevProblem
    ) throws SQLException {
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(initialInst.instanceId()));
        String fid = fieldDef.identifier().value();
        String fname = fieldDef.name();
        boolean isRef = (fieldDef.refTarget() != null);
        String fillMode = fieldPlan.fillMode();
        boolean isSelectMode = "选择".equals(fillMode);
        String retryAction = isSelectMode ? "重新选择" : "重新抽取";
        String fieldPos = inst.position() + "/" + fid;
        Map<String, FieldDef> fDefMap = indexDeclaredFields(typeDef);

        // 被引用目标列表已确认但为 0 项空列表时：零 AI 调用记 "缺失" 直接交用户（不回查、不推断）
        List<RefCandidate> refCandidates = null;
        if (isRef) {
            refCandidates = getRefTargetCandidates(ctx, inst, fieldDef, boundParams);
            if (refCandidates.isEmpty()) {
                ProblemSnapshot pMiss = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.MISSING.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("抽取查找"),
                        JudgmentInput.ofJudgment(
                                "未找到",
                                null,
                                "被引用目标列表为空，无法填写必填引用字段" + fname
                        ),
                        null
                ));
                handProblemDirectlyToUser(
                        ctx,
                        pMiss.problemId(),
                        "本实例素材未找到内容，转交用户引导补充",
                        List.of(fieldPos)
                );
                return new LookupChainOutcome("待引导", List.of());
            }
        }

        // ---------- 第 1 步：本实例素材提取 / 选择（最多 2 轮） ----------
        ProblemSnapshot prevProbSnap = initialPrevProblem;
        ProblemSnapshot p1ForRetry = null;
        ProblemSnapshot pCur = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            boolean isRetryRound = (attempt == 1);
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            List<String> matPositions = extractInstanceMaterialPositions(inst);
            List<String> matTexts = readMaterialSliceTexts(ctx, matPositions);

            LookupGenCallInput genCall = buildLookupGenInputOnMaterials(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    isRef,
                    isSelectMode,
                    refCandidates,
                    matTexts,
                    prevProbSnap
            );
            PrimaryAiOutcome primaryAi = invokePrimaryFieldAi(
                    ctx,
                    inst,
                    genCall.callKindLabel(),
                    fid,
                    genCall.input(),
                    matPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            JsonNode aiOut = primaryAi.output();

            if (!aiOut.get("found").booleanValue()) {
                pCur = ctx.recordProblemOnConnection(new RecordProblemInput(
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
                    ctx.appendProblemStepOnConnection(
                            p1ForRetry.problemId(),
                            retryAction,
                            "自动重试未解决，引出问题 " + pCur.problemId()
                    );
                }
                break;
            }

            String locatedPos = Objects.requireNonNull(primaryAi.locatedPos(), "found==true 时必须有定位出处");
            String quoteText = aiOut.get("quote").textValue();
            String candValOrRefId = extractLookupCandidateValOrRefId(aiOut, isRef, isSelectMode, refCandidates);

            FieldChecksOutcome checkOutcome = validateLookupCandidateValue(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    isRef,
                    candValOrRefId,
                    quoteText,
                    List.of(locatedPos),
                    matPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (checkOutcome.passed()) {
                List<String> locatedMats = List.of(locatedPos);
                ValueSourceKind srcKind = resolveNormalExtractSourceKind(ctx, locatedMats);
                writeLookupConfirmedValue(
                        ctx,
                        inst.instanceId(),
                        fid,
                        isRef,
                        candValOrRefId,
                        new SourceInput(srcKind, null, locatedMats)
                );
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
                return new LookupChainOutcome(srcKind.label(), checkOutcome.deferredChecks());
            }

            CheckFailureInfo failInfo = checkOutcome.failureInfo();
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
                return new LookupChainOutcome("待引导", List.of());
            }
            if (!isRetryRound) {
                p1ForRetry = prob;
                prevProbSnap = prob;
                continue;
            }
            finalizeRetryFailureChain(ctx, p1ForRetry.problemId(), retryAction, prob, List.of(fieldPos));
            return new LookupChainOutcome("待引导", List.of());
        }

        Objects.requireNonNull(pCur, "pCur");

        // ---------- 第 2 步：沿活跃祖先链自近向远逐层回查 ----------
        inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
        List<InstanceSnapshot> chainUp = new ArrayList<>();
        Set<String> seenChainIds = new HashSet<>();
        chainUp.add(inst);
        seenChainIds.add(inst.instanceId());
        String curPid = inst.parentInstanceId();
        while (curPid != null) {
            InstanceSnapshot pRow = ctx.findComposite(curPid);
            if (pRow == null
                    || pRow.voided()
                    || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(pRow.type())
                    || !seenChainIds.add(pRow.instanceId())) {
                break;
            }
            chainUp.add(pRow);
            curPid = pRow.parentInstanceId();
        }

        for (int ancDepth = 1; ancDepth < chainUp.size(); ancDepth++) {
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            InstanceSnapshot anc = Objects.requireNonNull(ctx.findComposite(chainUp.get(ancDepth).instanceId()));
            String ancPos = anc.position();
            List<String> ancMatPositions = extractInstanceMaterialPositions(anc);

            // 微契约 ①：祖先无素材时跳过该层 AI 调用直接继续向上
            if (ancMatPositions.isEmpty()) {
                ctx.appendProblemStepOnConnection(
                        pCur.problemId(),
                        "回查",
                        "祖先实例 " + ancPos + " 无素材，跳过该层回查"
                );
                continue;
            }

            List<String> ancMatTexts = readMaterialSliceTexts(ctx, ancMatPositions);
            LookupGenCallInput lkCall = buildLookupGenInputOnMaterials(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    isRef,
                    isSelectMode,
                    refCandidates,
                    ancMatTexts,
                    null
            );
            LookbackPrimaryAiOutcome lkAi = invokeLookbackPrimaryFieldAi(
                    ctx,
                    inst,
                    lkCall.callKindLabel(),
                    fid,
                    lkCall.input(),
                    ancMatPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            JsonNode lkOut = lkAi.output();

            if (!lkOut.get("found").booleanValue()) {
                ctx.appendProblemStepOnConnection(
                        pCur.problemId(),
                        "回查",
                        "在祖先实例 " + ancPos + " 素材中未找到"
                );
                continue;
            }

            List<String> matchedPositions = lkAi.matchedPositions();
            String candQuote = lkOut.get("quote").textValue();

            // 回查核验 ①：唯一（机械）
            if (matchedPositions.size() >= 2) {
                ProblemSnapshot pNext = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.SOURCE_INVALID.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("回查核验"),
                        JudgmentInput.ofJudgment(
                                "不唯一",
                                matchedPositions,
                                "回查引文在祖先实例 " + ancPos + " 素材中出现多处，无法唯一定位"
                        ),
                        pCur.problemId()
                ));
                ctx.appendProblemStepOnConnection(
                        pCur.problemId(),
                        "回查",
                        "在祖先实例 " + ancPos + " 回查引文不唯一，引出问题 " + pNext.problemId()
                );
                pCur = pNext;
                continue;
            }

            String candPos = matchedPositions.get(0);
            DocInterval candIv = matPosToDocInterval(ctx, candPos);

            // 回查核验 ②：向下路径复合列表兄弟项闭区间未占用（机械）
            List<InstanceSnapshot> downPath = new ArrayList<>(ancDepth + 1);
            for (int d = ancDepth; d >= 0; d--) {
                downPath.add(Objects.requireNonNull(ctx.findComposite(chainUp.get(d).instanceId())));
            }
            List<DocInterval> occupiedIvs = collectOccupiedSiblingIntervalsOnPath(ctx, downPath);
            boolean isOccupied = false;
            for (DocInterval occ : occupiedIvs) {
                if (occ.docNo() == candIv.docNo()
                        && Math.max(candIv.start(), occ.start()) <= Math.min(candIv.end(), occ.end())) {
                    isOccupied = true;
                    break;
                }
            }
            if (isOccupied) {
                ProblemSnapshot pNext = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.SOURCE_INVALID.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("回查核验"),
                        JudgmentInput.ofJudgment(
                                "已被占用",
                                List.of(candPos),
                                "回查出处在祖先实例 " + ancPos + " 下已被兄弟列表项占用"
                        ),
                        pCur.problemId()
                ));
                ctx.appendProblemStepOnConnection(
                        pCur.problemId(),
                        "回查",
                        "在祖先实例 " + ancPos + " 回查出处已被兄弟项占用，引出问题 " + pNext.problemId()
                );
                pCur = pNext;
                continue;
            }

            // 回查核验 ③：归属（AI，微契约 ②）
            ArrayNode filledFields = NF.arrayNode();
            for (String ofid : typePlan.fieldOrder()) {
                if (DependencyPredicates.isFieldValueReady(ctx, inst, ofid)) {
                    ObjectNode ffObj = NF.objectNode();
                    ffObj.put("name", Objects.requireNonNull(fDefMap.get(ofid)).name());
                    ffObj.set("value", UnitValueCodec.encodeInstanceFieldForAi(ctx, inst, ofid));
                    filledFields.add(ffObj);
                }
            }

            InstanceSnapshot nearestListChild = null;
            for (int d = 0; d < ancDepth; d++) {
                InstanceSnapshot candNode = Objects.requireNonNull(ctx.findComposite(chainUp.get(d).instanceId()));
                if (candNode.itemSeq() != null) {
                    nearestListChild = candNode;
                    break;
                }
            }
            ArrayNode siblingItems = NF.arrayNode();
            if (nearestListChild != null) {
                InstanceSnapshot listParent = ctx.findComposite(nearestListChild.parentInstanceId());
                FieldStateSnapshot pfState = listParent != null
                        ? UnitValueCodec.findFieldState(listParent, nearestListChild.parentField())
                        : null;
                if (pfState != null && pfState.quantity() == Quantity.LIST) {
                    for (ExtractionResultSnapshot it : pfState.items()) {
                        if (it.valueKind() != ValueKind.COMPOSITE
                                || Objects.equals(it.childInstanceId(), nearestListChild.instanceId())) {
                            continue;
                        }
                        InstanceSnapshot sibInst = ctx.findComposite(it.childInstanceId());
                        if (sibInst == null || sibInst.voided()) {
                            continue;
                        }
                        CompositeTypeDef sibDef = ctx.requireCompositeTypeDef(sibInst.type());
                        TypePlanEntry sibTp = Objects.requireNonNull(ctx.planIndex().typePlan(sibInst.type()));
                        Map<String, FieldDef> sibFMap = indexDeclaredFields(sibDef);
                        ArrayNode sibFields = NF.arrayNode();
                        for (String sfid : sibTp.fieldOrder()) {
                            if (DependencyPredicates.isFieldValueReady(ctx, sibInst, sfid)) {
                                ObjectNode sfObj = NF.objectNode();
                                sfObj.put("name", Objects.requireNonNull(sibFMap.get(sfid)).name());
                                sfObj.set("value", UnitValueCodec.encodeInstanceFieldForAi(ctx, sibInst, sfid));
                                sibFields.add(sfObj);
                            }
                        }
                        ObjectNode sibItemObj = NF.objectNode();
                        sibItemObj.set("fields", sibFields);
                        siblingItems.add(sibItemObj);
                    }
                }
            }

            ObjectNode attrInput = NF.objectNode();
            attrInput.set("filled_fields", filledFields);
            attrInput.put("candidate_quote", candQuote);
            attrInput.set("sibling_items", siblingItems);

            AiCallResult attrCall = invokeAiOnConnection(
                    ctx,
                    AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION.label(),
                    requireValidLogInstancePosition(inst, fid),
                    attrInput,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend,
                    null
            );
            JsonNode attrOut = attrCall.output();
            if ("否".equals(attrOut.get("conclusion").textValue())) {
                ProblemSnapshot pNext = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.SOURCE_INVALID.label(),
                        fieldPos,
                        null,
                        FoundAtInput.ofVerification("回查核验"),
                        JudgmentInput.ofJudgment(
                                "归属不符",
                                List.of(candPos),
                                attrOut.get("reason").textValue()
                        ),
                        pCur.problemId()
                ));
                ctx.appendProblemStepOnConnection(
                        pCur.problemId(),
                        "回查",
                        "在祖先实例 " + ancPos + " 回查归属核验未通过，引出问题 " + pNext.problemId()
                );
                pCur = pNext;
                continue;
            }

            // 三项回查核验通过 -> 字面量类型检查与即时字段校验（微契约 ④ 前半）
            String candValOrRefId = extractLookupCandidateValOrRefId(lkOut, isRef, isSelectMode, refCandidates);
            List<String> curInstMatPositions = extractInstanceMaterialPositions(inst);
            List<String> unionNlScopeRaw = new ArrayList<>(curInstMatPositions.size() + 1);
            unionNlScopeRaw.addAll(curInstMatPositions);
            unionNlScopeRaw.add(candPos);
            List<String> unionNlScope = dedupPreserveOrder(unionNlScopeRaw);

            FieldChecksOutcome lkCheckOutcome = validateLookupCandidateValue(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    isRef,
                    candValOrRefId,
                    candQuote,
                    List.of(candPos),
                    unionNlScope,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (!lkCheckOutcome.passed()) {
                CheckFailureInfo failInfo = lkCheckOutcome.failureInfo();
                ProblemSnapshot pNext = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.UNCLEAR.label(),
                        fieldPos,
                        null,
                        failInfo.foundAt(),
                        failInfo.judgment(),
                        pCur.problemId()
                ));
                ctx.appendProblemStepOnConnection(
                        pCur.problemId(),
                        "回查",
                        "在祖先实例 " + ancPos + " 回查内容未通过类型或字段校验，引出问题 " + pNext.problemId()
                );
                pCur = pNext;
                continue;
            }

            // 回查采纳：幂等并入 "回查并入" 素材、落库 "原文（回查）"、自动解决 pCur 并上报 "派发不足"
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            if (!extractInstanceMaterialPositions(inst).contains(candPos)) {
                ctx.appendMaterialOnConnection(
                        inst.instanceId(),
                        candPos,
                        InstanceMaterialSource.LOOKBACK.label()
                );
            }
            writeLookupConfirmedValue(
                    ctx,
                    inst.instanceId(),
                    fid,
                    isRef,
                    candValOrRefId,
                    new SourceInput(ValueSourceKind.LOOKBACK, null, List.of(candPos))
            );
            ctx.appendProblemStepOnConnection(
                    pCur.problemId(),
                    "回查",
                    "在祖先实例 " + ancPos + " 回查并通过核验，已并入素材采用"
            );
            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                    ctx.executionId(),
                    pCur.problemId(),
                    "自动解决",
                    null,
                    null,
                    null
            ));
            ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    ProblemKind.UNDER_DISPATCHED.label(),
                    fieldPos,
                    null,
                    FoundAtInput.ofVerification("回查核验"),
                    JudgmentInput.ofJudgment(
                            "派发不足",
                            List.of(candPos),
                            "本实例所需素材留在祖先实例 " + ancPos + " 未向下派发"
                    ),
                    pCur.problemId()
            ));
            return new LookupChainOutcome(ValueSourceKind.LOOKBACK.label(), lkCheckOutcome.deferredChecks());
        }

        // ---------- 第 3 步：单次推断与推断核验（微契约 ③ 与 ④ 后半） ----------
        inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
        ArrayNode infParams = UnitValueCodec.buildParamsForExtract(ctx, typeDef, boundParams);
        ArrayNode infPriors = NF.arrayNode();
        for (String ofid : typePlan.fieldOrder()) {
            if (!ofid.equals(fid) && DependencyPredicates.isFieldValueReady(ctx, inst, ofid)) {
                ObjectNode pfObj = NF.objectNode();
                pfObj.put("name", Objects.requireNonNull(fDefMap.get(ofid)).name());
                pfObj.set("value", UnitValueCodec.encodeInstanceFieldForAi(ctx, inst, ofid));
                infPriors.add(pfObj);
            }
        }

        Map<String, JsonNode> encodedByName = new LinkedHashMap<>();
        for (JsonNode pNode : infParams) {
            encodedByName.put(pNode.get("name").textValue(), pNode.get("value"));
        }
        for (JsonNode pfNode : infPriors) {
            encodedByName.put(pfNode.get("name").textValue(), pfNode.get("value"));
        }

        List<String> instMatPositions = extractInstanceMaterialPositions(inst);
        List<String> instMatTexts = readMaterialSliceTexts(ctx, instMatPositions);
        ObjectNode infInput = NF.objectNode();
        infInput.set("materials", toTextArrayNode(instMatTexts));
        if (isSelectMode) {
            ObjectNode fieldObj = NF.objectNode();
            fieldObj.put("name", fname);
            if (fieldDef.description() != null) {
                fieldObj.put("description", fieldDef.description());
            }
            infInput.set("field", fieldObj);
            infInput.set("options", isRef ? buildRefSelectOptions(refCandidates) : buildValueSelectOptions(fieldDef));
        } else {
            ObjectNode fieldObj = NF.objectNode();
            fieldObj.put("name", fname);
            if (fieldDef.description() != null) {
                fieldObj.put("description", fieldDef.description());
            }
            ObjectNode typeObj = NF.objectNode();
            typeObj.put("base", fieldDef.type().format());
            fieldObj.set("type", typeObj);
            infInput.set("field", fieldObj);
        }
        infInput.set("params", infParams);
        infInput.set("prior_fields", infPriors);

        InferAiOutcome infAi = invokeInferFieldAi(
                ctx,
                inst,
                fid,
                infInput,
                instMatPositions,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
        JsonNode infOut = infAi.output();
        if (!infOut.get("found").booleanValue()) {
            ctx.appendProblemStepOnConnection(
                    pCur.problemId(),
                    "推断",
                    "本实例现有素材与字段无法推断出该字段的值"
            );
            ctx.appendProblemStepOnConnection(
                    pCur.problemId(),
                    "交给用户",
                    "回查与推断均未找到内容，转交用户引导补充"
            );
            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                    ctx.executionId(),
                    pCur.problemId(),
                    "交给用户",
                    List.of(fieldPos),
                    null,
                    null
            ));
            return new LookupChainOutcome("待引导", List.of());
        }

        List<String> evPositions = infAi.evidencePositions();
        String candValOrRefId = extractLookupCandidateValOrRefId(infOut, isRef, isSelectMode, refCandidates);
        String inferredValueForVerify = isRef
                ? refCandidates.get(Integer.parseInt(infOut.get("selected").textValue()) - 1).label()
                : candValOrRefId;

        JsonNode rawBasisFields = infOut.get("basis_fields");
        ArrayNode verifyBfs = NF.arrayNode(rawBasisFields.size());
        List<String> basisFieldNames = new ArrayList<>(rawBasisFields.size());
        for (JsonNode bfNode : rawBasisFields) {
            String bname = bfNode.textValue();
            basisFieldNames.add(bname);
            ObjectNode bfObj = NF.objectNode();
            bfObj.put("name", bname);
            bfObj.set("value", Objects.requireNonNull(encodedByName.get(bname)).deepCopy());
            verifyBfs.add(bfObj);
        }

        ObjectNode vinfFieldObj = NF.objectNode();
        vinfFieldObj.put("name", fname);
        if (fieldDef.description() != null) {
            vinfFieldObj.put("description", fieldDef.description());
        }
        ObjectNode vinfInput = NF.objectNode();
        vinfInput.set("field", vinfFieldObj);
        vinfInput.put("inferred_value", inferredValueForVerify);
        vinfInput.set("basis_fields", verifyBfs);
        vinfInput.set("evidence_quotes", infOut.get("evidence_quotes").deepCopy());
        vinfInput.put("reasoning", infOut.get("reasoning").textValue());

        AiCallResult vinfCall = invokeAiOnConnection(
                ctx,
                AiCallKind.VERIFY_INFERENCE.label(),
                requireValidLogInstancePosition(inst, fid),
                vinfInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                null
        );
        JsonNode vinfOut = vinfCall.output();
        if ("否".equals(vinfOut.get("conclusion").textValue())) {
            ProblemSnapshot pNext = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    ProblemKind.SOURCE_INVALID.label(),
                    fieldPos,
                    null,
                    FoundAtInput.ofVerification("推断核验"),
                    JudgmentInput.ofJudgment(
                            "推断不成立",
                            evPositions,
                            vinfOut.get("reason").textValue()
                    ),
                    pCur.problemId()
            ));
            ctx.appendProblemStepOnConnection(
                    pCur.problemId(),
                    "推断",
                    "推断未通过核验，引出问题 " + pNext.problemId()
            );
            handProblemDirectlyToUser(
                    ctx,
                    pNext.problemId(),
                    "推断结果未通过核验，转交用户引导补充",
                    List.of(fieldPos)
            );
            return new LookupChainOutcome("待引导", List.of());
        }

        // 推断核验通过 -> 字面量类型检查与即时字段校验（不做二次推断）
        String firstEvidenceQuote = infOut.get("evidence_quotes").get(0).textValue();
        FieldChecksOutcome infCheckOutcome = validateLookupCandidateValue(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                isRef,
                candValOrRefId,
                firstEvidenceQuote,
                evPositions,
                instMatPositions,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
        if (!infCheckOutcome.passed()) {
            CheckFailureInfo failInfo = infCheckOutcome.failureInfo();
            ProblemSnapshot pNext = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    ProblemKind.UNCLEAR.label(),
                    fieldPos,
                    null,
                    failInfo.foundAt(),
                    failInfo.judgment(),
                    pCur.problemId()
            ));
            ctx.appendProblemStepOnConnection(
                    pCur.problemId(),
                    "推断",
                    "推断值未通过类型或字段校验，引出问题 " + pNext.problemId()
            );
            String stepMsg = failInfo.noRetryRelTime()
                    ? "相对时间先后无法确定，不自动重试，直接请用户确认"
                    : "推断值未通过类型或字段校验，不二次推断，转交用户引导";
            handProblemDirectlyToUser(ctx, pNext.problemId(), stepMsg, List.of(fieldPos));
            return new LookupChainOutcome("待引导", List.of());
        }

        List<String> basisPositions = resolveInferenceBasisPositions(
                ctx,
                inst,
                typeDef,
                boundParams,
                basisFieldNames
        );
        writeLookupConfirmedValue(
                ctx,
                inst.instanceId(),
                fid,
                isRef,
                candValOrRefId,
                new SourceInput(ValueSourceKind.INFERENCE, basisPositions, evPositions)
        );
        ctx.appendProblemStepOnConnection(
                pCur.problemId(),
                "推断",
                "推断并通过核验，已采用推断值"
        );
        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                ctx.executionId(),
                pCur.problemId(),
                "自动解决",
                null,
                null,
                null
        ));
        return new LookupChainOutcome(ValueSourceKind.INFERENCE.label(), infCheckOutcome.deferredChecks());
    }

    private static List<String> extractInstanceMaterialPositions(InstanceSnapshot inst) {
        List<String> positions = new ArrayList<>(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            positions.add(m.position());
        }
        return positions;
    }

    private List<String> readMaterialSliceTexts(
            ExecutionScheduleContext ctx,
            List<String> materialPositions
    ) throws SQLException {
        List<String> texts = new ArrayList<>(materialPositions.size());
        for (String pos : materialPositions) {
            MaterialReadResult slice = srcService.readDocOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    pos
            );
            texts.add(slice.text());
        }
        return texts;
    }

    private static LookupGenCallInput buildLookupGenInputOnMaterials(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            boolean isRef,
            boolean isSelectMode,
            List<RefCandidate> refCandidates,
            List<String> materialTexts,
            ProblemSnapshot prevProb
    ) {
        String fid = fieldDef.identifier().value();
        String fname = fieldDef.name();
        ObjectNode aiInput = NF.objectNode();
        aiInput.set("materials", toTextArrayNode(materialTexts));
        String callKindLabel;
        if (isSelectMode) {
            ObjectNode fieldObj = NF.objectNode();
            fieldObj.put("name", fname);
            if (fieldDef.description() != null) {
                fieldObj.put("description", fieldDef.description());
            }
            aiInput.set("field", fieldObj);
            aiInput.set("options", isRef ? buildRefSelectOptions(refCandidates) : buildValueSelectOptions(fieldDef));
            callKindLabel = AiCallKind.SELECT.label();
        } else {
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
            callKindLabel = AiCallKind.EXTRACT.label();
        }
        if (prevProb != null) {
            aiInput.set("previous_problem", UnitValueCodec.projectPreviousProblem(prevProb));
        }
        return new LookupGenCallInput(callKindLabel, aiInput);
    }

    private static String extractLookupCandidateValOrRefId(
            JsonNode genOut,
            boolean isRef,
            boolean isSelectMode,
            List<RefCandidate> refCandidates
    ) {
        if (isRef) {
            int selIdx = Integer.parseInt(genOut.get("selected").textValue());
            return refCandidates.get(selIdx - 1).itemId();
        }
        if (isSelectMode) {
            return genOut.get("selected").textValue();
        }
        return genOut.get("value").textValue();
    }

    private FieldChecksOutcome validateLookupCandidateValue(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            boolean isRef,
            String candValOrRefId,
            String candQuote,
            List<String> evidenceForTypeErr,
            List<String> nlScopePositions,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        if (!isRef && !InstRuntimeService.isBuiltinLiteralValueValid(
                fieldDef.type().format(),
                candValOrRefId,
                false
        )) {
            return FieldChecksOutcome.fail(new CheckFailureInfo(
                    FoundAtInput.ofVerification("类型检查"),
                    JudgmentInput.ofJudgment(
                            "类型不符",
                            List.copyOf(evidenceForTypeErr),
                            "提取内容不符合目标值类型的规范字面量写法"
                    ),
                    false
            ));
        }
        return evaluateSingleValueOrRefFieldChecks(
                ctx,
                inst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                isRef,
                candValOrRefId,
                candQuote,
                nlScopePositions,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
    }

    private static void writeLookupConfirmedValue(
            ExecutionScheduleContext ctx,
            String instanceId,
            String fieldIdent,
            boolean isRef,
            String candValOrRefId,
            SourceInput sourceInput
    ) {
        ExtractionInput extractionInput = isRef
                ? new ExtractionInput(
                        ValueKind.REF,
                        null,
                        null,
                        candValOrRefId,
                        sourceInput,
                        FieldStatus.CONFIRMED,
                        null,
                        null
                )
                : new ExtractionInput(
                        ValueKind.LITERAL,
                        candValOrRefId,
                        null,
                        null,
                        sourceInput,
                        FieldStatus.CONFIRMED,
                        null,
                        null
                );
        ctx.putFieldOnConnection(new PutFieldInput(
                instanceId,
                fieldIdent,
                FieldStatus.CONFIRMED,
                null,
                null,
                true,
                extractionInput,
                false,
                null
        ));
    }

    private LookbackPrimaryAiOutcome invokeLookbackPrimaryFieldAi(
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
        List<String> matchedHolder = new ArrayList<>();
        AiOutputPostValidator postValidator = canonOut -> {
            matchedHolder.clear();
            if (canonOut.get("found").booleanValue()) {
                matchedHolder.addAll(locateAllQuotesOrThrowAiInvalid(
                        ctx,
                        scopePositions,
                        canonOut.get("quote").textValue()
                ));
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
        return new LookbackPrimaryAiOutcome(callResult.output(), List.copyOf(matchedHolder));
    }

    private List<String> locateAllQuotesOrThrowAiInvalid(
            ExecutionScheduleContext ctx,
            List<String> scopePositions,
            String quote
    ) {
        try {
            List<QuoteLocationResult> locs = srcService.locateAllQuotesOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    scopePositions,
                    quote
            );
            List<String> positions = new ArrayList<>(locs.size());
            for (QuoteLocationResult loc : locs) {
                positions.add(loc.position());
            }
            return List.copyOf(positions);
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.QUOTE_NOT_FOUND || ex.code() == SrcErrorCode.QUOTE_INVALID) {
                throw new AiException(
                        AiErrorCode.AI_OUTPUT_INVALID,
                        "AI 回查输出引文未能在祖先实例素材范围内定位 (" + ex.code() + "): " + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        } catch (SQLException sqlEx) {
            throw ExecutionScheduleContext.translateSqlException(sqlEx);
        }
    }

    private InferAiOutcome invokeInferFieldAi(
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
            if (canonOut.get("found").booleanValue()) {
                List<String> rawEv = new ArrayList<>();
                for (JsonNode qtNode : canonOut.get("evidence_quotes")) {
                    rawEv.add(locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            scopePositions,
                            qtNode.textValue()
                    ));
                }
                evidencePositions.addAll(dedupPreserveOrder(rawEv));
            }
        };
        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.INFER.label(),
                logInstancePosition,
                rawInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        return new InferAiOutcome(callResult.output(), List.copyOf(evidencePositions));
    }

    private DocInterval matPosToDocInterval(
            ExecutionScheduleContext ctx,
            String posStr
    ) throws SQLException {
        MaterialPosition mp = MaterialPosition.parse(posStr);
        if (mp.hasRange()) {
            return new DocInterval(mp.doc(), mp.start(), mp.end());
        }
        MaterialReadResult docRead = srcService.readDocOnConnection(
                ctx.connection(),
                ctx.executionRowId(),
                ctx.executionId(),
                mp.format()
        );
        return new DocInterval(mp.doc(), 1, docRead.charCount());
    }

    private List<DocInterval> collectOccupiedSiblingIntervalsOnPath(
            ExecutionScheduleContext ctx,
            List<InstanceSnapshot> downPath
    ) throws SQLException {
        List<DocInterval> occupied = new ArrayList<>();
        for (int idx = 0; idx < downPath.size() - 1; idx++) {
            InstanceSnapshot pNode = downPath.get(idx);
            InstanceSnapshot cNode = downPath.get(idx + 1);
            FieldStateSnapshot pfRec = UnitValueCodec.findFieldState(pNode, cNode.parentField());
            if (pfRec == null || pfRec.quantity() != Quantity.LIST) {
                continue;
            }
            for (ExtractionResultSnapshot it : pfRec.items()) {
                if (Objects.equals(it.childInstanceId(), cNode.instanceId())
                        || Objects.equals(it.itemId(), cNode.instanceId())) {
                    continue;
                }
                for (String mpStr : it.source().materials()) {
                    occupied.add(matPosToDocInterval(ctx, mpStr));
                }
                if (it.valueKind() == ValueKind.COMPOSITE) {
                    InstanceSnapshot sibInst = ctx.findComposite(it.childInstanceId());
                    if (sibInst != null && !sibInst.voided()) {
                        for (InstanceMaterialEntry m : sibInst.materials()) {
                            occupied.add(matPosToDocInterval(ctx, m.position()));
                        }
                    }
                }
            }
        }
        return occupied;
    }

    private static List<String> resolveInferenceBasisPositions(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            Map<String, BoundParam> boundParams,
            List<String> basisFieldNames
    ) {
        String instPos = inst.position();
        Map<String, String> fieldByName = new LinkedHashMap<>(typeDef.fields().size());
        for (FieldDef fDef : typeDef.fields()) {
            fieldByName.put(fDef.name(), fDef.identifier().value());
        }
        Map<String, String> paramByName = new LinkedHashMap<>(typeDef.params().size());
        for (ParamDef pDef : typeDef.params()) {
            paramByName.put(pDef.name(), pDef.identifier().value());
        }

        List<String> positions = new ArrayList<>();
        for (String bname : basisFieldNames) {
            if (fieldByName.containsKey(bname)) {
                positions.add(instPos + "/" + fieldByName.get(bname));
            } else if (paramByName.containsKey(bname)) {
                String pid = paramByName.get(bname);
                positions.addAll(traceParamBasisPositions(ctx, inst, pid, boundParams, List.of()));
            }
        }
        return dedupPreserveOrder(positions);
    }

    private static List<String> traceParamBasisPositions(
            ExecutionScheduleContext ctx,
            InstanceSnapshot curInst,
            String curPid,
            Map<String, BoundParam> boundParamsOrNull,
            List<String> tailSegs
    ) {
        if (curInst.parentInstanceId() != null) {
            InstanceSnapshot pInst = ctx.findComposite(curInst.parentInstanceId());
            if (pInst != null
                    && !pInst.voided()
                    && !InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(pInst.type())) {
                CompositeTypeDef pDef = ctx.requireCompositeTypeDef(pInst.type());
                FieldDef pfDef = findDeclaredField(pDef, curInst.parentField());
                if (pfDef != null) {
                    String argExpr = null;
                    for (ArgumentDef argDef : pfDef.arguments()) {
                        if (curPid.equals(argDef.param().value())) {
                            argExpr = argDef.value();
                            break;
                        }
                    }
                    if (argExpr != null) {
                        ValueNode ast = ValueParser.parseArgValue(argExpr);
                        if (ast instanceof ValueNode.LiteralNode || ast instanceof ValueNode.TypeValue) {
                            return List.of();
                        }
                        ValueNode.NameValue nameVal = (ValueNode.NameValue) ast;
                        List<String> segs = new ArrayList<>(nameVal.segments().size() + tailSegs.size());
                        segs.addAll(nameVal.segments());
                        segs.addAll(tailSegs);
                        String head = segs.get(0);
                        if (head.startsWith("$")) {
                            return traceParamBasisPositions(
                                    ctx,
                                    pInst,
                                    head.substring(1),
                                    null,
                                    segs.subList(1, segs.size())
                            );
                        }
                        String pos = walkInstSegsToFieldPosition(ctx, pInst, segs);
                        return pos != null ? List.of(pos) : List.of();
                    }
                }
            }
        }

        if (boundParamsOrNull == null || !boundParamsOrNull.containsKey(curPid)) {
            return List.of();
        }
        BoundParam bp = boundParamsOrNull.get(curPid);
        if (BoundParam.PASSING_BY_REF.equals(bp.passingMode())) {
            if (!tailSegs.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>(bp.itemIds().size());
            for (String iid : bp.itemIds()) {
                LandedListItem landed = ctx.findActiveListItem(iid);
                if (landed != null) {
                    out.add(landed.extraction().itemPosition());
                }
            }
            return out;
        }

        BoundParam.ValData vd = bp.valData();
        if (vd instanceof BoundParam.ValData.InstCompVal instComp) {
            InstanceSnapshot cInst = ctx.findComposite(instComp.instanceId());
            if (cInst == null || cInst.voided()) {
                return List.of();
            }
            if (tailSegs.isEmpty()) {
                return List.of(cInst.position());
            }
            String pos = walkInstSegsToFieldPosition(ctx, cInst, tailSegs);
            return pos != null ? List.of(pos) : List.of();
        }
        if (vd instanceof BoundParam.ValData.CompListVal compList && tailSegs.isEmpty()) {
            List<String> out = new ArrayList<>(compList.items().size());
            for (BoundParam.ValData x : compList.items()) {
                if (x instanceof BoundParam.ValData.InstCompVal instComp) {
                    InstanceSnapshot cInst = ctx.findComposite(instComp.instanceId());
                    if (cInst != null && !cInst.voided()) {
                        out.add(cInst.position());
                    }
                }
            }
            return out;
        }
        return List.of();
    }

    private static String walkInstSegsToFieldPosition(
            ExecutionScheduleContext ctx,
            InstanceSnapshot startInst,
            List<String> segs
    ) {
        if (segs == null || segs.isEmpty()) {
            return null;
        }
        InstanceSnapshot cur = startInst;
        for (int i = 0; i < segs.size() - 1; i++) {
            if (cur == null || cur.nodeKind() != InstanceNodeKind.COMPOSITE || cur.voided()) {
                return null;
            }
            FieldStateSnapshot fs = UnitValueCodec.findFieldState(cur, segs.get(i));
            ExtractionResultSnapshot er = fs != null ? fs.result() : null;
            if (er == null) {
                return null;
            }
            ValueKind vk = er.valueKind();
            if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                cur = ctx.findComposite(er.childInstanceId());
            } else if (vk == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                cur = (chased != null && chased.isComposite()) ? chased.compositeChild() : null;
            } else {
                return null;
            }
        }
        if (cur == null || cur.nodeKind() != InstanceNodeKind.COMPOSITE || cur.voided()) {
            return null;
        }
        String lastF = segs.get(segs.size() - 1);
        if (UnitValueCodec.findFieldState(cur, lastF) == null) {
            return null;
        }
        return cur.position() + "/" + lastF;
    }

    private static List<String> dedupPreserveOrder(List<String> items) {
        return List.copyOf(new LinkedHashSet<>(items));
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
            ChildRecurseMode childRecurseMode,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            ProblemSnapshot initialPrevProblem,
            RegenStartTracking regenTracking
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

        ProblemSnapshot prevProbSnap = initialPrevProblem;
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

            LocateSourceAiOutcome locateAi = invokeLocateSourceAi(
                    ctx,
                    inst,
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
                    Set<String> skippedEmptyAts = new LinkedHashSet<>();
                    for (CheckPlanEntry cp : typePlan.fieldChecks(fid)) {
                        skippedEmptyAts.add(cp.at());
                    }
                    return new CompositeCoreOutcome(null, null, List.of(), skippedEmptyAts);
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
                return new CompositeCoreOutcome(null, null, List.of(), Set.of());
            }

            List<String> locatedPositions = locateAi.locatedPositions();
            if (locatedPositions.isEmpty()) {
                throw new IllegalStateException("found==true 时必须有定位出处");
            }
            QuoteItem quoteItem;
            if (aiOut.has("quote")) {
                quoteItem = new QuoteItem(false, List.of(aiOut.get("quote").textValue()), locatedPositions);
            } else {
                JsonNode quotesArr = aiOut.get("quotes");
                List<String> qList = new ArrayList<>(quotesArr.size());
                for (JsonNode qNode : quotesArr) {
                    qList.add(qNode.textValue());
                }
                quoteItem = new QuoteItem(true, qList, locatedPositions);
            }

            PreChildNlOutcome preOutcome = checkPreChildCompositeNlFieldChecks(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    List.of(quoteItem),
                    false,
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
                return new CompositeCoreOutcome(null, null, List.of(), Set.of());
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
                    locatedPositions
            );
            String childId = createdChild.instanceId();

            ValueSourceKind childSrcKind = resolveNormalExtractSourceKind(ctx, locatedPositions);
            ExtractionInput childBinding = new ExtractionInput(
                    ValueKind.COMPOSITE,
                    null,
                    childId,
                    null,
                    new SourceInput(childSrcKind, null, locatedPositions),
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

            if (enterChild && childRecurseMode != null) {
                advanceInstanceByMode(
                        ctx,
                        childId,
                        computedArgs.boundParams(),
                        childRecurseMode,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend,
                        null,
                        regenTracking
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
            Set<String> allExecutedAts = new LinkedHashSet<>(executedPreAts);
            allExecutedAts.addAll(postOutcome.executedAts());
            if (!postOutcome.passed()) {
                recordAndHandPostLandedCompositeCheckFailure(ctx, fieldPos, postOutcome.failureInfo());
                return new CompositeCoreOutcome(childId, computedArgs.childArgs(), List.of(), allExecutedAts);
            }

            return new CompositeCoreOutcome(childId, computedArgs.childArgs(), postOutcome.deferredChecks(), allExecutedAts);
        }

        return new CompositeCoreOutcome(null, null, List.of(), Set.of());
    }

    private PreChildNlOutcome checkPreChildCompositeNlFieldChecks(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            List<QuoteItem> quoteItems,
            boolean isList,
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
            String cScope = cPlan.scope();
            if (isList && quoteItems.isEmpty() && "每项".equals(cScope)) {
                executedAts.add(cPlan.at());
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

            if ("本身".equals(cScope) || "每项".equals(cScope)) {
                for (QuoteItem qi : quoteItems) {
                    SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(qi.joinedQuote()), null);
                    ArrayNode nlBindings = buildNlBindingsArray(ctx, inst, typeDef, boundParams, bracePaths, selfOverride);

                    ObjectNode currentObj = NF.objectNode();
                    if (qi.multi()) {
                        currentObj.set("quotes", toTextArrayNode(qi.quotes()));
                    } else {
                        currentObj.put("quote", qi.quotes().get(0));
                    }

                    ObjectNode nlInput = NF.objectNode();
                    nlInput.set("field", fldMeta.deepCopy());
                    nlInput.put("scope", cScope);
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
                }
            } else {
                ArrayNode allJoinedQuotesArr = NF.arrayNode(quoteItems.size());
                ArrayNode curItemsArr = NF.arrayNode(quoteItems.size());
                for (QuoteItem qi : quoteItems) {
                    allJoinedQuotesArr.add(qi.joinedQuote());
                    ObjectNode itemObj = NF.objectNode();
                    if (qi.multi()) {
                        itemObj.set("quotes", toTextArrayNode(qi.quotes()));
                    } else {
                        itemObj.put("quote", qi.quotes().get(0));
                    }
                    curItemsArr.add(itemObj);
                }
                SelfOverride selfOverride = new SelfOverride(fid, allJoinedQuotesArr, null);
                ArrayNode nlBindings = buildNlBindingsArray(ctx, inst, typeDef, boundParams, bracePaths, selfOverride);

                ObjectNode currentObj = NF.objectNode();
                currentObj.set("items", curItemsArr);

                ObjectNode nlInput = NF.objectNode();
                nlInput.set("field", fldMeta.deepCopy());
                nlInput.put("scope", "整体");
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
            }
            executedAts.add(cPlan.at());
        }

        return PreChildNlOutcome.ok(executedAts);
    }

    // =========================================================================
    // 4b. 列表字段（5.4：内置值列表、引用列表、静态复合列表）四步流程核心执行逻辑
    // =========================================================================

    private ListCoreOutcome runListFieldCore(
            ExecutionScheduleContext ctx,
            InstanceSnapshot initialInst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan,
            boolean enterChildren,
            ChildRecurseMode childRecurseMode,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        return runListFieldCore(
                ctx,
                initialInst,
                typeDef,
                typePlan,
                boundParams,
                fieldDef,
                fieldPlan,
                enterChildren,
                childRecurseMode,
                modelInstance,
                promptVersion,
                provider,
                backend,
                null,
                null
        );
    }

    private ListCoreOutcome runListFieldCore(
            ExecutionScheduleContext ctx,
            InstanceSnapshot initialInst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan,
            boolean enterChildren,
            ChildRecurseMode childRecurseMode,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            ProblemSnapshot initialPrevProblem,
            RegenStartTracking regenTracking
    ) throws SQLException {
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(initialInst.instanceId()));
        String fid = fieldDef.identifier().value();
        String fname = fieldDef.name();
        String vk = fieldPlan.valueKind();
        boolean isCompList = "静态复合类型".equals(vk);
        boolean isRefList = "引用".equals(vk);
        String fillMode = fieldPlan.fillMode();
        ListSpec listSpec = Objects.requireNonNull(fieldDef.listSpec(), "列表字段必须携带 listSpec");
        int minItems = listSpec.minItems();
        Integer maxItems = listSpec.maxItems();
        String fieldPos = inst.position() + "/" + fid;

        ObjectNode elemMeta = buildListElementTypeMeta(ctx, typeDef, fieldDef, fieldPlan);
        List<RefCandidate> refCandidates = isRefList
                ? getRefTargetCandidates(ctx, inst, fieldDef, boundParams)
                : null;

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
            ObjectNode fldMeta = buildFieldMetaJson(fieldDef);

            // 第 ① 步："列项" 调用及引文唯一定位
            ObjectNode listInput = NF.objectNode();
            listInput.set("materials", toTextArrayNode(materialTexts));
            listInput.set("field", fldMeta);
            listInput.set("element_type", elemMeta.deepCopy());
            if (prevProbSnap != null) {
                listInput.set("previous_problem", UnitValueCodec.projectPreviousProblem(prevProbSnap, true));
            }
            ListItemsAiOutcome listAi = invokeListItemsAi(
                    ctx,
                    inst,
                    fid,
                    listInput,
                    materialPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            JsonNode rawItemsArr = listAi.output().get("items");
            List<List<String>> itemPositionLists = listAi.itemPositionLists();
            int k = itemPositionLists.size();
            List<QuoteItem> quoteItems = new ArrayList<>(k);
            List<String> flatCandSources = new ArrayList<>();
            for (int idx = 0; idx < k; idx++) {
                JsonNode itNode = rawItemsArr.get(idx);
                List<String> posList = itemPositionLists.get(idx);
                if (itNode.has("quote")) {
                    quoteItems.add(new QuoteItem(false, List.of(itNode.get("quote").textValue()), posList));
                } else {
                    JsonNode qArr = itNode.get("quotes");
                    List<String> qs = new ArrayList<>(qArr.size());
                    for (JsonNode qn : qArr) {
                        qs.add(qn.textValue());
                    }
                    quoteItems.add(new QuoteItem(true, qs, posList));
                }
                flatCandSources.addAll(posList);
            }
            List<String> candSources = k >= 1 ? List.copyOf(flatCandSources) : null;

            // 第 ② 步："列全核验"（0 项照常核验；同轮同时重复与未列全时严格优先记 "重复"）与项数上下界检查
            ArrayNode compItemsArr = NF.arrayNode(k);
            for (int idx = 0; idx < k; idx++) {
                QuoteItem qi = quoteItems.get(idx);
                ObjectNode cItem = NF.objectNode();
                cItem.put("index", idx + 1);
                if (qi.multi()) {
                    cItem.set("quotes", toTextArrayNode(qi.quotes()));
                } else {
                    cItem.put("quote", qi.quotes().get(0));
                }
                compItemsArr.add(cItem);
            }
            ObjectNode compInput = NF.objectNode();
            compInput.set("materials", toTextArrayNode(materialTexts));
            compInput.set("field", fldMeta.deepCopy());
            compInput.set("items", compItemsArr);

            VerifyCompletenessAiOutcome compAi = invokeVerifyCompletenessAi(
                    ctx,
                    inst,
                    fid,
                    compInput,
                    materialPositions,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            JsonNode compOut = compAi.output();

            ListRoundFailure roundFail = null;
            if (compOut.get("has_duplicate").booleanValue()) {
                Set<Integer> dupIndices = new TreeSet<>();
                for (JsonNode grp : compOut.get("duplicate_groups")) {
                    for (JsonNode idxNode : grp) {
                        dupIndices.add(idxNode.intValue());
                    }
                }
                List<String> dupEv = new ArrayList<>();
                for (int dupIdx : dupIndices) {
                    dupEv.addAll(quoteItems.get(dupIdx - 1).positions());
                }
                roundFail = new ListRoundFailure(
                        ProblemKind.DUPLICATE,
                        FoundAtInput.ofVerification("列全核验"),
                        JudgmentInput.ofJudgment(
                                "存在重复项",
                                dupEv,
                                compOut.get("reason").textValue()
                        ),
                        false
                );
            } else if (!compOut.get("complete").booleanValue()) {
                List<String> evList = compAi.evidencePositions().isEmpty()
                        ? null
                        : compAi.evidencePositions();
                roundFail = new ListRoundFailure(
                        ProblemKind.INCOMPLETE_LIST,
                        FoundAtInput.ofVerification("列全核验"),
                        JudgmentInput.ofJudgment(
                                "未列全",
                                evList,
                                compOut.get("reason").textValue()
                        ),
                        false
                );
            } else if (k < minItems) {
                roundFail = new ListRoundFailure(
                        ProblemKind.MISSING,
                        FoundAtInput.ofVerification("列表项数检查"),
                        JudgmentInput.ofJudgment(
                                "项数不足",
                                null,
                                "列项数量为" + k + "项，少于最少" + minItems + "项的要求"
                        ),
                        false
                );
            } else if (maxItems != null && k > maxItems) {
                roundFail = new ListRoundFailure(
                        ProblemKind.UNCLEAR,
                        FoundAtInput.ofVerification("列表项数检查"),
                        JudgmentInput.ofJudgment(
                                "项数超限",
                                null,
                                "列项数量为" + k + "项，多于最多" + maxItems + "项的限制"
                        ),
                        false
                );
            }

            // 第 ③ 步：落地前确定性逐项提取/类型检查（1..k）+ 可立即判定的本字段 field_checks（1..m）
            List<PreLandedListCandItem> candItems = new ArrayList<>(k);
            List<DeferredCheckEntry> deferred = List.of();
            Set<String> executedAts = Set.of();

            if (roundFail == null) {
                if (isCompList) {
                    PreChildNlOutcome preOutcome = checkPreChildCompositeNlFieldChecks(
                            ctx,
                            inst,
                            typeDef,
                            typePlan,
                            boundParams,
                            fieldDef,
                            quoteItems,
                            true,
                            materialPositions,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend
                    );
                    if (!preOutcome.passed()) {
                        CheckFailureInfo preFail = preOutcome.failureInfo();
                        roundFail = new ListRoundFailure(
                                ProblemKind.UNCLEAR,
                                preFail.foundAt(),
                                preFail.judgment(),
                                false
                        );
                    } else {
                        executedAts = preOutcome.executedAts();
                    }
                } else {
                    // 阶段 3A：值列表或引用列表严格先按 1..k（多段 quotes 按 "\n" 拼接切片并以 itemPosList 为局部定位 scope）完成逐项提取/选择与类型检查
                    for (int idx = 0; idx < k; idx++) {
                        int idxI = idx + 1;
                        List<String> itemPosList = quoteItems.get(idx).positions();
                        if (isRefList && refCandidates.isEmpty()) {
                            roundFail = new ListRoundFailure(
                                    ProblemKind.UNCLEAR,
                                    FoundAtInput.ofVerification("抽取查找"),
                                    JudgmentInput.ofJudgment(
                                            "无法选择",
                                            itemPosList,
                                            "被引用目标列表为空，无法选择引用项"
                                    ),
                                    false
                            );
                            break;
                        }

                        List<String> sliceParts = new ArrayList<>(itemPosList.size());
                        for (String p : itemPosList) {
                            sliceParts.add(srcService.readDocOnConnection(
                                    ctx.connection(),
                                    ctx.executionRowId(),
                                    ctx.executionId(),
                                    p
                            ).text());
                        }
                        String itemSlice = String.join("\n", sliceParts);

                        if ("选择".equals(fillMode)) {
                            ArrayNode opts = isRefList
                                    ? buildRefSelectOptions(refCandidates)
                                    : buildValueSelectOptions(fieldDef);
                            ObjectNode selInput = NF.objectNode();
                            selInput.set("materials", toTextArrayNode(List.of(itemSlice)));
                            ObjectNode fieldObj = NF.objectNode();
                            fieldObj.put("name", fname);
                            fieldObj.put("description", fieldDef.description());
                            selInput.set("field", fieldObj);
                            selInput.set("options", opts);

                            PrimaryAiOutcome selAi = invokePrimaryFieldAi(
                                    ctx,
                                    inst,
                                    AiCallKind.SELECT.label(),
                                    fid,
                                    selInput,
                                    itemPosList,
                                    modelInstance,
                                    promptVersion,
                                    provider,
                                    backend
                            );
                            JsonNode selOut = selAi.output();
                            if (!selOut.get("found").booleanValue()) {
                                roundFail = new ListRoundFailure(
                                        ProblemKind.UNCLEAR,
                                        FoundAtInput.ofVerification("抽取查找"),
                                        JudgmentInput.ofJudgment(
                                                "列表项无法提取",
                                                itemPosList,
                                                "第" + idxI + "项按其出处无法提取或选择有效值"
                                        ),
                                        false
                                );
                                break;
                            }
                            String subPos = Objects.requireNonNull(selAi.locatedPos());
                            String subQt = selOut.get("quote").textValue();
                            if (isRefList) {
                                String rid = refCandidates.get(
                                        Integer.parseInt(selOut.get("selected").textValue()) - 1
                                ).itemId();
                                ChasedActiveItem chased = ctx.chaseActiveListItem(rid);
                                InstanceSnapshot cInst = (chased != null && chased.isComposite())
                                        ? chased.compositeChild()
                                        : null;
                                boolean rdy = chased != null
                                        && chased.extraction().status() == FieldStatus.CONFIRMED
                                        && (cInst == null || DependencyPredicates.isCompositeSubtreeDataReady(ctx, cInst));
                                candItems.add(new PreLandedListCandItem(rid, subQt, subPos, rdy, cInst));
                            } else {
                                candItems.add(new PreLandedListCandItem(
                                        selOut.get("selected").textValue(),
                                        subQt,
                                        subPos,
                                        true,
                                        null
                                ));
                            }
                        } else {
                            ObjectNode extInput = NF.objectNode();
                            extInput.set("materials", toTextArrayNode(List.of(itemSlice)));
                            ObjectNode fieldObj = NF.objectNode();
                            fieldObj.put("name", fname);
                            if (fieldDef.description() != null) {
                                fieldObj.put("description", fieldDef.description());
                            }
                            ObjectNode typeObj = NF.objectNode();
                            typeObj.put("base", fieldDef.type().format());
                            fieldObj.set("type", typeObj);
                            extInput.set("field", fieldObj);
                            extInput.set("params", UnitValueCodec.buildParamsForExtract(ctx, typeDef, boundParams));
                            extInput.set(
                                    "prior_fields",
                                    UnitValueCodec.buildPriorFieldsForExtract(ctx, inst, typeDef, typePlan, fid)
                            );

                            PrimaryAiOutcome extAi = invokePrimaryFieldAi(
                                    ctx,
                                    inst,
                                    AiCallKind.EXTRACT.label(),
                                    fid,
                                    extInput,
                                    itemPosList,
                                    modelInstance,
                                    promptVersion,
                                    provider,
                                    backend
                            );
                            JsonNode extOut = extAi.output();
                            if (!extOut.get("found").booleanValue()) {
                                roundFail = new ListRoundFailure(
                                        ProblemKind.UNCLEAR,
                                        FoundAtInput.ofVerification("抽取查找"),
                                        JudgmentInput.ofJudgment(
                                                "列表项无法提取",
                                                itemPosList,
                                                "第" + idxI + "项按其出处无法提取或选择有效值"
                                        ),
                                        false
                                );
                                break;
                            }
                            String subPos = Objects.requireNonNull(extAi.locatedPos());
                            String subQt = extOut.get("quote").textValue();
                            String vStr = extOut.get("value").textValue();
                            if (!InstRuntimeService.isBuiltinLiteralValueValid(fieldDef.type().format(), vStr, false)) {
                                roundFail = new ListRoundFailure(
                                        ProblemKind.UNCLEAR,
                                        FoundAtInput.ofVerification("类型检查"),
                                        JudgmentInput.ofJudgment(
                                                "类型不符",
                                                List.of(subPos),
                                                "第" + idxI + "项提取内容不符合目标值类型的规范字面量写法"
                                        ),
                                        false
                                );
                                break;
                            }
                            candItems.add(new PreLandedListCandItem(vStr, subQt, subPos, true, null));
                        }
                    }

                    // 阶段 3B：全部 1..k 项提取与字面量类型检查均通过后，按 1..m 执行可立即判定的每项/整体 field_checks
                    if (roundFail == null) {
                        FieldChecksOutcome fcOutcome = checkPreLandedValueOrRefListChecks(
                                ctx,
                                inst,
                                typeDef,
                                typePlan,
                                boundParams,
                                fieldDef,
                                isRefList,
                                candItems,
                                materialPositions,
                                modelInstance,
                                promptVersion,
                                provider,
                                backend
                        );
                        if (!fcOutcome.passed()) {
                            CheckFailureInfo fcFail = fcOutcome.failureInfo();
                            roundFail = new ListRoundFailure(
                                    ProblemKind.UNCLEAR,
                                    fcFail.foundAt(),
                                    fcFail.judgment(),
                                    fcFail.noRetryRelTime()
                            );
                        } else {
                            deferred = fcOutcome.deferredChecks();
                            executedAts = fcOutcome.executedAts();
                        }
                    }
                }
            }

            // 第 ④ 步：落地前任一步失败 -> 最多 1 次重新列项（相对时间无法比较不重列直交用户）；仍失败则 items: [] 零标识消耗 (G1)
            if (roundFail != null) {
                ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        roundFail.kind().label(),
                        fieldPos,
                        candSources,
                        roundFail.foundAt(),
                        roundFail.judgment(),
                        isRetryRound && p1ForRetry != null ? p1ForRetry.problemId() : null
                ));
                if (!isRetryRound && roundFail.noRetryRelTime()) {
                    handProblemDirectlyToUser(
                            ctx,
                            prob.problemId(),
                            "相对时间先后无法确定，不自动重试，直接请用户确认",
                            List.of(fieldPos)
                    );
                    return new ListCoreOutcome(false, null, List.of(), Set.of());
                }
                if (!isRetryRound) {
                    p1ForRetry = prob;
                    prevProbSnap = prob;
                    continue;
                }
                finalizeRetryFailureChain(ctx, p1ForRetry.problemId(), "重新列项", prob, List.of(fieldPos));
                return new ListCoreOutcome(false, null, List.of(), Set.of());
            }

            // 落地前全部通过：若曾触发重新列项则先自动结案 p1，随后一次性分配全局唯一标识落地
            if (p1ForRetry != null) {
                ctx.appendProblemStepOnConnection(p1ForRetry.problemId(), "重新列项", "自动重试通过");
                ctx.resolveProblemOnConnection(new ResolveProblemInput(
                        ctx.executionId(),
                        p1ForRetry.problemId(),
                        "自动解决",
                        null,
                        null,
                        null
                ));
            }

            if (!isCompList) {
                List<ExtractionInput> erItems = new ArrayList<>(candItems.size());
                for (PreLandedListCandItem ci : candItems) {
                    List<String> itemMats = List.of(ci.pos());
                    ValueSourceKind itemSrcKind = resolveNormalExtractSourceKind(ctx, itemMats);
                    if (isRefList) {
                        erItems.add(new ExtractionInput(
                                ValueKind.REF,
                                null,
                                null,
                                ci.val(),
                                new SourceInput(itemSrcKind, null, itemMats),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ));
                    } else {
                        erItems.add(new ExtractionInput(
                                ValueKind.LITERAL,
                                ci.val(),
                                null,
                                null,
                                new SourceInput(itemSrcKind, null, itemMats),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ));
                    }
                }
                ctx.putFieldOnConnection(new PutFieldInput(
                        inst.instanceId(),
                        fid,
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        erItems
                ));
                return new ListCoreOutcome(false, null, deferred, executedAts);
            }

            // 静态复合列表：一次性创建 1..k 个 COMPOSITE 子实例（0 项时不创建子实例）并绑定落地
            String childTypeName = fieldDef.type().format();
            TypePlanEntry childTypePlan = ctx.planIndex().typePlan(childTypeName);
            if (childTypePlan == null) {
                throw new StateRejectedException("执行计划缺少列表下层静态复合类型安排: " + childTypeName);
            }
            List<String> childIds = new ArrayList<>(quoteItems.size());
            List<ExtractionInput> erItems = new ArrayList<>(quoteItems.size());
            for (int idx = 0; idx < quoteItems.size(); idx++) {
                int seqI = idx + 1;
                List<String> itemPosList = quoteItems.get(idx).positions();
                InstanceSnapshot createdChild = ctx.createChildOnConnection(
                        inst.instanceId(),
                        fid,
                        seqI,
                        childTypeName,
                        itemPosList
                );
                String cid = createdChild.instanceId();
                childIds.add(cid);
                ValueSourceKind itemSrcKind = resolveNormalExtractSourceKind(ctx, itemPosList);
                erItems.add(new ExtractionInput(
                        ValueKind.COMPOSITE,
                        null,
                        cid,
                        null,
                        new SourceInput(itemSrcKind, null, itemPosList),
                        FieldStatus.CONFIRMED,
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
                    true,
                    erItems
            ));

            for (String cid : childIds) {
                inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
                ComputedChildArguments computedArgs = DependencyPredicates.computeChildArguments(
                        ctx,
                        inst,
                        typeDef,
                        boundParams,
                        fieldDef,
                        childTypePlan
                );
                if (enterChildren && childRecurseMode != null) {
                    advanceInstanceByMode(
                            ctx,
                            cid,
                            computedArgs.boundParams(),
                            childRecurseMode,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            null,
                            regenTracking
                    );
                }
            }

            // 子实例落表并可选推进后（含 0 项静态复合列表确认落地 items: [] 后）：判定表达式与延后自然语言 field_checks
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            FieldChecksOutcome postOutcome = evaluatePostLandedFieldChecks(
                    ctx,
                    inst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fieldDef,
                    executedAts,
                    null,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            Set<String> allExecutedAts = new LinkedHashSet<>(executedAts);
            allExecutedAts.addAll(postOutcome.executedAts());
            if (!postOutcome.passed()) {
                recordAndHandPostLandedCompositeCheckFailure(ctx, fieldPos, postOutcome.failureInfo());
                return new ListCoreOutcome(true, List.copyOf(childIds), List.of(), allExecutedAts);
            }

            return new ListCoreOutcome(true, List.copyOf(childIds), postOutcome.deferredChecks(), allExecutedAts);
        }

        return new ListCoreOutcome(false, null, List.of(), Set.of());
    }

    private FieldChecksOutcome checkPreLandedValueOrRefListChecks(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            FieldDef fieldDef,
            boolean isRefList,
            List<PreLandedListCandItem> candItems,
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

        int k = candItems.size();
        List<DeferredCheckEntry> deferred = new ArrayList<>();
        Set<String> executedAts = new LinkedHashSet<>();
        String tgtElemTy = isRefList
                ? UnitValueCodec.resolveRefUltimateElemType(typeDef, fieldDef)
                : fieldDef.type().format();

        boolean anyCandNotReady = false;
        for (PreLandedListCandItem ci : candItems) {
            if (!ci.ready()) {
                anyCandNotReady = true;
                break;
            }
        }

        for (int i = 0; i < checkDefs.size(); i++) {
            CheckDef cDef = checkDefs.get(i);
            CheckPlanEntry cPlan = checkPlans.get(i);
            String at = cPlan.at();
            String cScope = cPlan.scope();
            if (k == 0 && "每项".equals(cScope)) {
                executedAts.add(at);
                continue;
            }

            if ("表达式".equals(cPlan.form())) {
                ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cDef.content());
                boolean extReady = areExternalExprRefsReady(ctx, inst, boundParams, fid, cPlan, refs);
                if (!extReady) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }
                boolean usesSelf = refs.fieldHeads().contains(fid);
                if (usesSelf && anyCandNotReady) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                if ("每项".equals(cScope)) {
                    for (PreLandedListCandItem ci : candItems) {
                        ObjectNode itemBind = null;
                        if (usesSelf) {
                            if (isRefList) {
                                itemBind = UnitValueCodec.refRowToEvalRefBinding(ctx, ci.val(), true, false, null);
                            } else {
                                itemBind = NF.objectNode();
                                itemBind.put("type", tgtElemTy);
                                itemBind.put("value", ci.val());
                            }
                        }
                        EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                                ctx,
                                inst,
                                typeDef,
                                boundParams,
                                cDef.content(),
                                fid,
                                usesSelf ? fid : null,
                                itemBind
                        );
                        if (evalRes != EvalResult.TRUE) {
                            return FieldChecksOutcome.fail(new CheckFailureInfo(
                                    FoundAtInput.ofCheck(at, null),
                                    JudgmentInput.ofSystemExpr(cDef.content(), evalRes.label()),
                                    evalRes == EvalResult.UNCLEAR
                            ));
                        }
                    }
                } else {
                    ObjectNode listBind = null;
                    if (usesSelf) {
                        listBind = NF.objectNode();
                        if (isRefList) {
                            ArrayNode itemsArr = NF.arrayNode(k);
                            for (PreLandedListCandItem ci : candItems) {
                                itemsArr.add(UnitValueCodec.refRowToEvalRefBinding(ctx, ci.val(), false, false, null));
                            }
                            listBind.put("kind", "ref_list");
                            listBind.put("target_type", tgtElemTy);
                            listBind.set("items", itemsArr);
                        } else {
                            ArrayNode itemsArr = NF.arrayNode(k);
                            for (PreLandedListCandItem ci : candItems) {
                                ObjectNode elem = NF.objectNode();
                                elem.put("type", tgtElemTy);
                                elem.put("value", ci.val());
                                itemsArr.add(elem);
                            }
                            listBind.put("type", tgtElemTy);
                            listBind.set("items", itemsArr);
                        }
                    }
                    EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                            ctx,
                            inst,
                            typeDef,
                            boundParams,
                            cDef.content(),
                            null,
                            usesSelf ? fid : null,
                            listBind
                    );
                    if (evalRes != EvalResult.TRUE) {
                        return FieldChecksOutcome.fail(new CheckFailureInfo(
                                FoundAtInput.ofCheck(at, null),
                                JudgmentInput.ofSystemExpr(cDef.content(), evalRes.label()),
                                evalRes == EvalResult.UNCLEAR
                        ));
                    }
                }
            } else {
                List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(cDef.content());
                boolean extReady = areExternalNlBraceRefsReady(ctx, inst, boundParams, fid, bracePaths);
                if (!extReady || anyCandNotReady) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                ObjectNode fldMeta = buildFieldMetaJson(fieldDef);
                if ("每项".equals(cScope)) {
                    for (PreLandedListCandItem ci : candItems) {
                        String encVal = isRefList
                                ? UnitValueCodec.encodeRefTargetTopValue(ctx, ci.val())
                                : ci.val();
                        SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(encVal), ci.compInst());
                        ArrayNode nlBindings = buildNlBindingsArray(
                                ctx,
                                inst,
                                typeDef,
                                boundParams,
                                bracePaths,
                                selfOverride
                        );

                        ObjectNode currentObj = NF.objectNode();
                        currentObj.put("value", encVal);
                        currentObj.put("quote", ci.quote());

                        ObjectNode nlInput = NF.objectNode();
                        nlInput.set("field", fldMeta.deepCopy());
                        nlInput.put("scope", "每项");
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
                } else {
                    ArrayNode allEncNode = NF.arrayNode(k);
                    ArrayNode curItemsArr = NF.arrayNode(k);
                    for (PreLandedListCandItem ci : candItems) {
                        String ev = isRefList
                                ? UnitValueCodec.encodeRefTargetTopValue(ctx, ci.val())
                                : ci.val();
                        allEncNode.add(ev);
                        ObjectNode curItemObj = NF.objectNode();
                        curItemObj.put("value", ev);
                        curItemObj.put("quote", ci.quote());
                        curItemsArr.add(curItemObj);
                    }
                    SelfOverride selfOverride = new SelfOverride(fid, allEncNode, null);
                    ArrayNode nlBindings = buildNlBindingsArray(
                            ctx,
                            inst,
                            typeDef,
                            boundParams,
                            bracePaths,
                            selfOverride
                    );

                    ObjectNode currentObj = NF.objectNode();
                    currentObj.set("items", curItemsArr);

                    ObjectNode nlInput = NF.objectNode();
                    nlInput.set("field", fldMeta.deepCopy());
                    nlInput.put("scope", "整体");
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
                        executedAts.add(at);
                        List<String> evList = nlAi.evidencePositions().isEmpty()
                                ? null
                                : nlAi.evidencePositions();
                        return FieldChecksOutcome.fail(
                                new CheckFailureInfo(
                                        FoundAtInput.ofCheck(at, null),
                                        JudgmentInput.ofJudgment(
                                                "否",
                                                evList,
                                                nlOut.get("reason").textValue()
                                        ),
                                        false
                                ),
                                executedAts
                        );
                    }
                }
            }
            executedAts.add(at);
        }

        return FieldChecksOutcome.ok(List.copyOf(deferred), executedAts);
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
            Set<String> allFieldCheckAts = new LinkedHashSet<>();
            for (CheckPlanEntry cp : checkPlans) {
                allFieldCheckAts.add(cp.at());
            }
            return FieldChecksOutcome.ok(List.of(), allFieldCheckAts);
        }

        boolean selfReady = DependencyPredicates.isFieldValueReady(ctx, inst, fid);
        List<DeferredCheckEntry> deferred = new ArrayList<>();
        Set<String> newlyExecuted = new LinkedHashSet<>();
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
            String cScope = cPlan.scope();
            if (fq == Quantity.LIST && fRec.status() == FieldStatus.CONFIRMED && fRec.items().isEmpty() && "每项".equals(cScope)) {
                newlyExecuted.add(at);
                continue;
            }

            if ("表达式".equals(cPlan.form())) {
                ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cDef.content());
                boolean extReady = areExternalExprRefsReady(ctx, inst, boundParams, fid, cPlan, refs);
                if (!(selfReady && extReady)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                if (fq == Quantity.LIST && "每项".equals(cScope)) {
                    for (ExtractionResultSnapshot it : fRec.items()) {
                        ObjectNode itemBind = UnitValueCodec.landedListItemToTopEvalBinding(ctx, fieldDef, it);
                        EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                                ctx,
                                inst,
                                typeDef,
                                boundParams,
                                cDef.content(),
                                fid,
                                fid,
                                itemBind
                        );
                        if (evalRes != EvalResult.TRUE) {
                            newlyExecuted.add(at);
                            return FieldChecksOutcome.fail(
                                    new CheckFailureInfo(
                                            FoundAtInput.ofCheck(at, null),
                                            JudgmentInput.ofSystemExpr(cDef.content(), evalRes.label()),
                                            evalRes == EvalResult.UNCLEAR
                                    ),
                                    newlyExecuted
                            );
                        }
                    }
                } else {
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
                        newlyExecuted.add(at);
                        return FieldChecksOutcome.fail(
                                new CheckFailureInfo(
                                        FoundAtInput.ofCheck(at, null),
                                        JudgmentInput.ofSystemExpr(cDef.content(), evalRes.label()),
                                        evalRes == EvalResult.UNCLEAR
                                ),
                                newlyExecuted
                        );
                    }
                }
                newlyExecuted.add(at);
            } else {
                List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(cDef.content());
                boolean extReady = areExternalNlBraceRefsReady(ctx, inst, boundParams, fid, bracePaths);
                if (!(selfReady && extReady)) {
                    deferred.add(makeDeferredEntry(cPlan));
                    continue;
                }

                ObjectNode fldMeta = buildFieldMetaJson(fieldDef);
                if (fq != Quantity.LIST) {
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
                        newlyExecuted.add(at);
                        List<String> evList = nlAi.evidencePositions().isEmpty()
                                ? null
                                : nlAi.evidencePositions();
                        return FieldChecksOutcome.fail(
                                new CheckFailureInfo(
                                        FoundAtInput.ofCheck(at, null),
                                        JudgmentInput.ofJudgment(
                                                "否",
                                                evList,
                                                nlOut.get("reason").textValue()
                                        ),
                                        false
                                ),
                                newlyExecuted
                        );
                    }
                } else if ("每项".equals(cScope)) {
                    ArrayNode encList = (ArrayNode) UnitValueCodec.encodeInstanceFieldForAi(ctx, inst, fid);
                    List<ExtractionResultSnapshot> landedItems = fRec.items();
                    for (int idx = 0; idx < landedItems.size(); idx++) {
                        ExtractionResultSnapshot it = landedItems.get(idx);
                        String itemVal = encList.get(idx).textValue();
                        String quoteText = srcService.readDocOnConnection(
                                ctx.connection(),
                                ctx.executionRowId(),
                                ctx.executionId(),
                                it.source().materials().get(0)
                        ).text();
                        InstanceSnapshot compInst = resolveErTargetCompInst(ctx, it);
                        SelfOverride selfOverride = new SelfOverride(fid, NF.textNode(itemVal), compInst);
                        ArrayNode nlBindings = buildNlBindingsArray(
                                ctx,
                                inst,
                                typeDef,
                                boundParams,
                                bracePaths,
                                selfOverride
                        );

                        ObjectNode currentObj = NF.objectNode();
                        currentObj.put("value", itemVal);
                        currentObj.put("quote", quoteText);

                        ObjectNode nlInput = NF.objectNode();
                        nlInput.set("field", fldMeta.deepCopy());
                        nlInput.put("scope", "每项");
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
                            newlyExecuted.add(at);
                            List<String> evList = nlAi.evidencePositions().isEmpty()
                                    ? null
                                    : nlAi.evidencePositions();
                            return FieldChecksOutcome.fail(
                                    new CheckFailureInfo(
                                            FoundAtInput.ofCheck(at, null),
                                            JudgmentInput.ofJudgment(
                                                    "否",
                                                    evList,
                                                    nlOut.get("reason").textValue()
                                            ),
                                            false
                                    ),
                                    newlyExecuted
                            );
                        }
                    }
                } else {
                    ArrayNode encList = (ArrayNode) UnitValueCodec.encodeInstanceFieldForAi(ctx, inst, fid);
                    List<ExtractionResultSnapshot> landedItems = fRec.items();
                    ArrayNode curItemsArr = NF.arrayNode(landedItems.size());
                    for (int idx = 0; idx < landedItems.size(); idx++) {
                        ExtractionResultSnapshot it = landedItems.get(idx);
                        String itemVal = encList.get(idx).textValue();
                        String quoteText = srcService.readDocOnConnection(
                                ctx.connection(),
                                ctx.executionRowId(),
                                ctx.executionId(),
                                it.source().materials().get(0)
                        ).text();
                        ObjectNode curItemObj = NF.objectNode();
                        curItemObj.put("value", itemVal);
                        curItemObj.put("quote", quoteText);
                        curItemsArr.add(curItemObj);
                    }
                    SelfOverride selfOverride = new SelfOverride(fid, encList, null);
                    ArrayNode nlBindings = buildNlBindingsArray(
                            ctx,
                            inst,
                            typeDef,
                            boundParams,
                            bracePaths,
                            selfOverride
                    );

                    ObjectNode currentObj = NF.objectNode();
                    currentObj.set("items", curItemsArr);

                    ObjectNode nlInput = NF.objectNode();
                    nlInput.set("field", fldMeta.deepCopy());
                    nlInput.put("scope", "整体");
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
                        newlyExecuted.add(at);
                        List<String> evList = nlAi.evidencePositions().isEmpty()
                                ? null
                                : nlAi.evidencePositions();
                        return FieldChecksOutcome.fail(
                                new CheckFailureInfo(
                                        FoundAtInput.ofCheck(at, null),
                                        JudgmentInput.ofJudgment(
                                                "否",
                                                evList,
                                                nlOut.get("reason").textValue()
                                        ),
                                        false
                                ),
                                newlyExecuted
                        );
                    }
                }
                newlyExecuted.add(at);
            }
        }

        return FieldChecksOutcome.ok(List.copyOf(deferred), newlyExecuted);
    }

    private void advanceInstanceByMode(
            ExecutionScheduleContext ctx,
            String instId,
            Map<String, BoundParam> boundParams,
            ChildRecurseMode mode,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            Map<String, ProblemSnapshot> injectProblemMap,
            RegenStartTracking regenTracking
    ) throws SQLException {
        InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instId));
        CompositeTypeDef tDef = ctx.requireCompositeTypeDef(curInst.type());
        TypePlanEntry tPlan = Objects.requireNonNull(
                ctx.planIndex().typePlan(curInst.type()),
                "执行计划缺少类型安排: " + curInst.type()
        );
        Map<String, FieldDef> fDefMap = indexDeclaredFields(tDef);
        Set<Integer> executedTcs = new HashSet<>();

        if (mode == ChildRecurseMode.WITH_TYPE_CHECK_56) {
            runReadyExprTypeChecks56(
                    ctx,
                    instId,
                    tDef,
                    tPlan,
                    boundParams,
                    executedTcs,
                    true,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend,
                    regenTracking
            );
        }

        for (String subFid : tPlan.fieldOrder()) {
            curInst = Objects.requireNonNull(ctx.findComposite(instId));
            FieldStateSnapshot subState = UnitValueCodec.findFieldState(curInst, subFid);
            if (subState == null || subState.status() != FieldStatus.PENDING) {
                continue;
            }
            FieldDef subFDef = Objects.requireNonNull(fDefMap.get(subFid));
            FieldPlanEntry subFPlan = Objects.requireNonNull(tPlan.field(subFid));
            Quantity fq = subFDef.quantity();
            String vk = subFPlan.valueKind();

            if (mode == ChildRecurseMode.MODE_53_ONLY) {
                // "53_only" 永久固定推进过滤：仅按 S4 推进单值内置值类型字段（5.2）与单值静态复合类型字段（5.3）
                if (fq == Quantity.LIST || (!"内置值类型".equals(vk) && !"静态复合类型".equals(vk))) {
                    continue;
                }
            } else {
                // "54_static" 与 "56_with_type_check"：按 S4 推进 5.2–5.4 全部静态字段（跳过定义字段与动态类型字段）
                if (!STATIC_LIST_VALUE_KINDS.contains(vk)) {
                    continue;
                }
            }
            if (!DependencyPredicates.areFieldDependenciesReady(ctx, curInst, tPlan, subFid, boundParams)) {
                continue;
            }

            ProblemSnapshot injProb = injectProblemMap != null ? injectProblemMap.get(subFid) : null;

            if (fq != Quantity.LIST && ("内置值类型".equals(vk) || "引用".equals(vk))) {
                runSingleValueOrRefCore(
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
                        injProb,
                        true,
                        null
                );
            } else if (fq != Quantity.LIST && "静态复合类型".equals(vk)) {
                runCompositeFieldCore(
                        ctx,
                        curInst,
                        tDef,
                        tPlan,
                        boundParams,
                        subFDef,
                        true,
                        mode,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend,
                        injProb,
                        regenTracking
                );
            } else if (fq == Quantity.LIST) {
                runListFieldCore(
                        ctx,
                        curInst,
                        tDef,
                        tPlan,
                        boundParams,
                        subFDef,
                        subFPlan,
                        true,
                        mode,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend,
                        injProb,
                        regenTracking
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

            if (mode == ChildRecurseMode.WITH_TYPE_CHECK_56) {
                runReadyExprTypeChecks56(
                        ctx,
                        instId,
                        tDef,
                        tPlan,
                        boundParams,
                        executedTcs,
                        false,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend,
                        regenTracking
                );
            }
        }

        if (mode == ChildRecurseMode.WITH_TYPE_CHECK_56) {
            runRemainingTypeChecks56(
                    ctx,
                    instId,
                    tDef,
                    tPlan,
                    boundParams,
                    executedTcs,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend,
                    regenTracking
            );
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
                if (!fcFail.noRetryRelTime() && canLocallyReextractUnusedSingleField(curInst, tPlan, prevFid)) {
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
                    runSingleValueOrRefCore(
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

    public static void recordAndHandPostLandedCompositeCheckFailure(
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

    public static boolean canLocallyReextractUnusedFields(
            InstanceSnapshot inst,
            TypePlanEntry typePlan,
            List<String> invFields
    ) {
        if (invFields == null || invFields.isEmpty()) {
            return false;
        }
        for (String fid : invFields) {
            if (!canLocallyReextractUnusedSingleField(inst, typePlan, fid)) {
                return false;
            }
        }
        return true;
    }

    private static boolean canLocallyReextractUnusedSingleField(
            InstanceSnapshot inst,
            TypePlanEntry typePlan,
            String fieldIdent
    ) {
        FieldPlanEntry fp = typePlan.field(fieldIdent);
        if (fp == null
                || fp.quantity() == Quantity.LIST
                || (!"内置值类型".equals(fp.valueKind()) && !"引用".equals(fp.valueKind()))) {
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

    // =========================================================================
    // 4c. 类型校验（5.5）判定时机、求值/AI 判断、无消费者单值字段局部重抽与复核核心逻辑
    // =========================================================================

    public static boolean isTypeCheckReady(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            CheckDef tcDef,
            CheckPlanEntry tcPlan
    ) {
        if ("表达式".equals(tcPlan.form())) {
            ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(tcDef.content());
            for (String ufid : tcPlan.usedFields()) {
                if (!DependencyPredicates.isFieldValueReady(ctx, inst, ufid)) {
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

        // 自然语言类型校验：本实例存在任一 "待处理" 字段时一律暂缓（规范 五、7）
        for (FieldStateSnapshot fSnap : inst.fields()) {
            if (fSnap.status() == FieldStatus.PENDING) {
                return false;
            }
        }
        List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(tcDef.content());
        if (bracePaths.isEmpty()) {
            for (String fid : typePlan.fieldOrder()) {
                if (!DependencyPredicates.isFieldValueReady(ctx, inst, fid)) {
                    return false;
                }
            }
            return true;
        }
        for (BracePath bpPath : bracePaths) {
            String head = bpPath.segments().get(0);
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

    private SingleTypeCheckEvalOutcome evaluateSingleReadyTypeCheck(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            CheckDef tcDef,
            CheckPlanEntry tcPlan,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String at = tcPlan.at();
        if ("表达式".equals(tcPlan.form())) {
            EvalResult evalRes = UnitValueCodec.evaluateExpressionOnDemand(
                    ctx,
                    inst,
                    typeDef,
                    boundParams,
                    tcDef.content(),
                    null,
                    null,
                    null
            );
            if (evalRes == EvalResult.TRUE) {
                return SingleTypeCheckEvalOutcome.passed(evalRes.label());
            }
            ProblemKind pKind = (evalRes == EvalResult.UNCLEAR)
                    ? ProblemKind.UNCLEAR
                    : ProblemKind.CONTRADICTION;
            return SingleTypeCheckEvalOutcome.failed(
                    pKind,
                    tcPlan.usedFields(),
                    FoundAtInput.ofCheck(at, null),
                    JudgmentInput.ofSystemExpr(tcDef.content(), evalRes.label()),
                    evalRes.label()
            );
        }

        ArrayNode nlBindings = buildNlTypeCheckBindings(ctx, inst, typeDef, typePlan, boundParams, tcDef);
        ObjectNode nlInput = NF.objectNode();
        nlInput.put("sentence", typeDef.sentence());
        nlInput.put("check_text", tcDef.content());
        nlInput.set("bindings", nlBindings);

        List<String> materialPositions = new ArrayList<>(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            materialPositions.add(m.position());
        }

        NlCheckAiOutcome nlAi = invokeTypeCheckNlAi(
                ctx,
                inst,
                nlInput,
                materialPositions,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
        JsonNode nlOut = nlAi.output();
        if ("是".equals(nlOut.get("conclusion").textValue())) {
            return SingleTypeCheckEvalOutcome.passed(null);
        }

        // 按 S4 字段顺序去重保序排列 involved_fields
        Set<String> rawInv = new HashSet<>();
        for (JsonNode fNode : nlOut.get("involved_fields")) {
            rawInv.add(fNode.textValue());
        }
        List<String> invS4 = new ArrayList<>(rawInv.size());
        for (String fid : typePlan.fieldOrder()) {
            if (rawInv.contains(fid)) {
                invS4.add(fid);
            }
        }
        List<String> evList = nlAi.evidencePositions().isEmpty()
                ? null
                : nlAi.evidencePositions();
        return SingleTypeCheckEvalOutcome.failed(
                ProblemKind.CONTRADICTION,
                invS4,
                FoundAtInput.ofCheck(at, null),
                JudgmentInput.ofJudgment("否", evList, nlOut.get("reason").textValue()),
                null
        );
    }

    public static ArrayNode buildNlTypeCheckBindings(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            CheckDef tcDef
    ) {
        List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(tcDef.content());
        if (!bracePaths.isEmpty()) {
            return buildNlBindingsArray(ctx, inst, typeDef, boundParams, bracePaths, null);
        }
        Map<String, FieldDef> fDefMap = indexDeclaredFields(typeDef);
        ArrayNode nlBindings = NF.arrayNode(typePlan.fieldOrder().size());
        for (String fid : typePlan.fieldOrder()) {
            FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid));
            ObjectNode bObj = NF.objectNode();
            bObj.put("ref", fid);
            bObj.put("name", fDef.name());
            bObj.set("value", UnitValueCodec.encodeInstanceFieldForAi(ctx, inst, fid));
            nlBindings.add(bObj);
        }
        return nlBindings;
    }

    private LocalReextractOutcome executeLocalReextractForContradiction(
            ExecutionScheduleContext ctx,
            String instanceId,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            ProblemSnapshot p1Snap,
            List<String> invFields,
            int upToTcIdx1Based,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instanceId));
        String instPos = curInst.position();
        String p1Id = p1Snap.problemId();
        Map<String, FieldDef> fDefMap = indexDeclaredFields(typeDef);

        Set<String> rawInvSet = new HashSet<>(invFields);
        List<String> invS4 = new ArrayList<>(rawInvSet.size());
        for (String fid : typePlan.fieldOrder()) {
            if (rawInvSet.contains(fid)) {
                invS4.add(fid);
            }
        }

        Set<FieldCheckKey> verifiedFieldChecks = new LinkedHashSet<>();
        Set<FieldCheckKey> deferredFieldChecks = new LinkedHashSet<>();
        Set<Integer> verifiedTypeChecks = new LinkedHashSet<>();
        Set<Integer> deferredTypeChecks = new LinkedHashSet<>();
        String failedOtherFid = null;

        List<String> retried = new ArrayList<>(invS4.size());
        String lastAction = "重新抽取";

        // 阶段 3A：按 S4 顺序逐字段按需重置为待处理并执行单次无套娃重抽/重选
        for (String fid : invS4) {
            FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid));
            FieldPlanEntry fPlan = Objects.requireNonNull(typePlan.field(fid));
            List<CheckPlanEntry> fCheckPlans = typePlan.fieldChecks(fid);
            for (CheckPlanEntry cp : fCheckPlans) {
                FieldCheckKey ckKey = new FieldCheckKey(fid, cp.at());
                verifiedFieldChecks.remove(ckKey);
                deferredFieldChecks.add(ckKey);
            }
            lastAction = "选择".equals(fPlan.fillMode()) ? "重新选择" : "重新抽取";
            retried.add(fid);

            // 仅将当前即将重抽的 fid 单独重置为待处理（严禁循环前批量重置后续字段，确保前序失败提前退出时不污染未重抽后序字段）
            InstanceSnapshot resetInst = ctx.putFieldOnConnection(new PutFieldInput(
                    instanceId,
                    fid,
                    FieldStatus.PENDING,
                    null,
                    null,
                    false,
                    null,
                    false,
                    null
            ));
            List<DeferredCheckEntry> deferredAfter = runSingleValueOrRefCore(
                    ctx,
                    resetInst,
                    typeDef,
                    typePlan,
                    boundParams,
                    fDef,
                    fPlan,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend,
                    p1Snap,
                    false,
                    p1Snap
            );
            curInst = Objects.requireNonNull(ctx.findComposite(instanceId));
            FieldStateSnapshot afterFieldState = UnitValueCodec.findFieldState(curInst, fid);
            if (afterFieldState == null || afterFieldState.status() != FieldStatus.CONFIRMED) {
                return new LocalReextractOutcome(
                        false,
                        retried,
                        verifiedFieldChecks,
                        deferredFieldChecks,
                        verifiedTypeChecks,
                        deferredTypeChecks,
                        failedOtherFid
                );
            }
            Set<String> defAts = new HashSet<>(deferredAfter.size());
            for (DeferredCheckEntry d : deferredAfter) {
                defAts.add(d.at());
            }
            for (CheckPlanEntry cp : fCheckPlans) {
                if (!defAts.contains(cp.at())) {
                    FieldCheckKey ckKey = new FieldCheckKey(fid, cp.at());
                    deferredFieldChecks.remove(ckKey);
                    verifiedFieldChecks.add(ckKey);
                }
            }
        }

        // 阶段 3B：按 S4 顺序复核其他已确认字段（及被重抽字段间前指后）上引用了对应被重抽字段的 field_checks
        Set<String> invSet = Set.copyOf(invS4);
        for (String otherFid : typePlan.fieldOrder()) {
            curInst = Objects.requireNonNull(ctx.findComposite(instanceId));
            FieldStateSnapshot otherState = UnitValueCodec.findFieldState(curInst, otherFid);
            if (otherState == null || otherState.status() != FieldStatus.CONFIRMED) {
                continue;
            }
            Set<String> refTargets;
            if (invSet.contains(otherFid)) {
                int idxInInv = invS4.indexOf(otherFid);
                if (idxInInv + 1 >= invS4.size()) {
                    continue;
                }
                refTargets = Set.copyOf(invS4.subList(idxInInv + 1, invS4.size()));
            } else {
                refTargets = invSet;
            }

            FieldDef otherFDef = Objects.requireNonNull(fDefMap.get(otherFid));
            List<CheckDef> otherCDefs = otherFDef.fieldChecks();
            List<CheckPlanEntry> otherCPlans = typePlan.fieldChecks(otherFid);
            Set<String> targetAts = new HashSet<>();
            for (int i = 0; i < otherCDefs.size(); i++) {
                if (fieldCheckReferencesAny(otherCDefs.get(i), otherCPlans.get(i), refTargets)) {
                    targetAts.add(otherCPlans.get(i).at());
                }
            }
            if (targetAts.isEmpty()) {
                continue;
            }

            for (String at : targetAts) {
                FieldCheckKey ckKey = new FieldCheckKey(otherFid, at);
                verifiedFieldChecks.remove(ckKey);
                deferredFieldChecks.add(ckKey);
            }

            FieldChecksOutcome fcOutcome = evaluatePostLandedFieldChecks(
                    ctx,
                    curInst,
                    typeDef,
                    typePlan,
                    boundParams,
                    otherFDef,
                    Set.of(),
                    targetAts,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            for (String execAt : fcOutcome.executedAts()) {
                FieldCheckKey ckKey = new FieldCheckKey(otherFid, execAt);
                deferredFieldChecks.remove(ckKey);
                verifiedFieldChecks.add(ckKey);
            }
            if (!fcOutcome.passed()) {
                failedOtherFid = otherFid;
                CheckFailureInfo fcFail = fcOutcome.failureInfo();
                String otherPos = instPos + "/" + otherFid;
                ProblemSnapshot p2 = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        ProblemKind.UNCLEAR.label(),
                        otherPos,
                        null,
                        fcFail.foundAt(),
                        fcFail.judgment(),
                        p1Id
                ));
                finalizeRetryFailureChain(ctx, p1Id, lastAction, p2, List.of(otherPos));
                return new LocalReextractOutcome(
                        false,
                        retried,
                        verifiedFieldChecks,
                        deferredFieldChecks,
                        verifiedTypeChecks,
                        deferredTypeChecks,
                        failedOtherFid
                );
            }
        }

        // 阶段 3C：按 1..upToTcIdx1Based 顺序复核前置及当前 type_checks
        List<CheckDef> tcDefs = typeDef.typeChecks();
        List<CheckPlanEntry> tcPlans = typePlan.typeChecks();
        for (int idx0 = 0; idx0 < upToTcIdx1Based; idx0++) {
            int tcIdx1 = idx0 + 1;
            CheckDef tcd = tcDefs.get(idx0);
            CheckPlanEntry tcp = tcPlans.get(idx0);
            if (idx0 < upToTcIdx1Based - 1 && !typeCheckReferencesAny(tcd, tcp, invSet)) {
                continue;
            }
            curInst = Objects.requireNonNull(ctx.findComposite(instanceId));
            if (!isTypeCheckReady(ctx, curInst, typePlan, boundParams, tcd, tcp)) {
                deferredTypeChecks.add(tcIdx1);
                continue;
            }
            SingleTypeCheckEvalOutcome tcCheckRes = evaluateSingleReadyTypeCheck(
                    ctx,
                    curInst,
                    typeDef,
                    typePlan,
                    boundParams,
                    tcd,
                    tcp,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (!tcCheckRes.passed()) {
                ProblemSnapshot p2 = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        tcCheckRes.problemKind().label(),
                        instPos,
                        null,
                        tcCheckRes.foundAt(),
                        tcCheckRes.judgment(),
                        p1Id
                ));
                List<String> inv2 = tcCheckRes.invFields().isEmpty()
                        ? typePlan.fieldOrder()
                        : tcCheckRes.invFields();
                List<String> inv2Positions = toFieldInstancePositions(instPos, inv2);
                finalizeRetryFailureChain(ctx, p1Id, lastAction, p2, inv2Positions);
                return new LocalReextractOutcome(
                        false,
                        retried,
                        verifiedFieldChecks,
                        deferredFieldChecks,
                        verifiedTypeChecks,
                        deferredTypeChecks,
                        failedOtherFid
                );
            }
            verifiedTypeChecks.add(tcIdx1);
        }

        // 阶段 3D：全部复核通过 -> p1 追加 (lastAction, "自动重试通过") 并完结为 "已解决（自动）"
        ctx.appendProblemStepOnConnection(p1Id, lastAction, "自动重试通过");
        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                ctx.executionId(),
                p1Id,
                "自动解决",
                null,
                null,
                null
        ));
        return new LocalReextractOutcome(
                true,
                retried,
                verifiedFieldChecks,
                deferredFieldChecks,
                verifiedTypeChecks,
                deferredTypeChecks,
                null
        );
    }

    // =========================================================================
    // 4d. 重新生成（5.6 unit.regenerate）单连接三步作废重建、上层原地换绑与依赖传播复核
    // =========================================================================

    private static final class RegenStartTracking {
        private final String startInstanceId;
        private final ProblemSnapshot causeContradictionP1;
        private boolean contradictionFailed;

        private RegenStartTracking(String startInstanceId, ProblemSnapshot causeContradictionP1) {
            this.startInstanceId = Objects.requireNonNull(startInstanceId, "startInstanceId");
            this.causeContradictionP1 = causeContradictionP1;
        }

        private ProblemSnapshot causeP1For(String instanceId) {
            return startInstanceId.equals(instanceId) ? causeContradictionP1 : null;
        }
    }

    private record ContradictionLookup(
            List<String> involvedFields,
            int tcIdx1Based
    ) {
    }

    private record AncestorPreLevelRecord(
            String ancestorInstanceId,
            String originFidInParent,
            Set<String> affectedFields,
            Map<String, String> levelRecords
    ) {
    }

    record RegenerateCoreOutcome(
            String newTargetInstanceId,
            List<String> voidedIds,
            List<RegeneratedFieldEntry> regeneratedFields
    ) {
    }

    private RegenerateResult executeRegenerateSingleTx(
            String targetInstanceId,
            String trigger,
            String reason,
            String previousProblemId,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleUnitTransaction(
                UnitErrorCode.CAP_REGENERATE,
                targetInstanceId,
                (conn, lockedExecRowId, lockedMeta) -> executeRegenerateOnLockedConnection(
                        conn,
                        lockedExecRowId,
                        lockedMeta,
                        targetInstanceId,
                        trigger,
                        reason,
                        previousProblemId,
                        rawRootParamsObj,
                        modelInstance,
                        promptVersion,
                        backend
                )
        );
    }

    private RegenerateResult executeRegenerateOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String targetInstanceId,
            String trigger,
            String reason,
            String previousProblemId,
            ObjectNode rawRootParamsObj,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) throws SQLException {
        long executionRowId = findExecutionRowIdOfCompositeOrThrow(conn, targetInstanceId);
        if (executionRowId != lockedExecRowId) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + targetInstanceId
            );
        }
        ExecutionRecord execRecord = lockedMeta.record();

        // 第 3 层 ①–③：INSTANCE_NOT_FOUND -> INSTANCE_ALREADY_VOIDED -> R6 内置定义部件拦截（允许 COMPLETED 活动实例）
        List<InstanceSnapshot> initialComposites =
                InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(conn, executionRowId);
        InstanceSnapshot targetInitial = null;
        for (InstanceSnapshot snap : initialComposites) {
            if (targetInstanceId.equals(snap.instanceId())) {
                targetInitial = snap;
                break;
            }
        }
        if (targetInitial == null) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    "未找到复合实例: " + targetInstanceId
            );
        }
        if (targetInitial.voided()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_ALREADY_VOIDED,
                    "已作废的实例不能作为重新生成起点: " + targetInstanceId
            );
        }
        if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(targetInitial.type())) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "内置定义部件复合实例不接受重新生成调用: " + targetInitial.type()
            );
        }

        // 第 3 层 ④：加载计划快照并沿活跃祖先链推导各层 bound_params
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
        InstanceSnapshot targetInst = Objects.requireNonNull(ctx.findComposite(targetInstanceId));
        Map<String, Map<String, BoundParam>> paramsByInst;
        try {
            paramsByInst = new LinkedHashMap<>(
                    DependencyPredicates.deriveAllBoundParamsAlongAncestors(ctx, targetInst, rawRootParamsObj)
            );
        } catch (ParamBindingException ex) {
            throw UnitException.precheck(UnitErrorCode.PARAM_BINDING_INVALID, ex.getMessage(), ex);
        }

        CompositeTypeDef targetTypeDef = ctx.requireCompositeTypeDef(targetInst.type());
        TypePlanEntry targetTypePlan = planIndex.typePlan(targetInst.type());
        if (targetTypePlan == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + targetInst.type());
        }
        String targetPos = targetInst.position();

        // 第 3 层 ⑤：previous_problem_id 存在性、触发方式配对与涉及字段反查
        ProblemSnapshot prevProbSnap = null;
        List<String> injectFields = List.of();
        Integer contradictionTcIdx1 = null;

        if (previousProblemId != null) {
            for (ProblemSnapshot p : ctx.queryProblems()) {
                if (previousProblemId.equals(p.problemId())) {
                    prevProbSnap = p;
                    break;
                }
            }
            if (prevProbSnap == null) {
                throw UnitException.precheck(
                        UnitErrorCode.PROBLEM_NOT_FOUND,
                        "当前执行中未找到问题记录: " + previousProblemId
                );
            }

            if (TRIGGER_CONTRADICTION.equals(trigger)) {
                if (!targetPos.equals(prevProbSnap.position())
                        || prevProbSnap.kind() != ProblemKind.CONTRADICTION
                        || prevProbSnap.handTo() != null
                        || prevProbSnap.outcome() != null) {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "类型校验矛盾触发下 previous_problem_id 必须是本实例未交出未完结的 '矛盾' 问题: "
                                    + previousProblemId
                    );
                }
                ContradictionLookup lookup = lookupContradictionInvolvedFieldsFromProblem(
                        conn,
                        executionRowId,
                        targetPos,
                        targetTypeDef,
                        targetTypePlan,
                        prevProbSnap
                );
                injectFields = lookup.involvedFields();
                contradictionTcIdx1 = lookup.tcIdx1Based();
            } else {
                if (!BLOCKING_FILLING_PROBLEM_KINDS.contains(prevProbSnap.kind())) {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "显式重建的 previous_problem_id 必须为阻塞类填充问题: " + prevProbSnap.kind().label()
                    );
                }
                String pPos = prevProbSnap.position();
                Set<String> declaredFids = new HashSet<>(targetTypePlan.fieldOrder());
                if (targetPos.equals(pPos)) {
                    if (prevProbSnap.kind() == ProblemKind.CONTRADICTION) {
                        injectFields = lookupContradictionInvolvedFieldsFromProblem(
                                conn,
                                executionRowId,
                                targetPos,
                                targetTypeDef,
                                targetTypePlan,
                                prevProbSnap
                        ).involvedFields();
                    } else if (prevProbSnap.kind() == ProblemKind.OMISSION) {
                        injectFields = lookupOmissionInvolvedFieldsFromLogs(
                                conn,
                                executionRowId,
                                targetPos,
                                targetTypePlan
                        );
                    } else {
                        injectFields = List.of();
                    }
                } else if (pPos.startsWith(targetPos + "/")) {
                    String rem = pPos.substring(targetPos.length() + 1);
                    if (rem.indexOf('/') >= 0 || rem.indexOf('[') >= 0 || !declaredFids.contains(rem)) {
                        throw UnitException.precheck(
                                UnitErrorCode.FORMAT_VALUE_INVALID,
                                "previous_problem_id 位置不属于目标实例顶层声明字段: " + pPos
                        );
                    }
                    injectFields = List.of(rem);
                } else {
                    throw UnitException.precheck(
                            UnitErrorCode.FORMAT_VALUE_INVALID,
                            "previous_problem_id 位置与目标实例不匹配: " + pPos
                    );
                }
            }
        }

        // 第 3 层 ⑥：目标实例已绑定素材非空
        if (targetInst.materials().isEmpty()) {
            throw UnitException.precheck(
                    UnitErrorCode.INSTANCE_MATERIAL_EMPTY,
                    "目标实例尚未绑定任何素材片段: " + targetInstanceId
            );
        }

        // 第 3 层 ⑦：核对模型实例存在且已启用
        ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

        // 第 3 层 ⑧：显式传入 reason 列宽检查
        if (reason != null && reason.length() > InstRuntimeService.MAX_VOID_REASON_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "reason 超过 255 字符列宽上限: length=" + reason.length()
            );
        }

        long maxCallLogIdBefore = queryMaxAiCallLogIdOnConnection(conn);
        Map<String, BoundParam> targetBound = Objects.requireNonNull(paramsByInst.get(targetInst.instanceId()));

        if (TRIGGER_CONTRADICTION.equals(trigger)) {
            if (prevProbSnap == null) {
                List<CheckDef> tcDefs = targetTypeDef.typeChecks();
                List<CheckPlanEntry> tcPlans = targetTypePlan.typeChecks();
                if (tcDefs.size() != tcPlans.size()) {
                    throw new StateRejectedException(
                            "执行计划类型校验条数 (" + tcPlans.size() + ") 与类型定义 (" + tcDefs.size() + ") 不一致: "
                                    + targetInst.type()
                    );
                }

                int failedIdx1 = -1;
                SingleTypeCheckEvalOutcome failedTcRes = null;
                for (int idx1 = 1; idx1 <= tcDefs.size(); idx1++) {
                    targetInst = Objects.requireNonNull(ctx.findComposite(targetInstanceId));
                    CheckDef tcd = tcDefs.get(idx1 - 1);
                    CheckPlanEntry tcp = tcPlans.get(idx1 - 1);
                    if (!isTypeCheckReady(ctx, targetInst, targetTypePlan, targetBound, tcd, tcp)) {
                        continue;
                    }
                    SingleTypeCheckEvalOutcome tcRes = evaluateSingleReadyTypeCheck(
                            ctx,
                            targetInst,
                            targetTypeDef,
                            targetTypePlan,
                            targetBound,
                            tcd,
                            tcp,
                            modelInstance,
                            promptVersion,
                            resolvedProvider,
                            backend
                    );
                    if (!tcRes.passed()) {
                        failedIdx1 = idx1;
                        failedTcRes = tcRes;
                        break;
                    }
                }

                // 分支 ①：无任何不通过项（全通过或全暂缓）-> regenerated: false
                if (failedTcRes == null) {
                    return buildRegenerateResponse(ctx, maxCallLogIdBefore, false, null, List.of(), List.of());
                }

                targetInst = Objects.requireNonNull(ctx.findComposite(targetInstanceId));
                if (targetInst.status() == InstanceStatus.COMPLETED) {
                    instService.reopenCompletedInstanceToProcessingOnConnection(conn, executionRowId, targetInstanceId);
                    ctx.invalidateInstancesCache();
                }

                ProblemSnapshot p1 = ctx.recordProblemOnConnection(new RecordProblemInput(
                        ctx.executionId(),
                        failedTcRes.problemKind().label(),
                        targetPos,
                        null,
                        failedTcRes.foundAt(),
                        failedTcRes.judgment(),
                        null
                ));

                // 分支 ②：不同事件相对时间无法比较得 "不清楚" -> 直交用户，regenerated: false
                if (failedTcRes.problemKind() == ProblemKind.UNCLEAR) {
                    List<String> targets = failedTcRes.invFields().isEmpty()
                            ? targetTypePlan.fieldOrder()
                            : failedTcRes.invFields();
                    List<String> invPos = toFieldInstancePositions(targetPos, targets);
                    handProblemDirectlyToUser(
                            ctx,
                            p1.problemId(),
                            "相对时间先后无法确定，不自动重试，直接请用户确认",
                            invPos
                    );
                    return buildRegenerateResponse(ctx, maxCallLogIdBefore, false, null, List.of(), List.of());
                }

                prevProbSnap = p1;
                injectFields = failedTcRes.invFields();
                contradictionTcIdx1 = failedIdx1;
            }

            // 分支 ③：纯参数矛盾（injectFields 为空）-> 全字段置待引导直交用户，regenerated: false
            if (injectFields.isEmpty()) {
                targetInst = Objects.requireNonNull(ctx.findComposite(targetInstanceId));
                if (targetInst.status() == InstanceStatus.COMPLETED) {
                    instService.reopenCompletedInstanceToProcessingOnConnection(conn, executionRowId, targetInstanceId);
                    ctx.invalidateInstancesCache();
                }
                List<String> allPos = toFieldInstancePositions(targetPos, targetTypePlan.fieldOrder());
                handProblemDirectlyToUser(
                        ctx,
                        prevProbSnap.problemId(),
                        "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                        allPos
                );
                return buildRegenerateResponse(ctx, maxCallLogIdBefore, false, null, List.of(), List.of());
            }

            // 分支 ④：仅涉及无下游消费者的单值值/单值引用字段 -> 原实例局部单次重抽复核，regenerated: false
            targetInst = Objects.requireNonNull(ctx.findComposite(targetInstanceId));
            if (canLocallyReextractUnusedFields(targetInst, targetTypePlan, injectFields)) {
                if (targetInst.status() == InstanceStatus.COMPLETED) {
                    instService.reopenCompletedInstanceToProcessingOnConnection(conn, executionRowId, targetInstanceId);
                    ctx.invalidateInstancesCache();
                }
                executeLocalReextractForContradiction(
                        ctx,
                        targetInstanceId,
                        targetTypeDef,
                        targetTypePlan,
                        targetBound,
                        prevProbSnap,
                        injectFields,
                        Objects.requireNonNull(contradictionTcIdx1),
                        modelInstance,
                        promptVersion,
                        resolvedProvider,
                        backend
                );
                return buildRegenerateResponse(ctx, maxCallLogIdBefore, false, null, List.of(), List.of());
            }

            // 非局部矛盾 -> C -> C' 整实例重建
            String startVoidReason = "因问题 " + prevProbSnap.problemId() + " 重新生成";
            RegenerateCoreOutcome coreOutcome = executeRegenerateCore(
                    ctx,
                    targetInst,
                    paramsByInst,
                    startVoidReason,
                    injectFields,
                    prevProbSnap,
                    prevProbSnap,
                    ChildRecurseMode.WITH_TYPE_CHECK_56,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend
            );
            return buildRegenerateResponse(
                    ctx,
                    maxCallLogIdBefore,
                    true,
                    coreOutcome.newTargetInstanceId(),
                    coreOutcome.voidedIds(),
                    coreOutcome.regeneratedFields()
            );
        }

        // trigger == "显式重建"（保持原问题 steps / hand_to / outcome 一字不改）
        final String startVoidReason;
        if (reason != null) {
            startVoidReason = reason;
        } else if (prevProbSnap != null) {
            startVoidReason = "因问题 " + prevProbSnap.problemId() + " 重新生成";
        } else {
            startVoidReason = "显式重新生成";
        }

        RegenerateCoreOutcome coreOutcome = executeRegenerateCore(
                ctx,
                targetInst,
                paramsByInst,
                startVoidReason,
                injectFields,
                prevProbSnap,
                null,
                ChildRecurseMode.WITH_TYPE_CHECK_56,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend
        );
        return buildRegenerateResponse(
                ctx,
                maxCallLogIdBefore,
                true,
                coreOutcome.newTargetInstanceId(),
                coreOutcome.voidedIds(),
                coreOutcome.regeneratedFields()
        );
    }

    private RegenerateCoreOutcome executeRegenerateCore(
            ExecutionScheduleContext ctx,
            InstanceSnapshot targetInst,
            Map<String, Map<String, BoundParam>> paramsByInst,
            String startVoidReason,
            List<String> injectFields,
            ProblemSnapshot injectProbSnap,
            ProblemSnapshot contradictionP1ForOutcome,
            ChildRecurseMode childRecurseMode,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        if (startVoidReason.length() > InstRuntimeService.MAX_VOID_REASON_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "作废原因超过 255 字符列宽上限: length=" + startVoidReason.length()
            );
        }
        String propVoidReason = "因上游依赖重新生成而作废";
        Connection conn = ctx.connection();
        long execRowId = ctx.executionRowId();

        // 收集活跃上层祖先链 [P1, P2, ..., Root]
        List<InstanceSnapshot> ancestors = new ArrayList<>();
        String curParentId = targetInst.parentInstanceId();
        while (curParentId != null) {
            InstanceSnapshot pSnap = Objects.requireNonNull(ctx.findComposite(curParentId));
            ancestors.add(pSnap);
            curParentId = pSnap.parentInstanceId();
        }

        // ① 第一步：将旧起点子树中原本未作废行置 voided = 1, active_marker = NULL, voided_by = NULL（释放列表项活跃槽位）
        List<Long> newlyVoidedRowIds = new ArrayList<>(instService.voidActiveSubtreeRowsOnConnection(
                conn,
                execRowId,
                targetInst.instanceId(),
                startVoidReason,
                null
        ));

        // ② 第二步：分配新标识 C' 插入同槽位存活起点实例，将 COMPLETED 祖先切回 PROCESSING、紧邻父字段原地换绑并沿依赖传播预作废重置
        RegeneratedStartInstance newStart = instService.createRegeneratedStartInstanceOnConnection(
                conn,
                execRowId,
                targetInst.instanceId()
        );
        String newId = newStart.ident();

        for (InstanceSnapshot anc : ancestors) {
            if (anc.status() == InstanceStatus.COMPLETED) {
                instService.reopenCompletedInstanceToProcessingOnConnection(conn, execRowId, anc.instanceId());
            }
        }

        if (!ancestors.isEmpty()) {
            InstanceSnapshot p1 = ancestors.get(0);
            instService.rebindParentFieldToRegeneratedChildOnConnection(
                    conn,
                    execRowId,
                    p1.instanceId(),
                    targetInst.parentField(),
                    targetInst.itemSeq(),
                    newStart.rowId()
            );
        }
        ctx.invalidateInstancesCache();

        List<AncestorPreLevelRecord> preLevelRecordsByAnc = new ArrayList<>(ancestors.size());
        boolean childWholeRegenerated = true;
        Set<String> childAffectedFields = null;
        String originFidInParent = targetInst.parentField();

        for (int pIdx = 0; pIdx < ancestors.size(); pIdx++) {
            String pInstId = ancestors.get(pIdx).instanceId();
            InstanceSnapshot pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
            TypePlanEntry pTp = Objects.requireNonNull(ctx.planIndex().typePlan(pInst.type()));

            Map<String, String> levelRecords = new LinkedHashMap<>();
            if (pIdx == 0) {
                levelRecords.put(originFidInParent, "起点换绑");
            }
            Set<String> affectedFields = new LinkedHashSet<>();
            affectedFields.add(originFidInParent);

            List<String> pFieldOrder = pTp.fieldOrder();
            int originFoIdx = pFieldOrder.indexOf(originFidInParent);
            for (int fi = originFoIdx + 1; fi < pFieldOrder.size(); fi++) {
                String fAfter = pFieldOrder.get(fi);
                boolean isAffected = false;
                for (DependencyEdge dep : pTp.dependencies()) {
                    if (!fAfter.equals(dep.toField()) || !"字段".equals(dep.fromKind())) {
                        continue;
                    }
                    String ff = dep.fromField();
                    if (!affectedFields.contains(ff)) {
                        continue;
                    }
                    if (ff.equals(originFidInParent) && !childWholeRegenerated) {
                        List<String> fpSegs = dep.fromPath();
                        if (fpSegs.size() >= 2 && !childAffectedFields.contains(fpSegs.get(1))) {
                            continue;
                        }
                    }
                    isAffected = true;
                    break;
                }
                if (!isAffected) {
                    continue;
                }

                FieldStateSnapshot curRec = Objects.requireNonNull(UnitValueCodec.findFieldState(pInst, fAfter));
                boolean wasUntouchedPending = curRec.status() == FieldStatus.PENDING
                        && curRec.result() == null
                        && (curRec.items() == null || curRec.items().isEmpty());
                if (!wasUntouchedPending) {
                    List<Long> propVoided = instService.voidAndResetFieldForPropagationOnConnection(
                            conn,
                            execRowId,
                            pInstId,
                            fAfter,
                            propVoidReason,
                            newStart.rowId()
                    );
                    newlyVoidedRowIds.addAll(propVoided);
                    ctx.invalidateInstancesCache();
                    pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                }
                affectedFields.add(fAfter);
                levelRecords.put(fAfter, "依赖传播");
            }

            preLevelRecordsByAnc.add(new AncestorPreLevelRecord(
                    pInstId,
                    originFidInParent,
                    affectedFields,
                    levelRecords
            ));
            childWholeRegenerated = false;
            childAffectedFields = Set.copyOf(affectedFields);
            originFidInParent = pInst.parentField();
        }

        // ③ 第三步（在发起任何 AI 调用前先行统一回填 voided_by = C'，保障中途调用期 AI 失败部分提交时仍满足 G2）
        instService.backfillVoidedByAndListIdentsOrderedOnConnection(
                conn,
                execRowId,
                newlyVoidedRowIds,
                newStart.rowId()
        );
        ctx.invalidateInstancesCache();

        // 推进新建起点实例 C' 子树
        Map<String, BoundParam> targetBoundParams = Objects.requireNonNull(paramsByInst.get(targetInst.instanceId()));
        paramsByInst.put(newId, targetBoundParams);

        Map<String, ProblemSnapshot> injectMap = null;
        if (injectProbSnap != null && !injectFields.isEmpty()) {
            injectMap = new LinkedHashMap<>(injectFields.size());
            for (String fid : injectFields) {
                injectMap.put(fid, injectProbSnap);
            }
        }

        RegenStartTracking regenTracking = contradictionP1ForOutcome != null
                ? new RegenStartTracking(newId, contradictionP1ForOutcome)
                : null;

        advanceInstanceByMode(
                ctx,
                newId,
                targetBoundParams,
                childRecurseMode,
                modelInstance,
                promptVersion,
                provider,
                backend,
                injectMap,
                regenTracking
        );

        // 若本次由类型校验矛盾 p1 触发整实例重建，按 C' 类型校验终态收口 p1
        if (contradictionP1ForOutcome != null && !regenTracking.contradictionFailed) {
            InstanceSnapshot afterNewInst = Objects.requireNonNull(ctx.findComposite(newId));
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(afterNewInst.type());
            TypePlanEntry tPlan = Objects.requireNonNull(ctx.planIndex().typePlan(afterNewInst.type()));
            List<CheckDef> tcDefs = tDef.typeChecks();
            List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
            boolean anyDeferred = false;
            for (int i = 0; i < tcDefs.size(); i++) {
                if (!isTypeCheckReady(ctx, afterNewInst, tPlan, targetBoundParams, tcDefs.get(i), tcPlans.get(i))) {
                    anyDeferred = true;
                    break;
                }
            }
            String p1Id = contradictionP1ForOutcome.problemId();
            if (anyDeferred) {
                ctx.appendProblemStepOnConnection(
                        p1Id,
                        "重新生成实例",
                        "已触发本实例重新生成，新实例存在未完结字段暂缓类型校验复核"
                );
            } else {
                ctx.appendProblemStepOnConnection(p1Id, "重新生成实例", "自动重试通过");
                ctx.resolveProblemOnConnection(new ResolveProblemInput(
                        ctx.executionId(),
                        p1Id,
                        "自动解决",
                        null,
                        null,
                        null
                ));
            }
        }

        // 沿活跃祖先链 [P1, P2, ..., Root] 逐层向上复核与重跑受依赖传播字段
        List<RegeneratedFieldEntry> regeneratedFieldsOut = new ArrayList<>();

        for (int ancIdx = 0; ancIdx < preLevelRecordsByAnc.size(); ancIdx++) {
            AncestorPreLevelRecord ancRec = preLevelRecordsByAnc.get(ancIdx);
            String pInstId = ancRec.ancestorInstanceId();
            String ancOriginFid = ancRec.originFidInParent();
            Set<String> affectedFields = ancRec.affectedFields();
            Map<String, String> levelRecords = ancRec.levelRecords();

            InstanceSnapshot pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
            CompositeTypeDef pDef = ctx.requireCompositeTypeDef(pInst.type());
            TypePlanEntry pTp = Objects.requireNonNull(ctx.planIndex().typePlan(pInst.type()));
            Map<String, BoundParam> pBound = Objects.requireNonNull(paramsByInst.get(pInstId));
            String pPos = pInst.position();
            Map<String, FieldDef> pfDefMap = indexDeclaredFields(pDef);

            // 1. 复核 originFidInParent 上子实例落地完结后才判定的表达式与引用 {本字段.子字段} 的延后自然语言 field_checks
            FieldDef originFDef = Objects.requireNonNull(pfDefMap.get(ancOriginFid));
            FieldStateSnapshot originState = Objects.requireNonNull(UnitValueCodec.findFieldState(pInst, ancOriginFid));
            if (originState.status() == FieldStatus.CONFIRMED) {
                Set<String> preNlAts = new HashSet<>();
                List<CheckDef> originCDefs = originFDef.fieldChecks();
                List<CheckPlanEntry> originCPlans = pTp.fieldChecks(ancOriginFid);
                for (int i = 0; i < originCDefs.size(); i++) {
                    CheckDef cd = originCDefs.get(i);
                    CheckPlanEntry cp = originCPlans.get(i);
                    if ("自然语言".equals(cp.form())) {
                        List<BracePath> bps = UnitValueCodec.extractNlBracePaths(cd.content());
                        boolean usesSelfSubfield = false;
                        for (BracePath bp : bps) {
                            if (bp.segments().get(0).equals(ancOriginFid) && bp.segments().size() >= 2) {
                                usesSelfSubfield = true;
                                break;
                            }
                        }
                        if (!usesSelfSubfield) {
                            preNlAts.add(cp.at());
                        }
                    }
                }
                FieldChecksOutcome postOutcome = evaluatePostLandedFieldChecks(
                        ctx,
                        pInst,
                        pDef,
                        pTp,
                        pBound,
                        originFDef,
                        preNlAts,
                        null,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                if (!postOutcome.passed()) {
                    recordAndHandPostLandedCompositeCheckFailure(
                            ctx,
                            pPos + "/" + ancOriginFid,
                            postOutcome.failureInfo()
                    );
                }
            }

            // 2. 按 S4 顺序重跑本层已标记 "依赖传播" 的后序静态字段
            List<String> pFieldOrder = pTp.fieldOrder();
            int originFoIdx = pFieldOrder.indexOf(ancOriginFid);
            for (int fi = originFoIdx + 1; fi < pFieldOrder.size(); fi++) {
                String fAfter = pFieldOrder.get(fi);
                if (!"依赖传播".equals(levelRecords.get(fAfter))) {
                    continue;
                }
                FieldDef fDef = Objects.requireNonNull(pfDefMap.get(fAfter));
                FieldPlanEntry fPlan = Objects.requireNonNull(pTp.field(fAfter));
                String vk = fPlan.valueKind();
                if (!STATIC_LIST_VALUE_KINDS.contains(vk)) {
                    continue;
                }
                pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                if (!DependencyPredicates.areFieldDependenciesReady(ctx, pInst, pTp, fAfter, pBound)) {
                    continue;
                }

                if (fDef.quantity() != Quantity.LIST && ("内置值类型".equals(vk) || "引用".equals(vk))) {
                    runSingleValueOrRefCore(
                            ctx,
                            pInst,
                            pDef,
                            pTp,
                            pBound,
                            fDef,
                            fPlan,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            null,
                            true,
                            null
                    );
                } else if (fDef.quantity() != Quantity.LIST && "静态复合类型".equals(vk)) {
                    runCompositeFieldCore(
                            ctx,
                            pInst,
                            pDef,
                            pTp,
                            pBound,
                            fDef,
                            true,
                            childRecurseMode,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            null,
                            null
                    );
                } else {
                    runListFieldCore(
                            ctx,
                            pInst,
                            pDef,
                            pTp,
                            pBound,
                            fDef,
                            fPlan,
                            true,
                            childRecurseMode,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            null,
                            null
                    );
                }
            }

            // 3. 按 S4 复核本层未重跑的 CONFIRMED 兄弟字段中引用了 affectedFields 的 field_checks
            for (String sibF : pFieldOrder) {
                pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                FieldStateSnapshot sibState = Objects.requireNonNull(UnitValueCodec.findFieldState(pInst, sibF));
                if (levelRecords.containsKey(sibF) || sibState.status() != FieldStatus.CONFIRMED) {
                    continue;
                }
                FieldDef sibFDef = Objects.requireNonNull(pfDefMap.get(sibF));
                List<CheckDef> sibCDefs = sibFDef.fieldChecks();
                List<CheckPlanEntry> sibCPlans = pTp.fieldChecks(sibF);
                Set<String> targetAts = new HashSet<>();
                for (int i = 0; i < sibCDefs.size(); i++) {
                    if (fieldCheckReferencesAny(sibCDefs.get(i), sibCPlans.get(i), affectedFields)) {
                        targetAts.add(sibCPlans.get(i).at());
                    }
                }
                if (targetAts.isEmpty()) {
                    continue;
                }

                FieldChecksOutcome fcOutcome = evaluatePostLandedFieldChecks(
                        ctx,
                        pInst,
                        pDef,
                        pTp,
                        pBound,
                        sibFDef,
                        Set.of(),
                        targetAts,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                if (!fcOutcome.passed()) {
                    CheckFailureInfo fcFail = fcOutcome.failureInfo();
                    String sibPos = pPos + "/" + sibF;
                    ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                            ctx.executionId(),
                            ProblemKind.UNCLEAR.label(),
                            sibPos,
                            null,
                            fcFail.foundAt(),
                            fcFail.judgment(),
                            null
                    ));
                    String stepMsg = fcFail.noRetryRelTime()
                            ? "相对时间先后无法确定，不自动重试，直接请用户确认"
                            : "上层复核字段校验未通过，转交用户引导";
                    handProblemDirectlyToUser(ctx, prob.problemId(), stepMsg, List.of(sibPos));
                    int prevAffectedSize = affectedFields.size();
                    affectedFields.add(sibF);

                    // 若有依赖 sibF 的已落地后序字段，按 S4 传递作废其旧子节点并重置回待处理
                    int sibFoIdx = pFieldOrder.indexOf(sibF);
                    Set<String> sibCascade = new HashSet<>();
                    sibCascade.add(sibF);
                    pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                    for (int dfi = sibFoIdx + 1; dfi < pFieldOrder.size(); dfi++) {
                        String depF = pFieldOrder.get(dfi);
                        boolean dependsOnCascade = false;
                        for (DependencyEdge d : pTp.dependencies()) {
                            if (depF.equals(d.toField())
                                    && "字段".equals(d.fromKind())
                                    && sibCascade.contains(d.fromField())) {
                                dependsOnCascade = true;
                                break;
                            }
                        }
                        if (!dependsOnCascade) {
                            continue;
                        }
                        sibCascade.add(depF);
                        FieldStateSnapshot dRec = Objects.requireNonNull(UnitValueCodec.findFieldState(pInst, depF));
                        boolean touched = dRec.status() != FieldStatus.PENDING
                                || dRec.result() != null
                                || (dRec.items() != null && !dRec.items().isEmpty());
                        if (touched) {
                            List<Long> cascadedVoided = instService.voidAndResetFieldForPropagationOnConnection(
                                    conn,
                                    execRowId,
                                    pInstId,
                                    depF,
                                    propVoidReason,
                                    newStart.rowId()
                            );
                            newlyVoidedRowIds.addAll(cascadedVoided);
                            ctx.invalidateInstancesCache();
                            pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                            affectedFields.add(depF);
                            levelRecords.put(depF, "依赖传播");
                        }
                    }

                    // 当本层 affectedFields 因兄弟字段校验失败而新增字段时，当场沿更高层祖先增量传播并预作废下游节点（保障 G2）
                    if (affectedFields.size() > prevAffectedSize && ancIdx + 1 < preLevelRecordsByAnc.size()) {
                        propagateIncrementalAffectedToUpperAncestors(
                                ctx,
                                preLevelRecordsByAnc,
                                ancIdx + 1,
                                Set.copyOf(affectedFields),
                                propVoidReason,
                                newStart.rowId(),
                                newlyVoidedRowIds
                        );
                    }
                }
            }

            // 4. 按 1..k 复核本层引用了 affectedFields 且满足判定时机与完结就绪的 type_checks
            List<CheckDef> pTcDefs = pDef.typeChecks();
            List<CheckPlanEntry> pTcPlans = pTp.typeChecks();
            for (int i = 0; i < pTcDefs.size(); i++) {
                CheckDef tcd = pTcDefs.get(i);
                CheckPlanEntry tcp = pTcPlans.get(i);
                if (!typeCheckReferencesAny(tcd, tcp, affectedFields)) {
                    continue;
                }
                pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
                if (!isTypeCheckReady(ctx, pInst, pTp, pBound, tcd, tcp)) {
                    continue;
                }
                SingleTypeCheckEvalOutcome tcRes = evaluateSingleReadyTypeCheck(
                        ctx,
                        pInst,
                        pDef,
                        pTp,
                        pBound,
                        tcd,
                        tcp,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                if (!tcRes.passed()) {
                    ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                            ctx.executionId(),
                            tcRes.problemKind().label(),
                            pPos,
                            null,
                            tcRes.foundAt(),
                            tcRes.judgment(),
                            null
                    ));
                    List<String> invFids = tcRes.invFields().isEmpty() ? pFieldOrder : tcRes.invFields();
                    List<String> invPos = toFieldInstancePositions(pPos, invFids);
                    String stepMsg = tcRes.problemKind() == ProblemKind.UNCLEAR
                            ? "相对时间先后无法确定，不自动重试，直接请用户确认"
                            : "上层复核类型校验出现矛盾，不自动扩大重建范围，转交用户引导";
                    handProblemDirectlyToUser(ctx, prob.problemId(), stepMsg, invPos);
                    break;
                }
            }

            // 5. 按本层 S4 field_order 收集 regenerated_fields
            pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
            for (String fidK : pFieldOrder) {
                String recReason = levelRecords.get(fidK);
                if (recReason != null) {
                    FieldStateSnapshot finalFieldSnap =
                            Objects.requireNonNull(UnitValueCodec.findFieldState(pInst, fidK));
                    regeneratedFieldsOut.add(new RegeneratedFieldEntry(
                            pInstId,
                            fidK,
                            pPos + "/" + fidK,
                            recReason,
                            finalFieldSnap.status().label()
                    ));
                }
            }
        }

        // 按 run_instance.id ASC 汇总全部新置作废节点标识并确保 voided_by = C'
        List<String> voidedIds = instService.backfillVoidedByAndListIdentsOrderedOnConnection(
                conn,
                execRowId,
                newlyVoidedRowIds,
                newStart.rowId()
        );
        ctx.invalidateInstancesCache();

        return new RegenerateCoreOutcome(newId, voidedIds, List.copyOf(regeneratedFieldsOut));
    }

    private void propagateIncrementalAffectedToUpperAncestors(
            ExecutionScheduleContext ctx,
            List<AncestorPreLevelRecord> preLevelRecordsByAnc,
            int startUpperIdx,
            Set<String> initialChildAffected,
            String propVoidReason,
            long newStartRowId,
            List<Long> newlyVoidedRowIds
    ) throws SQLException {
        Connection conn = ctx.connection();
        long execRowId = ctx.executionRowId();
        Set<String> latestChildAffected = initialChildAffected;

        for (int upperIdx = startUpperIdx; upperIdx < preLevelRecordsByAnc.size(); upperIdx++) {
            AncestorPreLevelRecord upperRec = preLevelRecordsByAnc.get(upperIdx);
            String upperInstId = upperRec.ancestorInstanceId();
            String upperOriginFid = upperRec.originFidInParent();
            Set<String> upperAffected = upperRec.affectedFields();
            Map<String, String> upperLevelRecords = upperRec.levelRecords();

            InstanceSnapshot upperInst = Objects.requireNonNull(ctx.findComposite(upperInstId));
            TypePlanEntry upperTp = Objects.requireNonNull(ctx.planIndex().typePlan(upperInst.type()));

            int prevSize = upperAffected.size();
            List<String> upperFieldOrder = upperTp.fieldOrder();
            int upperOriginFoIdx = upperFieldOrder.indexOf(upperOriginFid);
            for (int ufi = upperOriginFoIdx + 1; ufi < upperFieldOrder.size(); ufi++) {
                String uAfter = upperFieldOrder.get(ufi);
                if (upperAffected.contains(uAfter)) {
                    continue;
                }
                boolean isAffected = false;
                for (DependencyEdge dep : upperTp.dependencies()) {
                    if (!uAfter.equals(dep.toField()) || !"字段".equals(dep.fromKind())) {
                        continue;
                    }
                    String ff = dep.fromField();
                    if (!upperAffected.contains(ff)) {
                        continue;
                    }
                    if (ff.equals(upperOriginFid)) {
                        List<String> fpSegs = dep.fromPath();
                        if (fpSegs.size() >= 2 && !latestChildAffected.contains(fpSegs.get(1))) {
                            continue;
                        }
                    }
                    isAffected = true;
                    break;
                }
                if (!isAffected) {
                    continue;
                }

                FieldStateSnapshot curRec = Objects.requireNonNull(UnitValueCodec.findFieldState(upperInst, uAfter));
                boolean wasUntouchedPending = curRec.status() == FieldStatus.PENDING
                        && curRec.result() == null
                        && (curRec.items() == null || curRec.items().isEmpty());
                if (!wasUntouchedPending) {
                    List<Long> propVoided = instService.voidAndResetFieldForPropagationOnConnection(
                            conn,
                            execRowId,
                            upperInstId,
                            uAfter,
                            propVoidReason,
                            newStartRowId
                    );
                    newlyVoidedRowIds.addAll(propVoided);
                    ctx.invalidateInstancesCache();
                    upperInst = Objects.requireNonNull(ctx.findComposite(upperInstId));
                }
                upperAffected.add(uAfter);
                upperLevelRecords.put(uAfter, "依赖传播");
            }

            if (upperAffected.size() == prevSize) {
                break;
            }
            latestChildAffected = Set.copyOf(upperAffected);
        }
    }

    private void runReadyExprTypeChecks56(
            ExecutionScheduleContext ctx,
            String instId,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            Set<Integer> executedTcs,
            boolean emptyOnly,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            RegenStartTracking regenTracking
    ) throws SQLException {
        List<CheckDef> tcDefs = typeDef.typeChecks();
        List<CheckPlanEntry> tcPlans = typePlan.typeChecks();
        for (int idx1 = 1; idx1 <= tcDefs.size(); idx1++) {
            CheckDef tcd = tcDefs.get(idx1 - 1);
            CheckPlanEntry tcp = tcPlans.get(idx1 - 1);
            if (executedTcs.contains(idx1) || !"表达式".equals(tcp.form())) {
                continue;
            }
            if (emptyOnly && !tcp.usedFields().isEmpty()) {
                continue;
            }
            InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instId));
            if (!isTypeCheckReady(ctx, curInst, typePlan, boundParams, tcd, tcp)) {
                continue;
            }
            executedTcs.add(idx1);
            SingleTypeCheckEvalOutcome tcRes = evaluateSingleReadyTypeCheck(
                    ctx,
                    curInst,
                    typeDef,
                    typePlan,
                    boundParams,
                    tcd,
                    tcp,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (tcRes.passed()) {
                continue;
            }
            handleTypeCheckFailureOn56Instance(
                    ctx,
                    instId,
                    typeDef,
                    typePlan,
                    boundParams,
                    idx1,
                    tcRes,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend,
                    regenTracking
            );
            return;
        }
    }

    private void runRemainingTypeChecks56(
            ExecutionScheduleContext ctx,
            String instId,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            Set<Integer> executedTcs,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            RegenStartTracking regenTracking
    ) throws SQLException {
        List<CheckDef> tcDefs = typeDef.typeChecks();
        List<CheckPlanEntry> tcPlans = typePlan.typeChecks();
        for (int idx1 = 1; idx1 <= tcDefs.size(); idx1++) {
            CheckDef tcd = tcDefs.get(idx1 - 1);
            CheckPlanEntry tcp = tcPlans.get(idx1 - 1);
            if (executedTcs.contains(idx1)) {
                continue;
            }
            InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instId));
            if (!isTypeCheckReady(ctx, curInst, typePlan, boundParams, tcd, tcp)) {
                continue;
            }
            executedTcs.add(idx1);
            SingleTypeCheckEvalOutcome tcRes = evaluateSingleReadyTypeCheck(
                    ctx,
                    curInst,
                    typeDef,
                    typePlan,
                    boundParams,
                    tcd,
                    tcp,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            if (tcRes.passed()) {
                continue;
            }
            handleTypeCheckFailureOn56Instance(
                    ctx,
                    instId,
                    typeDef,
                    typePlan,
                    boundParams,
                    idx1,
                    tcRes,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend,
                    regenTracking
            );
            return;
        }
    }

    private void handleTypeCheckFailureOn56Instance(
            ExecutionScheduleContext ctx,
            String instId,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            int idx1,
            SingleTypeCheckEvalOutcome tcRes,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            RegenStartTracking regenTracking
    ) throws SQLException {
        InstanceSnapshot curInst = Objects.requireNonNull(ctx.findComposite(instId));
        String instPos = curInst.position();
        ProblemSnapshot causeP1 = regenTracking != null ? regenTracking.causeP1For(instId) : null;
        if (causeP1 != null) {
            ProblemSnapshot p2 = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    tcRes.problemKind().label(),
                    instPos,
                    null,
                    tcRes.foundAt(),
                    tcRes.judgment(),
                    causeP1.problemId()
            ));
            List<String> inv2 = tcRes.invFields().isEmpty() ? typePlan.fieldOrder() : tcRes.invFields();
            List<String> inv2Pos = toFieldInstancePositions(instPos, inv2);
            finalizeRetryFailureChain(ctx, causeP1.problemId(), "重新生成实例", p2, inv2Pos);
            regenTracking.contradictionFailed = true;
            return;
        }

        ProblemSnapshot p1 = ctx.recordProblemOnConnection(new RecordProblemInput(
                ctx.executionId(),
                tcRes.problemKind().label(),
                instPos,
                null,
                tcRes.foundAt(),
                tcRes.judgment(),
                null
        ));
        if (tcRes.problemKind() == ProblemKind.UNCLEAR) {
            List<String> targets = tcRes.invFields().isEmpty() ? typePlan.fieldOrder() : tcRes.invFields();
            List<String> invPos = toFieldInstancePositions(instPos, targets);
            handProblemDirectlyToUser(
                    ctx,
                    p1.problemId(),
                    "相对时间先后无法确定，不自动重试，直接请用户确认",
                    invPos
            );
            return;
        }
        if (tcRes.invFields().isEmpty()) {
            List<String> allPos = toFieldInstancePositions(instPos, typePlan.fieldOrder());
            handProblemDirectlyToUser(
                    ctx,
                    p1.problemId(),
                    "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                    allPos
            );
            return;
        }
        if (canLocallyReextractUnusedFields(curInst, typePlan, tcRes.invFields())) {
            executeLocalReextractForContradiction(
                    ctx,
                    instId,
                    typeDef,
                    typePlan,
                    boundParams,
                    p1,
                    tcRes.invFields(),
                    idx1,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            return;
        }
        List<String> invPos = toFieldInstancePositions(instPos, tcRes.invFields());
        handProblemDirectlyToUser(
                ctx,
                p1.problemId(),
                "涉及字段已被使用或非单值字段，当前单元转交用户处理",
                invPos
        );
    }

    static List<String> tryLookupContradictionInvolvedFields(
            Connection conn,
            long executionRowId,
            String targetPos,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            ProblemSnapshot probSnap
    ) throws SQLException {
        try {
            return lookupContradictionInvolvedFieldsFromProblem(
                    conn,
                    executionRowId,
                    targetPos,
                    typeDef,
                    typePlan,
                    probSnap
            ).involvedFields();
        } catch (UnitException | StateRejectedException ignored) {
            return null;
        }
    }

    static List<String> tryLookupOmissionInvolvedFields(
            Connection conn,
            long executionRowId,
            String targetPos,
            TypePlanEntry typePlan
    ) throws SQLException {
        try {
            return lookupOmissionInvolvedFieldsFromLogs(conn, executionRowId, targetPos, typePlan);
        } catch (StateRejectedException ignored) {
            return null;
        }
    }

    private static ContradictionLookup lookupContradictionInvolvedFieldsFromProblem(
            Connection conn,
            long executionRowId,
            String targetPos,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            ProblemSnapshot probSnap
    ) throws SQLException {
        ProblemSnapshot.FoundAtSnapshot fa = probSnap.foundAt();
        ProblemSnapshot.JudgmentSnapshot jg = probSnap.judgment();
        if (fa.kind() != ProblemFoundAtKind.CHECK) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "矛盾问题 found_at.kind 必须为 '校验'"
            );
        }
        List<CheckDef> tcDefs = typeDef.typeChecks();
        List<CheckPlanEntry> tcPlans = typePlan.typeChecks();
        if (tcDefs.size() != tcPlans.size()) {
            throw new StateRejectedException(
                    "执行计划类型校验条数 (" + tcPlans.size() + ") 与类型定义 (" + tcDefs.size() + ") 不一致"
            );
        }
        int matchedIdx0 = -1;
        for (int i = 0; i < tcPlans.size(); i++) {
            if (Objects.equals(tcPlans.get(i).at(), fa.position())) {
                matchedIdx0 = i;
                break;
            }
        }
        if (matchedIdx0 < 0) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "矛盾问题 found_at.position 未命中目标类型的类型校验位置: " + fa.position()
            );
        }
        CheckDef cDef = tcDefs.get(matchedIdx0);
        CheckPlanEntry cPlan = tcPlans.get(matchedIdx0);
        int tcIdx1Based = matchedIdx0 + 1;

        if ("表达式".equals(cPlan.form())) {
            if (jg.kind() != ProblemJudgmentKind.SYSTEM_EXPR || !Objects.equals(cDef.content(), jg.expression())) {
                throw UnitException.precheck(
                        UnitErrorCode.FORMAT_VALUE_INVALID,
                        "表达式类型校验矛盾问题的 judgment 必须为相同表达式的 '系统计算'"
                );
            }
            return new ContradictionLookup(cPlan.usedFields(), tcIdx1Based);
        }

        if (jg.kind() != ProblemJudgmentKind.AI_OR_MECHANICAL) {
            throw UnitException.precheck(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    "自然语言类型校验矛盾问题的 judgment.kind 必须为 '判断'"
            );
        }

        String sql = """
                SELECT prompt, reply
                FROM ai_call_log
                WHERE execution_id = ?
                  AND instance_position = ?
                  AND call_kind = ?
                  AND status = 'SUCCESS'
                  AND reply IS NOT NULL
                ORDER BY id DESC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, executionRowId);
            ps.setString(2, targetPos);
            ps.setString(3, AiCallKind.TYPE_CHECK_NL.label());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String promptTxt = rs.getString(1);
                    String replyTxt = rs.getString(2);
                    if (promptTxt == null || replyTxt == null) {
                        continue;
                    }
                    int nlIdx = promptTxt.indexOf('\n');
                    if (nlIdx < 0) {
                        continue;
                    }
                    JsonNode pObj;
                    JsonNode rObj;
                    try {
                        pObj = StrictJsonParser.parse(promptTxt.substring(nlIdx + 1), AiErrorCode.AI_OUTPUT_INVALID);
                        rObj = StrictJsonParser.parse(replyTxt, AiErrorCode.AI_OUTPUT_INVALID);
                    } catch (AiException ignored) {
                        continue;
                    }
                    if (pObj != null
                            && pObj.isObject()
                            && rObj != null
                            && rObj.isObject()
                            && pObj.has("check_text")
                            && pObj.get("check_text").isTextual()
                            && cDef.content().equals(pObj.get("check_text").textValue())
                            && rObj.has("conclusion")
                            && rObj.get("conclusion").isTextual()
                            && "否".equals(rObj.get("conclusion").textValue())) {
                        Set<String> rawInv = new HashSet<>();
                        JsonNode invArr = rObj.get("involved_fields");
                        if (invArr != null && invArr.isArray()) {
                            for (JsonNode fNode : invArr) {
                                if (fNode != null && fNode.isTextual()) {
                                    rawInv.add(fNode.textValue());
                                }
                            }
                        }
                        List<String> orderedInv = new ArrayList<>(rawInv.size());
                        for (String fid : typePlan.fieldOrder()) {
                            if (rawInv.contains(fid)) {
                                orderedInv.add(fid);
                            }
                        }
                        return new ContradictionLookup(List.copyOf(orderedInv), tcIdx1Based);
                    }
                }
            }
        }

        throw new StateRejectedException(
                "预置 state 缺少与自然语言类型校验矛盾问题 " + probSnap.problemId()
                        + " (" + targetPos + ", " + cPlan.at() + ") 匹配的 ai_call_logs 记录"
        );
    }

    private static List<String> lookupOmissionInvolvedFieldsFromLogs(
            Connection conn,
            long executionRowId,
            String targetPos,
            TypePlanEntry typePlan
    ) throws SQLException {
        String sql = """
                SELECT reply
                FROM ai_call_log
                WHERE execution_id = ?
                  AND instance_position = ?
                  AND call_kind = ?
                  AND status = 'SUCCESS'
                  AND reply IS NOT NULL
                ORDER BY id DESC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, executionRowId);
            ps.setString(2, targetPos);
            ps.setString(3, AiCallKind.VERIFY_RECONSTRUCTION.label());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String replyTxt = rs.getString(1);
                    if (replyTxt == null) {
                        continue;
                    }
                    JsonNode rObj;
                    try {
                        rObj = StrictJsonParser.parse(replyTxt, AiErrorCode.AI_OUTPUT_INVALID);
                    } catch (AiException ignored) {
                        continue;
                    }
                    if (rObj == null || !rObj.isObject()) {
                        continue;
                    }
                    JsonNode omi = rObj.get("omitted");
                    if (omi != null && omi.isArray() && !omi.isEmpty()) {
                        Set<String> rawFids = new HashSet<>();
                        for (JsonNode o : omi) {
                            if (o != null && o.isObject() && o.has("field") && o.get("field").isTextual()) {
                                rawFids.add(o.get("field").textValue());
                            }
                        }
                        List<String> ordered = new ArrayList<>(rawFids.size());
                        for (String fid : typePlan.fieldOrder()) {
                            if (rawFids.contains(fid)) {
                                ordered.add(fid);
                            }
                        }
                        return List.copyOf(ordered);
                    }
                }
            }
        }

        throw new StateRejectedException(
                "预置 state 缺少与实例级遗漏问题 (" + targetPos + ") 匹配的非空 omitted 还原检查 ai_call_logs 记录"
        );
    }

    private static RegenerateResult buildRegenerateResponse(
            ExecutionScheduleContext ctx,
            long maxCallLogIdBefore,
            boolean regenerated,
            String newTargetInstanceId,
            List<String> voidedIds,
            List<RegeneratedFieldEntry> regeneratedFields
    ) throws SQLException {
        int cacheHitCount = countCacheHitSuccessLogsAfterIdOnConnection(
                ctx.connection(),
                ctx.executionRowId(),
                maxCallLogIdBefore
        );
        ctx.invalidateInstancesCache();
        ctx.invalidateProblemsCache();
        List<InstanceSnapshot> instancesOut = ctx.queryAllCompositesOrdered();
        List<ProblemSnapshot> problemsOut = ctx.queryProblems();
        return new RegenerateResult(
                regenerated,
                newTargetInstanceId,
                voidedIds,
                regeneratedFields,
                cacheHitCount,
                instancesOut,
                problemsOut
        );
    }

    private static long queryMaxAiCallLogIdOnConnection(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COALESCE(MAX(id), 0) FROM ai_call_log");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static int countCacheHitSuccessLogsAfterIdOnConnection(
            Connection conn,
            long executionRowId,
            long maxIdBefore
    ) throws SQLException {
        String sql = """
                SELECT COUNT(*)
                FROM ai_call_log
                WHERE id > ?
                  AND execution_id = ?
                  AND cache_hit = 1
                  AND status = 'SUCCESS'
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, maxIdBefore);
            ps.setLong(2, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public static List<String> toFieldInstancePositions(String instPos, List<String> fieldIdents) {
        List<String> out = new ArrayList<>(fieldIdents.size());
        for (String fid : fieldIdents) {
            out.add(instPos + "/" + fid);
        }
        return out;
    }

    private static List<RefCandidate> getRefTargetCandidates(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            FieldDef fieldDef,
            Map<String, BoundParam> boundParams
    ) {
        RefTarget rt = Objects.requireNonNull(fieldDef.refTarget(), "refTarget");
        List<String> itemIds;
        if (rt.param()) {
            BoundParam bp = Objects.requireNonNull(
                    boundParams.get(rt.identifier().value()),
                    "未找到按引用列表参数绑定: $" + rt.identifier().value()
            );
            itemIds = bp.itemIds();
        } else {
            FieldStateSnapshot targetFieldState = Objects.requireNonNull(
                    UnitValueCodec.findFieldState(inst, rt.identifier().value()),
                    "未找到被引用前序列表字段状态: " + rt.identifier().value()
            );
            List<String> ids = new ArrayList<>(targetFieldState.items().size());
            for (ExtractionResultSnapshot it : targetFieldState.items()) {
                ids.add(it.itemId());
            }
            itemIds = ids;
        }
        List<RefCandidate> out = new ArrayList<>(itemIds.size());
        for (String iid : itemIds) {
            out.add(new RefCandidate(iid, UnitValueCodec.encodeRefTargetTopValue(ctx, iid)));
        }
        return List.copyOf(out);
    }

    private static ArrayNode buildRefSelectOptions(List<RefCandidate> refCandidates) {
        ArrayNode arr = NF.arrayNode(refCandidates.size());
        for (int i = 0; i < refCandidates.size(); i++) {
            ObjectNode opt = NF.objectNode();
            opt.put("key", Integer.toString(i + 1));
            opt.put("label", refCandidates.get(i).label());
            arr.add(opt);
        }
        return arr;
    }

    private static ObjectNode buildListElementTypeMeta(
            ExecutionScheduleContext ctx,
            CompositeTypeDef typeDef,
            FieldDef fieldDef,
            FieldPlanEntry fieldPlan
    ) {
        String vk = fieldPlan.valueKind();
        String elemType = ("内置值类型".equals(vk) || "静态复合类型".equals(vk))
                ? fieldDef.type().format()
                : UnitValueCodec.resolveRefUltimateElemType(typeDef, fieldDef);

        if (InstRuntimeService.SIX_VALUE_BUILTINS.contains(elemType)) {
            for (ValueTypeEntry vt : BuiltinTypes.packageDef().valueTypes()) {
                if (elemType.equals(vt.identifier().format())) {
                    ObjectNode out = NF.objectNode();
                    out.put("name", vt.name());
                    if (vt.description() != null) {
                        out.put("description", vt.description());
                    }
                    return out;
                }
            }
            throw new IllegalStateException("内置类型包中未找到内置值类型: " + elemType);
        }

        CompositeTypeDef compDef = ctx.requireCompositeTypeDef(elemType);
        ObjectNode out = NF.objectNode();
        out.put("name", compDef.name());
        if (compDef.description() != null) {
            out.put("description", compDef.description());
        }
        out.put("sentence", compDef.sentence());
        return out;
    }

    public static boolean fieldCheckReferencesAny(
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

    public static boolean typeCheckReferencesAny(
            CheckDef tcDef,
            CheckPlanEntry tcPlan,
            Set<String> targetFieldIdents
    ) {
        if ("表达式".equals(tcPlan.form())) {
            for (String ufid : tcPlan.usedFields()) {
                if (targetFieldIdents.contains(ufid)) {
                    return true;
                }
            }
            return false;
        }
        List<BracePath> bracePaths = UnitValueCodec.extractNlBracePaths(tcDef.content());
        if (bracePaths.isEmpty()) {
            return !targetFieldIdents.isEmpty();
        }
        for (BracePath bp : bracePaths) {
            String head = bp.segments().get(0);
            if (!head.startsWith("$") && targetFieldIdents.contains(head)) {
                return true;
            }
        }
        return false;
    }

    public static boolean areExternalExprRefsReady(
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

    public static boolean areExternalNlBraceRefsReady(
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

    private LocateSourceAiOutcome invokeLocateSourceAi(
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
        List<String> locatedPositions = new ArrayList<>();
        AiOutputPostValidator postValidator = canonOut -> {
            locatedPositions.clear();
            if (canonOut.get("found").booleanValue()) {
                if (canonOut.has("quote")) {
                    locatedPositions.add(locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            scopePositions,
                            canonOut.get("quote").textValue()
                    ));
                } else {
                    JsonNode quotesArr = canonOut.get("quotes");
                    List<String> ps = new ArrayList<>(quotesArr.size());
                    for (JsonNode qNode : quotesArr) {
                        ps.add(locateUniqueQuoteOrThrowAiInvalid(
                                ctx,
                                scopePositions,
                                qNode.textValue()
                        ));
                    }
                    if (ps.size() != new HashSet<>(ps).size()) {
                        throw new AiException(
                                AiErrorCode.AI_OUTPUT_INVALID,
                                "定位出处多段 quotes 定位到重复的素材区间: " + ps
                        );
                    }
                    locatedPositions.addAll(ps);
                }
            }
        };
        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.LOCATE_SOURCE.label(),
                logInstancePosition,
                rawInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        return new LocateSourceAiOutcome(callResult.output(), List.copyOf(locatedPositions));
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

    private NlCheckAiOutcome invokeTypeCheckNlAi(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            ObjectNode rawInput,
            List<String> scopePositions,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        String logInstancePosition = requireValidLogInstanceLevelPosition(inst);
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
                AiCallKind.TYPE_CHECK_NL.label(),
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

    private ListItemsAiOutcome invokeListItemsAi(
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
        List<List<String>> itemPositionLists = new ArrayList<>();
        AiOutputPostValidator postValidator = canonOut -> {
            itemPositionLists.clear();
            JsonNode itemsArr = canonOut.get("items");
            if (itemsArr != null && itemsArr.isArray()) {
                for (JsonNode itemNode : itemsArr) {
                    if (itemNode.has("quote")) {
                        itemPositionLists.add(List.of(locateUniqueQuoteOrThrowAiInvalid(
                                ctx,
                                scopePositions,
                                itemNode.get("quote").textValue()
                        )));
                    } else {
                        JsonNode quotesArr = itemNode.get("quotes");
                        List<String> ps = new ArrayList<>(quotesArr.size());
                        for (JsonNode qNode : quotesArr) {
                            ps.add(locateUniqueQuoteOrThrowAiInvalid(
                                    ctx,
                                    scopePositions,
                                    qNode.textValue()
                            ));
                        }
                        if (ps.size() != new HashSet<>(ps).size()) {
                            throw new AiException(
                                    AiErrorCode.AI_OUTPUT_INVALID,
                                    "列项同一列表项多段 quotes 定位到重复的素材区间: " + ps
                            );
                        }
                        itemPositionLists.add(List.copyOf(ps));
                    }
                }
            }
        };
        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.LIST_ITEMS.label(),
                logInstancePosition,
                rawInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        return new ListItemsAiOutcome(callResult.output(), List.copyOf(itemPositionLists));
    }

    private VerifyCompletenessAiOutcome invokeVerifyCompletenessAi(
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
            JsonNode missingArr = canonOut.get("missing_items");
            if (missingArr != null && missingArr.isArray()) {
                for (JsonNode mItem : missingArr) {
                    evidencePositions.add(locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            scopePositions,
                            mItem.get("quote").textValue()
                    ));
                }
            }
            JsonNode explicitMoreNode = canonOut.get("explicit_more_quote");
            if (explicitMoreNode != null && explicitMoreNode.isTextual()) {
                evidencePositions.add(locateUniqueQuoteOrThrowAiInvalid(
                        ctx,
                        scopePositions,
                        explicitMoreNode.textValue()
                ));
            }
        };
        AiCallResult callResult = invokeAiOnConnection(
                ctx,
                AiCallKind.VERIFY_LIST_COMPLETENESS.label(),
                logInstancePosition,
                rawInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        return new VerifyCompletenessAiOutcome(callResult.output(), List.copyOf(evidencePositions));
    }

    AiCallResult invokeAiOnConnection(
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

    String locateUniqueQuoteOrThrowAiInvalid(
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

    static String requireValidLogInstanceLevelPosition(InstanceSnapshot inst) {
        String logInstancePosition = inst.position();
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

    public static void handProblemDirectlyToUser(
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

    public static void finalizeRetryFailureChain(
            ExecutionScheduleContext ctx,
            String p1Id,
            String retryAction,
            ProblemSnapshot p2Snap,
            List<String> involvedFields
    ) {
        String p2Id = p2Snap.problemId();
        ctx.appendProblemStepOnConnection(p1Id, retryAction, "自动重试未解决，引出问题 " + p2Id);
        if (p2Snap.kind() == ProblemKind.DUPLICATE) {
            ctx.appendProblemStepOnConnection(p2Id, "交给设计", "自动重新列项1次后仍存在重复，转交设计处理");
            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                    ctx.executionId(),
                    p2Id,
                    "交给设计",
                    involvedFields,
                    null,
                    null
            ));
        } else {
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
    }

    private static ArrayNode toTextArrayNode(List<String> items) {
        ArrayNode arr = NF.arrayNode(items.size());
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    public static FieldDef findDeclaredField(CompositeTypeDef typeDef, String fieldIdent) {
        for (FieldDef f : typeDef.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    public static Map<String, FieldDef> indexDeclaredFields(CompositeTypeDef typeDef) {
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
