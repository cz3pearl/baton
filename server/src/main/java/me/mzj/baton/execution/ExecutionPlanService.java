package me.mzj.baton.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.ai.AiConfigManagementService;
import me.mzj.baton.ai.AiConfigManagementService.AvailabilityStatus;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.AiService;
import me.mzj.baton.ai.RealModelInvocationBackend;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.ProcessCliExecutor;
import me.mzj.baton.ai.http.HttpJsonSupport;
import me.mzj.baton.ai.model.ModelInstanceEntity;
import me.mzj.baton.ai.model.ProviderConfigEntity;
import me.mzj.baton.ai.repository.AiCallLogRepository;
import me.mzj.baton.ai.repository.ModelInstanceRepository;
import me.mzj.baton.ai.repository.ProviderConfigRepository;
import me.mzj.baton.execution.ExecutionPlanJsonFormatter.RenderedCompositeInstance;
import me.mzj.baton.execution.ExecutionPlanRequestParser.AnswerRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.ConfirmMissingTempRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.ExpectedCurrent;
import me.mzj.baton.execution.ExecutionPlanRequestParser.GuideQuestionRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.MarkMissingTempRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.PrepareRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.PreviewRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.ResumeRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.StartRequest;
import me.mzj.baton.execution.ExecutionPlanRequestParser.VoidRequest;
import me.mzj.baton.lang.ai.AiModelRoutingConfig;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.AiRuntimeService.ExecutionAiCallLogSnapshot;
import me.mzj.baton.lang.ai.AiRuntimeService.ResolvedModelProvider;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.InstanceRenderContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.PlanSnapshotIndex;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.run.RunRuntimeService;
import me.mzj.baton.lang.run.RunRuntimeService.Stage5LockedGuard;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.src.SrcRuntimeService.ExecutionMaterialDocSnapshot;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.RunAnnotationRepository;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.security.ApiKeyCryptoService;
import me.mzj.baton.typelibrary.TypeLibraryLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.net.http.HttpClient;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 链接、执行计划与阶段 5 执行运行态业务服务（计划 3.4 & 5.9，单实例部署，见 {@code docs/design/execution-plan-api.md}）：
 * <ul>
 *   <li>与 {@code TypeLibraryService} 共用同一把公平锁单例 {@link TypeLibraryLock} 全程串行；</li>
 *   <li>锁外完成严格 UTF-8/JSON、未知键（拦截 {@code state}/{@code step_script}/{@code fake_ai}/{@code prompt_version}）、
 *       确认依据子对象与查询参数词法校验，非法输入不占用全局锁；</li>
 *   <li>启动执行（{@link #start}）与继续执行（{@link #resume}）在 {@link TypeLibraryLock} 内单连接调用
 *       {@link RunRuntimeService#executeStartStage5WithGuard} / {@link RunRuntimeService#executeResumeStage5WithGuard}，
 *       严格固定锁序 {@code TypeLibraryLock -> 单条写连接 run_execution 主键 FOR UPDATE -> sharedCrossExecutionLedgerLock}，
 *       消除双连接自死锁；</li>
 *   <li>运行态只读查询（{@link #getExecutionRuntime}）在 {@link TypeLibraryLock} + {@link JdbcTransactions#readConsistentSnapshot}
 *       同一连接内聚合读取素材、复合实例树与单源按值渲染句子、问题记录、未归属片段及 AI 调用记录（不重算 {@code run_plan}，严守 V9）。</li>
 * </ul>
 */
@Service
public class ExecutionPlanService {

    public static final String STANDALONE_RAW_KEY_MATERIAL = "baton-standalone-execution-plan-service-key";

    private static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final Set<String> STAGE5_SUPPORTED_VALUE_KINDS = Set.of(
            "内置值类型",
            "静态复合类型",
            "引用"
    );

    private static final String SELECT_DEFAULT_MODEL_INSTANCE_SQL = """
            SELECT id, instance_key, name, provider_config_id, model_id,
                   is_default, enabled, description, created_at, updated_at
            FROM ai_model_instance
            WHERE is_default = 1
            ORDER BY id ASC
            LIMIT 1
            """;

    private static final String SELECT_MODEL_INSTANCE_BY_KEY_SQL = """
            SELECT id, instance_key, name, provider_config_id, model_id,
                   is_default, enabled, description, created_at, updated_at
            FROM ai_model_instance
            WHERE instance_key = ?
            """;

    private static final String SELECT_PROVIDER_BY_ID_SQL = """
            SELECT id, config_key, name, provider_type, base_url, api_key, command_path,
                   timeout_seconds, max_tokens, enabled, description, created_at, updated_at
            FROM ai_provider_config
            WHERE id = ?
            """;

    private final DataSource dataSource;
    private final TypeLibraryLock sharedLock;
    private final AiConfigManagementService aiConfigManagementService;
    private final RealModelInvocationBackend realModelInvocationBackend;
    private final RunRuntimeService runRuntimeService;

    @Autowired
    public ExecutionPlanService(
            DataSource dataSource,
            TypeLibraryLock sharedLock,
            AiConfigManagementService aiConfigManagementService,
            RealModelInvocationBackend realModelInvocationBackend
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.sharedLock = Objects.requireNonNull(sharedLock, "sharedLock");
        this.aiConfigManagementService = Objects.requireNonNull(aiConfigManagementService, "aiConfigManagementService");
        this.realModelInvocationBackend = Objects.requireNonNull(realModelInvocationBackend, "realModelInvocationBackend");
        this.runRuntimeService = new RunRuntimeService(this.dataSource);
    }

    /**
     * 双参兼容构造函数（供非 Spring 测试直接实例化；内部使用纯内存密钥材料
     * {@link ApiKeyCryptoService#withRawKeyMaterial(String)} 装配本地 AI 组件，严禁触碰宿主机 {@code ~/.baton/master.key}）。
     */
    public ExecutionPlanService(DataSource dataSource, TypeLibraryLock sharedLock) {
        this(
                Objects.requireNonNull(dataSource, "dataSource"),
                Objects.requireNonNull(sharedLock, "sharedLock"),
                buildStandaloneAiComponents(dataSource)
        );
    }

    private ExecutionPlanService(
            DataSource dataSource,
            TypeLibraryLock sharedLock,
            StandaloneAiComponents standaloneAi
    ) {
        this(dataSource, sharedLock, standaloneAi.managementService(), standaloneAi.backend());
    }

    public TypeLibraryLock sharedLock() {
        return sharedLock;
    }

    // ==================== 只读查询与预览（锁内连接生命周期） ====================

    public ObjectNode preview(byte[] rawBody) {
        PreviewRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readPreviewRequest(rawBody));
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            LinkCheckResult checkResult = LinkRuntimeService.checkLinkOnConnection(conn, req.entryType());
            if (!checkResult.linked()) {
                return ExecutionPlanJsonFormatter.formatPreviewFailed(checkResult);
            }
            ObjectNode plan = ExecutionPlanBuilder.build(checkResult);
            String planJson = CanonicalJsonPrinter.printJsonNode(plan);
            return ExecutionPlanJsonFormatter.formatPreviewPassed(checkResult, plan, planJson);
        }));
    }

    public ObjectNode listExecutions(String statusFilter) {
        ExecutionStatus parsedFilter = null;
        if (statusFilter != null && !statusFilter.isEmpty()) {
            try {
                parsedFilter = ExecutionStatus.fromLabel(statusFilter);
            } catch (IllegalArgumentException ex) {
                throw ExecutionPlanErrorMapper.linkError(
                        LinkErrorCode.FORMAT_VALUE_INVALID,
                        "status 参数只允许为“已创建”、“已就绪”、“执行中”或“已结束”: " + statusFilter
                );
            }
        }
        ExecutionStatus finalFilter = parsedFilter;
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            List<ExecutionMetadataRow> rows = LinkRuntimeService.queryExecutionMetadataList(conn, finalFilter, true);
            return ExecutionPlanJsonFormatter.formatExecutionList(rows);
        }));
    }

    public ObjectNode getExecutionDetail(String executionId) {
        validateExecutionIdQueryParam(executionId);
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            ExecutionMetadataRow row = LinkRuntimeService.queryExecutionMetadataByIdent(conn, executionId)
                    .orElseThrow(() -> new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到执行记录: " + executionId
                    ));
            return ExecutionPlanJsonFormatter.formatSingleExecution(row);
        }));
    }

    public ObjectNode getExecutionPlan(String executionId) {
        validateExecutionIdQueryParam(executionId);
        return withSharedLockAndTranslate(() -> JdbcTransactions.read(dataSource, conn -> {
            StoredPlanSnapshotRow snapshot = LinkRuntimeService.queryStoredPlanSnapshotByIdent(conn, executionId);
            return ExecutionPlanJsonFormatter.formatStoredPlan(snapshot);
        }));
    }

    public ObjectNode getExecutionRuntime(String executionId) {
        validateExecutionIdQueryParam(executionId);
        return withSharedLockAndTranslate(() -> JdbcTransactions.readConsistentSnapshot(dataSource, conn -> {
            if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            Long execRowId = LinkRuntimeService.findExecutionRowIdByIdent(conn, executionId);
            if (execRowId == null) {
                throw new LinkException(LinkErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            return readRuntimeViewOnConnection(conn, execRowId, executionId);
        }));
    }

    // ==================== 带确认依据的写操作（锁与单连接写事务内核对与推进） ====================

    public ObjectNode prepare(byte[] rawBody) {
        PrepareRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readPrepareRequest(rawBody));
        return withSharedLockAndTranslate(() -> JdbcTransactions.write(dataSource, conn -> {
            LinkCheckResult checkResult = LinkRuntimeService.checkLinkOnConnection(conn, req.entryType());
            if (!checkResult.linked()) {
                throw ExecutionPlanErrorMapper.apiError(
                        ExecutionPlanApiErrorCode.PLAN_PREVIEW_STALE,
                        "链接校验未通过，执行计划预览结果已过期，请重新预览后再确认保存"
                );
            }
            ObjectNode actualPlan = ExecutionPlanBuilder.build(checkResult);
            String actualPlanJson = CanonicalJsonPrinter.printJsonNode(actualPlan);
            if (!actualPlanJson.equals(req.expectedPreview().planJson())) {
                throw ExecutionPlanErrorMapper.apiError(
                        ExecutionPlanApiErrorCode.PLAN_PREVIEW_STALE,
                        "执行计划预览结果已过期，请重新预览后再确认保存"
                );
            }
            ExecutionMetadataRow meta = LinkRuntimeService.insertPlannedExecutionOnConnection(
                    conn,
                    req.stage(),
                    req.entryType(),
                    actualPlan,
                    actualPlanJson
            );
            return ExecutionPlanJsonFormatter.formatPreparePassed(meta, actualPlan, actualPlanJson);
        }));
    }

    public ObjectNode voidExecution(byte[] rawBody) {
        VoidRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readVoidRequest(rawBody));
        return withSharedLockAndTranslate(() -> JdbcTransactions.write(dataSource, conn -> {
            if (req.executionId().length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
                throw new LinkException(
                        LinkErrorCode.EXECUTION_NOT_FOUND,
                        "未找到目标执行记录: " + req.executionId()
                );
            }
            ExecutionMetadataRow currentMeta = LinkRuntimeService
                    .queryExecutionMetadataByIdentForUpdate(conn, req.executionId())
                    .orElseThrow(() -> new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到目标执行记录: " + req.executionId()
                    ));

            if (req.supersededBy() != null) {
                if (req.supersededBy().length() > RunIdentAllocator.MAX_IDENT_LENGTH
                        || LinkRuntimeService.queryExecutionMetadataByIdent(conn, req.supersededBy()).isEmpty()) {
                    throw new LinkException(
                            LinkErrorCode.EXECUTION_NOT_FOUND,
                            "未找到 superseded_by 指向的执行记录: " + req.supersededBy()
                    );
                }
            }

            verifyExpectedCurrentMatches(currentMeta, req.expectedCurrent(), req.executionId());

            if (currentMeta.record().status() == ExecutionStatus.ENDED) {
                throw new LinkException(
                        LinkErrorCode.EXECUTION_ALREADY_ENDED,
                        "执行记录已处于已结束状态，不能再次作废: " + req.executionId()
                );
            }

            LinkRuntimeService.voidExecutionOnConnection(conn, req.executionId(), req.supersededBy());
            ExecutionMetadataRow updated = LinkRuntimeService
                    .queryExecutionMetadataByIdent(conn, req.executionId())
                    .orElseThrow(() -> new IllegalStateException("作废后读取执行记录元数据失败: " + req.executionId()));
            return ExecutionPlanJsonFormatter.formatSingleExecution(updated);
        }));
    }

    public ObjectNode start(byte[] rawBody) {
        StartRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readStartRequest(rawBody));
        Stage5LockedGuard guard = buildStage5LockedGuard(req.executionId(), req.expectedCurrent(), req.modelInstance());
        return withSharedLockAndTranslate(() -> runRuntimeService.executeStartStage5WithGuard(
                req.executionId(),
                req.rawDocs(),
                req.materials(),
                DEFAULT_PROMPT_VERSION,
                guard,
                realModelInvocationBackend,
                (conn, lockedExecRowId, execResult) ->
                        readRuntimeViewOnConnection(conn, lockedExecRowId, req.executionId())
        ));
    }

    public ObjectNode resume(byte[] rawBody) {
        ResumeRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readResumeRequest(rawBody));
        Stage5LockedGuard guard = buildStage5LockedGuard(req.executionId(), req.expectedCurrent(), req.modelInstance());
        return withSharedLockAndTranslate(() -> runRuntimeService.executeResumeStage5WithGuard(
                req.executionId(),
                DEFAULT_PROMPT_VERSION,
                guard,
                realModelInvocationBackend,
                (conn, lockedExecRowId, execResult) ->
                        readRuntimeViewOnConnection(conn, lockedExecRowId, req.executionId())
        ));
    }

    public ObjectNode guideQuestion(byte[] rawBody) {
        GuideQuestionRequest req = translateBusinessErrors(
                () -> ExecutionPlanRequestParser.readGuideQuestionRequest(rawBody)
        );
        Stage5LockedGuard guard = buildStage5LockedGuard(req.executionId(), req.expectedCurrent(), req.modelInstance());
        return withSharedLockAndTranslate(() -> runRuntimeService.executeGuideQuestionStage5WithGuard(
                req.executionId(),
                DEFAULT_PROMPT_VERSION,
                guard,
                realModelInvocationBackend,
                (conn, lockedExecRowId, guideResult) -> ExecutionPlanJsonFormatter.formatGuideQuestionResponse(
                        guideResult,
                        readRuntimeViewOnConnection(conn, lockedExecRowId, req.executionId())
                )
        ));
    }

    public ObjectNode answer(byte[] rawBody) {
        AnswerRequest req = translateBusinessErrors(() -> ExecutionPlanRequestParser.readAnswerRequest(rawBody));
        Stage5LockedGuard guard = buildStage5LockedGuard(req.executionId(), req.expectedCurrent(), req.modelInstance());
        return withSharedLockAndTranslate(() -> runRuntimeService.executeAnswerWithImpactStage5WithGuard(
                req.executionId(),
                req.problemId(),
                req.askingField(),
                req.questionText(),
                req.answerText(),
                DEFAULT_PROMPT_VERSION,
                guard,
                realModelInvocationBackend,
                (conn, lockedExecRowId, answerResult) ->
                        readRuntimeViewOnConnection(conn, lockedExecRowId, req.executionId())
        ));
    }

    public ObjectNode markMissingTemp(byte[] rawBody) {
        MarkMissingTempRequest req = translateBusinessErrors(
                () -> ExecutionPlanRequestParser.readMarkMissingTempRequest(rawBody)
        );
        Stage5LockedGuard guard = buildStage5LockedGuard(req.executionId(), req.expectedCurrent(), req.modelInstance());
        return withSharedLockAndTranslate(() -> runRuntimeService.executeMarkMissingTempStage5WithGuard(
                req.executionId(),
                req.problemId(),
                req.providedBy(),
                req.provideWhen(),
                DEFAULT_PROMPT_VERSION,
                guard,
                realModelInvocationBackend,
                (conn, lockedExecRowId, missingResult) ->
                        readRuntimeViewOnConnection(conn, lockedExecRowId, req.executionId())
        ));
    }

    public ObjectNode confirmMissingTemp(byte[] rawBody) {
        ConfirmMissingTempRequest req = translateBusinessErrors(
                () -> ExecutionPlanRequestParser.readConfirmMissingTempRequest(rawBody)
        );
        Stage5LockedGuard guard = buildZeroModelStage5LockedGuard(req.executionId(), req.expectedCurrent());
        return withSharedLockAndTranslate(() -> runRuntimeService.executeConfirmMissingTempStage5WithGuard(
                req.executionId(),
                req.decision(),
                req.expectedMissingFields(),
                req.expectedDeferredChecks(),
                guard,
                (conn, lockedExecRowId, confirmResult) ->
                        readRuntimeViewOnConnection(conn, lockedExecRowId, req.executionId())
        ));
    }

    // ==================== 同连接三阶段前置守卫与运行态聚合读取 ====================

    private static Stage5LockedGuard buildZeroModelStage5LockedGuard(
            String executionId,
            ExpectedCurrent expectedCurrent
    ) {
        return new Stage5LockedGuard() {
            @Override
            public void verifyExpectedCurrent(ExecutionMetadataRow lockedMeta) {
                verifyExpectedCurrentMatches(lockedMeta, expectedCurrent, executionId);
            }

            @Override
            public void verifyPlanSupported(StoredPlanSnapshotRow storedPlan, PlanSnapshotIndex planIndex) {
                verifyStage5StaticPlanSupported(storedPlan, planIndex, executionId);
            }

            @Override
            public ResolvedModelProvider resolveModelProvider(Connection conn) {
                throw new IllegalStateException("confirmMissingTemp 零 AI 模型依赖，绝不应调用 resolveModelProvider");
            }
        };
    }

    private Stage5LockedGuard buildStage5LockedGuard(
            String executionId,
            ExpectedCurrent expectedCurrent,
            String requestedModelInstance
    ) {
        return new Stage5LockedGuard() {
            @Override
            public void verifyExpectedCurrent(ExecutionMetadataRow lockedMeta) {
                verifyExpectedCurrentMatches(lockedMeta, expectedCurrent, executionId);
            }

            @Override
            public void verifyPlanSupported(StoredPlanSnapshotRow storedPlan, PlanSnapshotIndex planIndex) {
                verifyStage5StaticPlanSupported(storedPlan, planIndex, executionId);
            }

            @Override
            public ResolvedModelProvider resolveModelProvider(Connection conn) throws SQLException {
                return resolveRealAvailableModelOnConnection(conn, requestedModelInstance);
            }
        };
    }

    private static void verifyExpectedCurrentMatches(
            ExecutionMetadataRow currentMeta,
            ExpectedCurrent expectedCurrent,
            String executionId
    ) {
        ExecutionRecord cur = currentMeta.record();
        if (!cur.stage().equals(expectedCurrent.stage())
                || !cur.entryType().equals(expectedCurrent.entryType())
                || cur.status() != expectedCurrent.status()) {
            throw ExecutionPlanErrorMapper.apiError(
                    ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED,
                    "目标执行的当前状态已发生变化，与确认时的依据不一致: " + executionId
            );
        }
    }

    private static void verifyStage5StaticPlanSupported(
            StoredPlanSnapshotRow storedPlan,
            PlanSnapshotIndex planIndex,
            String executionId
    ) {
        JsonNode dynamicSlots = storedPlan.plan().path("dynamic_slots");
        if (dynamicSlots.isArray() && !dynamicSlots.isEmpty()) {
            throw ExecutionPlanErrorMapper.apiError(
                    ExecutionPlanApiErrorCode.DYNAMIC_TYPE_NOT_SUPPORTED,
                    "当前阶段暂不支持执行含动态类型槽位的执行计划: " + executionId
            );
        }
        for (TypePlanEntry tp : planIndex.typePlansByType().values()) {
            for (FieldPlanEntry fp : tp.fields()) {
                if (!STAGE5_SUPPORTED_VALUE_KINDS.contains(fp.valueKind())) {
                    throw ExecutionPlanErrorMapper.apiError(
                            ExecutionPlanApiErrorCode.DYNAMIC_TYPE_NOT_SUPPORTED,
                            "当前阶段暂不支持字段取值种类 [" + fp.valueKind() + "] ("
                                    + tp.type() + "#" + fp.identifier() + ")"
                    );
                }
            }
        }
    }

    private ResolvedModelProvider resolveRealAvailableModelOnConnection(
            Connection conn,
            String requestedModelInstance
    ) throws SQLException {
        final ModelInstanceEntity instance;
        if (requestedModelInstance == null) {
            instance = queryDefaultModelInstanceOnConnection(conn);
            if (instance == null) {
                throw ExecutionPlanErrorMapper.apiError(
                        ExecutionPlanApiErrorCode.DEFAULT_MODEL_NOT_CONFIGURED,
                        "尚未配置系统默认模型调用实例，请先在 AI 模型配置中设定默认实例或显式指定 model_instance"
                );
            }
        } else {
            if (AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE.equals(requestedModelInstance)) {
                throw ExecutionPlanErrorMapper.runError(
                        RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        "未找到指定的模型调用实例: " + requestedModelInstance
                );
            }
            instance = queryModelInstanceByKeyOnConnection(conn, requestedModelInstance);
            if (instance == null) {
                throw ExecutionPlanErrorMapper.runError(
                        RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        "未找到指定的模型调用实例: " + requestedModelInstance
                );
            }
        }

        LoadedProviderRow providerRow = queryProviderByIdOnConnection(conn, instance.providerConfigId(), instance.instanceKey());
        if (providerRow == null) {
            throw ExecutionPlanErrorMapper.runError(
                    RunErrorCode.MODEL_INSTANCE_DISABLED,
                    "模型实例 [" + instance.instanceKey() + "] 关联的通道配置不存在"
            );
        }

        AvailabilityStatus availability = aiConfigManagementService.evaluateAvailability(
                instance,
                providerRow.entity()
        );
        if (!instance.enabled() || !providerRow.entity().enabled() || !availability.available()) {
            throw ExecutionPlanErrorMapper.runError(
                    RunErrorCode.MODEL_INSTANCE_DISABLED,
                    "模型实例 [" + instance.instanceKey() + "] 当前不可用: " + availability.statusMessage()
            );
        }

        return new ResolvedModelProvider(
                instance.instanceKey(),
                providerRow.rawProviderType(),
                instance.modelId()
        );
    }

    private ObjectNode readRuntimeViewOnConnection(
            Connection conn,
            long execRowId,
            String executionId
    ) throws SQLException {
        ExecutionMetadataRow executionMeta = LinkRuntimeService.queryExecutionMetadataByIdent(conn, executionId)
                .orElseThrow(() -> new LinkException(
                        LinkErrorCode.EXECUTION_NOT_FOUND,
                        "未找到执行记录: " + executionId
                ));

        InstanceRenderContext renderCtx = InstanceRenderContext.onConnection(conn, execRowId);
        List<InstanceSnapshot> composites = renderCtx.queryAllCompositesOrdered();

        String activeRootId = null;
        String renderedRoot = null;
        Map<String, CompositeTypeDef> typeMetaByType = new LinkedHashMap<>();
        List<RenderedCompositeInstance> renderedInstances = new ArrayList<>(composites.size());

        for (InstanceSnapshot snap : composites) {
            if (!typeMetaByType.containsKey(snap.type())) {
                typeMetaByType.put(snap.type(), renderCtx.requireCompositeTypeDef(snap.type()));
            }
            String sentence = InstanceSentenceRenderer.renderCompositeInstance(renderCtx, snap.instanceId());
            renderedInstances.add(new RenderedCompositeInstance(snap, sentence));

            if (snap.nodeKind() == InstanceNodeKind.COMPOSITE
                    && snap.parentInstanceId() == null
                    && !snap.voided()) {
                if (activeRootId != null) {
                    throw new StateRejectedException("执行 " + executionId + " 存在多个未作废根实例");
                }
                activeRootId = snap.instanceId();
                renderedRoot = sentence;
            }
        }

        List<ExecutionMaterialDocSnapshot> materialDocs =
                SrcRuntimeService.queryMaterialDocsOfExecutionOrdered(conn, execRowId);
        List<ProblemSnapshot> problems =
                ProbRuntimeService.queryProblemSnapshotsOfExecutionOrdered(conn, execRowId);
        List<UnassignedRowSnapshot> unassigned =
                RunUnassignedRepository.querySnapshotsOfExecutionOrdered(conn, execRowId);
        List<AnnotationRowSnapshot> annotations =
                RunAnnotationRepository.querySnapshotsOfExecutionOrdered(conn, execRowId);
        List<ExecutionAiCallLogSnapshot> aiCallLogs =
                AiRuntimeService.queryCallLogsOfExecutionOrdered(conn, execRowId);

        RunRuntimeService.PendingMissingConfirmation pendingMissingConfirmation = null;
        if (executionMeta.record().status() == ExecutionStatus.RUNNING && activeRootId != null) {
            pendingMissingConfirmation = runRuntimeService
                    .computePendingMissingConfirmationOnConnection(conn, execRowId, executionId)
                    .orElse(null);
        }

        return ExecutionPlanJsonFormatter.formatExecutionRuntime(
                executionMeta,
                activeRootId,
                renderedRoot,
                typeMetaByType,
                materialDocs,
                renderedInstances,
                problems,
                unassigned,
                annotations,
                aiCallLogs,
                pendingMissingConfirmation
        );
    }

    private static ModelInstanceEntity queryDefaultModelInstanceOnConnection(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_DEFAULT_MODEL_INSTANCE_SQL);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? mapModelInstanceRow(rs) : null;
        }
    }

    private static ModelInstanceEntity queryModelInstanceByKeyOnConnection(Connection conn, String instanceKey)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_MODEL_INSTANCE_BY_KEY_SQL)) {
            ps.setString(1, instanceKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapModelInstanceRow(rs) : null;
            }
        }
    }

    private static ModelInstanceEntity mapModelInstanceRow(ResultSet rs) throws SQLException {
        return new ModelInstanceEntity(
                rs.getLong("id"),
                rs.getString("instance_key"),
                rs.getString("name"),
                rs.getLong("provider_config_id"),
                rs.getString("model_id"),
                rs.getInt("is_default") != 0,
                rs.getInt("enabled") != 0,
                rs.getString("description"),
                rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("updated_at", LocalDateTime.class)
        );
    }

    private record LoadedProviderRow(String rawProviderType, ProviderConfigEntity entity) {
    }

    private static LoadedProviderRow queryProviderByIdOnConnection(
            Connection conn,
            long providerId,
            String instanceKey
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_PROVIDER_BY_ID_SQL)) {
            ps.setLong(1, providerId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String rawProviderType = rs.getString("provider_type");
                AiProvider parsedProviderType;
                try {
                    parsedProviderType = AiProvider.fromValue(rawProviderType);
                } catch (IllegalArgumentException ex) {
                    throw ExecutionPlanErrorMapper.runError(
                            RunErrorCode.MODEL_INSTANCE_DISABLED,
                            "模型实例 [" + instanceKey + "] 关联的通道协议不受支持: " + rawProviderType
                    );
                }
                int maxTokensRaw = rs.getInt("max_tokens");
                Integer maxTokens = rs.wasNull() ? null : maxTokensRaw;
                ProviderConfigEntity entity = new ProviderConfigEntity(
                        rs.getLong("id"),
                        rs.getString("config_key"),
                        rs.getString("name"),
                        parsedProviderType,
                        rs.getString("base_url"),
                        rs.getString("api_key"),
                        rs.getString("command_path"),
                        rs.getInt("timeout_seconds"),
                        maxTokens,
                        rs.getInt("enabled") != 0,
                        rs.getString("description"),
                        rs.getObject("created_at", LocalDateTime.class),
                        rs.getObject("updated_at", LocalDateTime.class)
                );
                return new LoadedProviderRow(rawProviderType, entity);
            }
        }
    }

    // ==================== 内部辅助与纯内存密钥独立装配 ====================

    private record StandaloneAiComponents(
            AiConfigManagementService managementService,
            RealModelInvocationBackend backend
    ) {
    }

    private static StandaloneAiComponents buildStandaloneAiComponents(DataSource dataSource) {
        JdbcClient jdbcClient = JdbcClient.create(dataSource);
        ApiKeyCryptoService cryptoService = ApiKeyCryptoService.withRawKeyMaterial(STANDALONE_RAW_KEY_MATERIAL);
        ProviderConfigRepository providerRepo = new ProviderConfigRepository(jdbcClient, cryptoService);
        ModelInstanceRepository instanceRepo = new ModelInstanceRepository(jdbcClient);
        AiCallLogRepository callLogRepo = new AiCallLogRepository(jdbcClient);
        CliExecutor cliExecutor = new ProcessCliExecutor();
        AiConfigManagementService managementService =
                new AiConfigManagementService(providerRepo, instanceRepo, cliExecutor);
        ObjectMapper mapper = new ObjectMapper();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpJsonSupport httpJsonSupport = new HttpJsonSupport(httpClient, mapper);
        AiService aiService = new AiService(
                providerRepo,
                instanceRepo,
                callLogRepo,
                managementService,
                httpJsonSupport,
                cliExecutor,
                mapper
        );
        RealModelInvocationBackend backend = new RealModelInvocationBackend(aiService);
        return new StandaloneAiComponents(managementService, backend);
    }

    private <T> T withSharedLockAndTranslate(Supplier<T> action) {
        return translateBusinessErrors(() -> sharedLock.withLock(action));
    }

    private static <T> T translateBusinessErrors(Supplier<T> action) {
        try {
            return action.get();
        } catch (ExecutionPlanApiException ex) {
            throw ex;
        } catch (LinkException ex) {
            throw ExecutionPlanErrorMapper.fromLink(ex);
        } catch (RunException ex) {
            throw ExecutionPlanErrorMapper.fromRun(ex);
        }
    }

    private static void validateExecutionIdQueryParam(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw ExecutionPlanErrorMapper.linkError(
                    LinkErrorCode.EXECUTION_ID_INVALID,
                    "查询参数 execution_id 不符合实例标识规范: " + executionId
            );
        }
    }
}
