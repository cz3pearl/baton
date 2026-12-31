package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.AiModelRoutingConfig;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.AiRuntimeService.ResolvedModelProvider;
import me.mzj.baton.lang.ai.FakeAiScript;
import me.mzj.baton.lang.ai.FakeAiScriptEngine;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceMaterialSource;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexErrorCode;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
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
import me.mzj.baton.lang.prob.ProblemHandTo;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemPositionKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.run.PlanSnapshotIndex.CheckPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.src.MaterialDocRecord;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.GuideQuestionResult;
import me.mzj.baton.lang.unit.GuideTargetSelector;
import me.mzj.baton.lang.unit.GuideTargetSelector.ActiveFieldSlot;
import me.mzj.baton.lang.unit.GuideTargetSelector.AwaitingGuideProblemInfo;
import me.mzj.baton.lang.unit.GuideTargetSelector.SelectedGuideTarget;
import me.mzj.baton.lang.unit.ReconCoordinator;
import me.mzj.baton.lang.unit.RunAnnotationRepository;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitException;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import me.mzj.baton.lang.unit.UnitRuntimeService.ImpactScopeAiOutcome;
import me.mzj.baton.lang.unit.UnitValueCodec;
import me.mzj.baton.lang.unit.UnitValueCodec.BracePath;
import me.mzj.baton.lang.unit.UnitValueCodec.ExprReferencedHeads;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 第 8 层执行运行态服务门面（纯 JDBC，零 Spring / Web 层依赖）：
 * <ul>
 *   <li>步骤 5.1 骨架能力（{@link #startSkeletonWithRawDocs}、{@link #startSkeletonWithMaterials}、
 *       {@link #resumeSkeleton}、{@link #getState}）：严格保持第 A 级运行态契约与整单回滚语义不变；</li>
 *   <li>步骤 5.8 阶段 5 闭环能力（{@link #executeWithRawDocs}、{@link #executeWithMaterials}、{@link #resume}）：
 *       写事务外只读预查 {@code run_execution.id}，打开单条显式事务 {@link Connection}（{@code autoCommit = false}），
 *       首条 SQL 按主键 {@code FOR UPDATE} 排他锁定 {@code run_execution}，随后获取与 {@link UnitRuntimeService}
 *       共用的静态跨执行共享账本公平锁，严格按第 3 层顺序前置核对并驱动 {@link Stage5ExecutionEngine} 完成同轮两阶段与增量恢复调度；
 *       正常收敛或捕获调用期三类 AI 中止异常（{@code FAKE_AI_NO_MATCH}、{@code AI_INVOCATION_FAILED}、{@code AI_OUTPUT_INVALID}）
 *       时提交事务保留合法轨迹与末尾 {@code FAILED} 日志，其余一切异常（含任意阶段 {@code STORAGE_CONFLICT}）整单原子回滚。</li>
 * </ul>
 */
public final class RunRuntimeService {

    private final DataSource dataSource;
    private final AiRuntimeService aiService;
    private final SrcRuntimeService srcService;
    private final InstRuntimeService instService;
    private final ProbRuntimeService probService;
    private final UnitRuntimeService unitService;

    public RunRuntimeService(DataSource dataSource) {
        this(
                dataSource,
                new SrcRuntimeService(Objects.requireNonNull(dataSource, "dataSource")),
                new InstRuntimeService(dataSource),
                new ProbRuntimeService(dataSource)
        );
    }

    public RunRuntimeService(
            DataSource dataSource,
            SrcRuntimeService srcService,
            InstRuntimeService instService,
            ProbRuntimeService probService
    ) {
        this(
                dataSource,
                new AiRuntimeService(Objects.requireNonNull(dataSource, "dataSource")),
                srcService,
                instService,
                probService
        );
    }

    public RunRuntimeService(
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
        this.unitService = new UnitRuntimeService(
                this.dataSource,
                this.aiService,
                this.srcService,
                this.instService,
                this.probService
        );
    }

    /**
     * 以新原始文档列表启动骨架执行（对应请求体传 {@code raw_docs} 分支）。
     */
    public SkeletonRunResult startSkeletonWithRawDocs(
            String executionId,
            List<RawDocInput> rawDocs,
            StepScript stepScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② raw_docs -> ③ step_script
            requireExecutionIdLexical(executionId);
            validateRawDocsLayer2(rawDocs);
            if (stepScript == null) {
                throw new RunException(RunErrorCode.STEP_SCRIPT_INVALID, "stepScript 不能为空");
            }
            return executeStartSkeleton(executionId, List.copyOf(rawDocs), null, null, stepScript);
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_START_SKELETON, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 以本执行已登记素材位置列表启动骨架执行（对应请求体传 {@code materials} 分支）。
     */
    public SkeletonRunResult startSkeletonWithMaterials(
            String executionId,
            List<String> materials,
            StepScript stepScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② materials -> ③ step_script
            requireExecutionIdLexical(executionId);
            List<MaterialPosition> parsedMaterials = validateMaterialsLayer2(materials);
            if (stepScript == null) {
                throw new RunException(RunErrorCode.STEP_SCRIPT_INVALID, "stepScript 不能为空");
            }
            return executeStartSkeleton(executionId, null, List.copyOf(materials), parsedMaterials, stepScript);
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_START_SKELETON, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 从中断处继续推进执行中（{@code RUNNING}）的骨架执行。
     */
    public SkeletonRunResult resumeSkeleton(
            String executionId,
            StepScript stepScript
    ) {
        return resumeSkeleton(
                executionId,
                stepScript,
                stepScript != null ? new StepScriptDriver(stepScript) : null
        );
    }

    /**
     * 包级可见重载：在完整保留第 2–3 层核对、主键行锁单写事务与 {@code CAP_RESUME_SKELETON}
     * 错误码白名单守卫的前提下，使用给定的 {@link FieldAdvanceDriver} 推进已解锁待处理字段。
     */
    SkeletonRunResult resumeSkeleton(
            String executionId,
            StepScript stepScript,
            FieldAdvanceDriver driver
    ) {
        try {
            // 第 2 层：① execution_id -> ② step_script
            requireExecutionIdLexical(executionId);
            if (stepScript == null) {
                throw new RunException(RunErrorCode.STEP_SCRIPT_INVALID, "stepScript 不能为空");
            }
            Objects.requireNonNull(driver, "driver");

            if (executionId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            Long precheckedExecRowId = precheckExecutionRowIdReadOnly(executionId);
            if (precheckedExecRowId == null) {
                throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }

            return JdbcTransactions.write(dataSource, conn -> {
                try {
                    // 写事务首条 SQL 直接按主键排他锁定目标 run_execution
                    ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(
                                    conn, precheckedExecRowId
                            )
                            .orElseThrow(() -> new RunException(
                                    RunErrorCode.EXECUTION_NOT_FOUND,
                                    "未找到执行记录: " + executionId
                            ));
                    if (!lockedMeta.record().executionId().equals(executionId)) {
                        throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
                    }

                    // 第 3 层 ②：PLAN_NOT_FOUND 先于 EXECUTION_STATE_INVALID
                    StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
                    PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());

                    // 第 3 层 ③：执行状态必须为执行中（RUNNING）
                    if (lockedMeta.record().status() != ExecutionStatus.RUNNING) {
                        throw new RunException(
                                RunErrorCode.EXECUTION_STATE_INVALID,
                                "仅处于 '执行中' 的执行允许继续推进，当前状态为 "
                                        + lockedMeta.record().status().label() + ": " + executionId
                        );
                    }

                    // 第 3 层 ④：存活根实例存在性与入口参数校验
                    ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                            conn,
                            precheckedExecRowId,
                            lockedMeta.record(),
                            planIndex,
                            srcService,
                            instService,
                            probService
                    );
                    InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
                    if (activeRoot == null) {
                        throw new RunException(
                                RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                                "当前执行不存在未作废的存活根实例: " + executionId
                        );
                    }
                    TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
                    if (rootTp == null || !rootTp.params().isEmpty()) {
                        throw new StateRejectedException(
                                "活跃根实例 " + activeRoot.instanceId() + " 类型与执行计划不匹配或入口含未绑定参数"
                        );
                    }

                    // 第 3 层 ⑤：从存活根实例继续调度并按骨架固定策略收口
                    ExecutionEngine.runSchedule(
                            ctx,
                            activeRoot.instanceId(),
                            driver,
                            ExecutionCompletionPolicy.SKELETON_FIXED
                    );

                    InstanceSnapshot finalRoot = ctx.findActiveRootInstance();
                    if (finalRoot == null) {
                        throw new IllegalStateException("继续执行完成后未找到存活根实例: " + executionId);
                    }
                    return new SkeletonRunResult(
                            ctx.execution(),
                            finalRoot.instanceId(),
                            ctx.advancedFields(),
                            ctx.queryAllCompositesOrdered(),
                            ctx.queryProblems()
                    );
                } catch (SQLException ex) {
                    throw ExecutionScheduleContext.translateSqlException(ex);
                }
            });
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_RESUME_SKELETON, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 在一致性只读快照中读取指定执行的全量运行态。
     */
    public ExecutionStateSnapshot getState(String executionId) {
        try {
            requireExecutionIdLexical(executionId);
            if (executionId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
                throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }

            return JdbcTransactions.readConsistentSnapshot(dataSource, conn -> {
                Long execRowId = LinkRuntimeService.findExecutionRowIdByIdent(conn, executionId);
                if (execRowId == null) {
                    throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
                }
                ExecutionMetadataRow meta = LinkRuntimeService.queryExecutionMetadataByIdent(conn, executionId)
                        .orElseThrow(() -> new RunException(
                                RunErrorCode.EXECUTION_NOT_FOUND,
                                "未找到执行记录: " + executionId
                        ));

                List<InstanceSnapshot> instances = InstRuntimeService.queryCompositeSnapshotsOfExecutionOrdered(
                        conn, execRowId
                );
                List<ProblemSnapshot> problems = ProbRuntimeService.queryProblemSnapshotsOfExecutionOrdered(
                        conn, execRowId
                );

                String activeRootId = null;
                for (InstanceSnapshot snap : instances) {
                    if (snap.nodeKind() == InstanceNodeKind.COMPOSITE
                            && snap.parentInstanceId() == null
                            && !snap.voided()) {
                        if (activeRootId != null) {
                            throw new StateRejectedException("执行 " + executionId + " 存在多个未作废根实例");
                        }
                        activeRootId = snap.instanceId();
                    }
                }

                return new ExecutionStateSnapshot(meta.record(), activeRootId, instances, problems);
            });
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_GET_STATE, ex.errorCode());
            throw ex;
        }
    }

    // ==================== 步骤 5.8 阶段 5 闭环执行与增量恢复入口 ====================

    /**
     * 以新原始文档列表启动阶段 5 完整闭环执行（假 AI 脚本驱动，对应 {@code run.execute} 传 {@code raw_docs} 分支）。
     */
    public RunExecuteResult executeWithRawDocs(
            String executionId,
            List<RawDocInput> rawDocs,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② raw_docs -> ③ model_instance / prompt_version -> ④ fake_ai
            requireExecutionIdLexical(executionId);
            validateRawDocsLayer2(rawDocs);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            if (fakeAiScript == null) {
                throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, "fakeAiScript 不能为空");
            }
            return executeStartStage5(
                    executionId,
                    List.copyOf(rawDocs),
                    null,
                    null,
                    effectiveMi,
                    effectivePv,
                    new FakeAiScriptEngine(fakeAiScript)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_EXECUTE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式以新原始文档列表启动阶段 5 完整闭环执行（支持注入任意 {@link AiInvocationBackend}）。
     */
    public RunExecuteResult executeWithRawDocsWithBackend(
            String executionId,
            List<RawDocInput> rawDocs,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            requireExecutionIdLexical(executionId);
            validateRawDocsLayer2(rawDocs);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            return executeStartStage5(
                    executionId,
                    List.copyOf(rawDocs),
                    null,
                    null,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_EXECUTE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 以本执行已登记素材位置列表启动阶段 5 完整闭环执行（假 AI 脚本驱动，对应 {@code run.execute} 传 {@code materials} 分支）。
     */
    public RunExecuteResult executeWithMaterials(
            String executionId,
            List<String> materials,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② materials -> ③ model_instance / prompt_version -> ④ fake_ai
            requireExecutionIdLexical(executionId);
            List<MaterialPosition> parsedMaterials = validateMaterialsLayer2(materials);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            if (fakeAiScript == null) {
                throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, "fakeAiScript 不能为空");
            }
            return executeStartStage5(
                    executionId,
                    null,
                    List.copyOf(materials),
                    parsedMaterials,
                    effectiveMi,
                    effectivePv,
                    new FakeAiScriptEngine(fakeAiScript)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_EXECUTE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式以本执行已登记素材位置列表启动阶段 5 完整闭环执行（支持注入任意 {@link AiInvocationBackend}）。
     */
    public RunExecuteResult executeWithMaterialsWithBackend(
            String executionId,
            List<String> materials,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            requireExecutionIdLexical(executionId);
            List<MaterialPosition> parsedMaterials = validateMaterialsLayer2(materials);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            return executeStartStage5(
                    executionId,
                    null,
                    List.copyOf(materials),
                    parsedMaterials,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_EXECUTE, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 从暂停处增量恢复推进处于 {@code "执行中"} 的阶段 5 执行（假 AI 脚本驱动，对应 {@code run.resume}）。
     */
    public RunExecuteResult resume(
            String executionId,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② model_instance / prompt_version -> ③ fake_ai
            requireExecutionIdLexical(executionId);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            if (fakeAiScript == null) {
                throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, "fakeAiScript 不能为空");
            }
            return executeResumeStage5(
                    executionId,
                    effectiveMi,
                    effectivePv,
                    new FakeAiScriptEngine(fakeAiScript)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_RESUME, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式从暂停处增量恢复推进处于 {@code "执行中"} 的阶段 5 执行（支持注入任意 {@link AiInvocationBackend}）。
     */
    public RunExecuteResult resumeWithBackend(
            String executionId,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            requireExecutionIdLexical(executionId);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            return executeResumeStage5(
                    executionId,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_RESUME, ex.errorCode());
            throw ex;
        }
    }

    // ==================== 步骤 6.2 补充回答默认本实例重新生成与整单记为暂缺入口 ====================

    /**
     * 提交用户补充回答、登记 {@code "用户补充"} 文档与 {@code DEFAULT_LOCAL} 人工注解、从提问实例重新生成并结算问题
     * （假 AI 脚本驱动，对应 {@code run.answer_local}）。
     */
    public AnswerRunResult answerLocal(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② problem_id -> ③ asking_field & 配对 -> ④ question_text -> ⑤ answer_text -> ⑥ model/prompt -> ⑦ fake_ai
            requireExecutionIdLexical(executionId);
            if (problemId != null) {
                requireProblemIdLexical(problemId);
            }
            if (askingField != null) {
                requireIdentifierLexical(askingField);
                if (problemId == null) {
                    throw new RunException(
                            RunErrorCode.FORMAT_VALUE_INVALID,
                            "未指定 problem_id 时禁止单传 asking_field"
                    );
                }
            }
            validateQuestionTextLayer2(questionText);
            validateAnswerTextLayer2(answerText);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            if (fakeAiScript == null) {
                throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, "fakeAiScript 不能为空");
            }
            return executeAnswerLocalStage5(
                    executionId,
                    problemId,
                    askingField,
                    questionText,
                    answerText,
                    effectiveMi,
                    effectivePv,
                    new FakeAiScriptEngine(fakeAiScript)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_LOCAL, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code run.answer_local} 入口（支持注入任意 {@link AiInvocationBackend}）。
     */
    public AnswerRunResult answerLocalWithBackend(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            requireExecutionIdLexical(executionId);
            if (problemId != null) {
                requireProblemIdLexical(problemId);
            }
            if (askingField != null) {
                requireIdentifierLexical(askingField);
                if (problemId == null) {
                    throw new RunException(
                            RunErrorCode.FORMAT_VALUE_INVALID,
                            "未指定 problem_id 时禁止单传 asking_field"
                    );
                }
            }
            validateQuestionTextLayer2(questionText);
            validateAnswerTextLayer2(answerText);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            return executeAnswerLocalStage5(
                    executionId,
                    problemId,
                    askingField,
                    questionText,
                    answerText,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_LOCAL, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 给不出时将待引导问题整单记为 {@code "暂缺"}、清理旧提取结果/旧子节点、执行全树不动点暂缺级联并继续推进其余分支
     * （假 AI 脚本驱动，对应 {@code run.mark_missing_temp}）。
     */
    public MarkMissingTempResult markMissingTemp(
            String executionId,
            String problemId,
            String providedBy,
            String provideWhen,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② problem_id -> ③ provided_by/provide_when -> ④ model/prompt -> ⑤ fake_ai
            requireExecutionIdLexical(executionId);
            if (problemId != null) {
                requireProblemIdLexical(problemId);
            }
            validateMissingMetaLayer2(providedBy, provideWhen);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            if (fakeAiScript == null) {
                throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, "fakeAiScript 不能为空");
            }
            return executeMarkMissingTempStage5(
                    executionId,
                    problemId,
                    providedBy,
                    provideWhen,
                    effectiveMi,
                    effectivePv,
                    new FakeAiScriptEngine(fakeAiScript)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_MARK_MISSING_TEMP, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code run.mark_missing_temp} 入口（支持注入任意 {@link AiInvocationBackend}）。
     */
    public MarkMissingTempResult markMissingTempWithBackend(
            String executionId,
            String problemId,
            String providedBy,
            String provideWhen,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            requireExecutionIdLexical(executionId);
            if (problemId != null) {
                requireProblemIdLexical(problemId);
            }
            validateMissingMetaLayer2(providedBy, provideWhen);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            return executeMarkMissingTempStage5(
                    executionId,
                    problemId,
                    providedBy,
                    provideWhen,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_MARK_MISSING_TEMP, ex.errorCode());
            throw ex;
        }
    }

    // ==================== 步骤 6.3 补充回答影响范围判定与终点向下重新生成入口 ====================

    /**
     * 提交用户补充回答、登记 {@code "用户补充"} 文档、执行影响范围判定并从判定起点（提问实例或本环节传递终点祖先）
     * 向下重新生成、落表 {@code NO_PROPAGATE} 或 {@code PROPAGATED} 人工注解并按结构槽位结算被作废子树未结问题
     * （假 AI 脚本驱动，对应 {@code run.answer_with_impact}）。
     */
    public AnswerRunResult answerWithImpact(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            FakeAiScript fakeAiScript
    ) {
        try {
            // 第 2 层：① execution_id -> ② problem_id -> ③ asking_field & 配对 -> ④ question_text -> ⑤ answer_text -> ⑥ model/prompt -> ⑦ fake_ai
            requireExecutionIdLexical(executionId);
            if (problemId != null) {
                requireProblemIdLexical(problemId);
            }
            if (askingField != null) {
                requireIdentifierLexical(askingField);
                if (problemId == null) {
                    throw new RunException(
                            RunErrorCode.FORMAT_VALUE_INVALID,
                            "未指定 problem_id 时禁止单传 asking_field"
                    );
                }
            }
            validateQuestionTextLayer2(questionText);
            validateAnswerTextLayer2(answerText);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            if (fakeAiScript == null) {
                throw new RunException(RunErrorCode.FAKE_AI_SCRIPT_INVALID, "fakeAiScript 不能为空");
            }
            return executeAnswerWithImpactStage5(
                    executionId,
                    problemId,
                    askingField,
                    questionText,
                    answerText,
                    effectiveMi,
                    effectivePv,
                    new FakeAiScriptEngine(fakeAiScript)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_WITH_IMPACT, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 编程式 {@code run.answer_with_impact} 入口（支持注入任意 {@link AiInvocationBackend}）。
     */
    public AnswerRunResult answerWithImpactWithBackend(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        Objects.requireNonNull(backend, "backend");
        try {
            requireExecutionIdLexical(executionId);
            if (problemId != null) {
                requireProblemIdLexical(problemId);
            }
            if (askingField != null) {
                requireIdentifierLexical(askingField);
                if (problemId == null) {
                    throw new RunException(
                            RunErrorCode.FORMAT_VALUE_INVALID,
                            "未指定 problem_id 时禁止单传 asking_field"
                    );
                }
            }
            validateQuestionTextLayer2(questionText);
            validateAnswerTextLayer2(answerText);
            String effectiveMi = validateModelInstanceLayer2(modelInstance);
            String effectivePv = validatePromptVersionLayer2(promptVersion);
            return executeAnswerWithImpactStage5(
                    executionId,
                    problemId,
                    askingField,
                    questionText,
                    answerText,
                    effectiveMi,
                    effectivePv,
                    backend
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_ANSWER_WITH_IMPACT, ex.errorCode());
            throw ex;
        }
    }

    // ==================== 步骤 6.4 暂缺字段与暂缓校验人工确认结束入口 ====================

    /**
     * 当前执行满足“全树无待处理/待引导/受阻、已完成终态还原检查、无未结有效问题且存在至少 1 个暂缺字段”时，
     * 待人工确认的暂缺字段位置与暂缓校验定义位置规范序快照。
     */
    public record PendingMissingConfirmation(List<String> missingFields, List<String> deferredChecks) {
        public PendingMissingConfirmation {
            missingFields = List.copyOf(Objects.requireNonNull(missingFields, "missingFields"));
            deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        }
    }

    private static final Set<String> STATIC_STAGE5_VALUE_KINDS = Set.of(
            "内置值类型",
            "静态复合类型",
            "引用"
    );

    /**
     * 验证台内核入口：在零 AI 调用、零模型依赖的前提下对处于待确认暂缺收敛态的执行做出人工确认（{@code "确认完成"} 或 {@code "放弃"}）
     *（对应 {@code run.confirm_missing_temp}，受 12 项白名单 {@link RunErrorCode#CONFIRM_MISSING_TEMP_ALLOWED} 机械守卫）。
     */
    public ConfirmMissingTempResult confirmMissingTemp(
            String executionId,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks
    ) {
        try {
            validateConfirmMissingTempLayer2Args(
                    executionId,
                    decision,
                    expectedMissingFields,
                    expectedDeferredChecks
            );
            return executeConfirmMissingTempStage5(
                    executionId,
                    decision,
                    List.copyOf(expectedMissingFields),
                    List.copyOf(expectedDeferredChecks)
            );
        } catch (RunException ex) {
            RunErrorCode.requireAllowed(RunErrorCode.CAP_CONFIRM_MISSING_TEMP, ex.errorCode());
            throw ex;
        }
    }

    /**
     * 在同一只读快照连接上判定目标执行当前是否满足待人工确认暂缺的充要条件，并单源计算规范序
     * {@link PendingMissingConfirmation}（任何前置条件不满足均平稳返回 {@link Optional#empty()}，不向只读查询抛业务异常）。
     */
    public Optional<PendingMissingConfirmation> computePendingMissingConfirmationOnConnection(
            Connection conn,
            long executionRowId,
            String executionId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            return Optional.empty();
        }
        Optional<ExecutionMetadataRow> metaOpt = LinkRuntimeService.queryExecutionMetadataByIdent(conn, executionId);
        if (metaOpt.isEmpty()) {
            return Optional.empty();
        }
        ExecutionMetadataRow meta = metaOpt.get();
        if (meta.record().status() != ExecutionStatus.RUNNING || !meta.hasPlan()) {
            return Optional.empty();
        }

        final StoredPlanSnapshotRow storedPlan;
        try {
            storedPlan = LinkRuntimeService.queryStoredPlanSnapshotByIdent(conn, executionId);
        } catch (LinkException ex) {
            return Optional.empty();
        }
        JsonNode dynamicSlots = storedPlan.plan().path("dynamic_slots");
        if (dynamicSlots.isArray() && !dynamicSlots.isEmpty()) {
            return Optional.empty();
        }

        final PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());
        for (TypePlanEntry tp : planIndex.typePlansByType().values()) {
            for (FieldPlanEntry fp : tp.fields()) {
                if (!STATIC_STAGE5_VALUE_KINDS.contains(fp.valueKind())) {
                    return Optional.empty();
                }
            }
        }

        try {
            ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                    conn,
                    executionRowId,
                    meta.record(),
                    planIndex,
                    srcService,
                    instService,
                    probService
            );
            List<InstanceSnapshot> activeRoots = ctx.findActiveRootInstances();
            if (activeRoots.size() != 1) {
                return Optional.empty();
            }
            InstanceSnapshot activeRoot = activeRoots.get(0);
            TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
            if (rootTp == null || !rootTp.params().isEmpty()) {
                return Optional.empty();
            }

            List<InstanceSnapshot> activePostorder = collectActiveBusinessPostorder(ctx);
            ReconCoordinator reconCoordinator = new ReconCoordinator(unitService);
            for (InstanceSnapshot inst : activePostorder) {
                for (FieldStateSnapshot f : inst.fields()) {
                    FieldStatus st = f.status();
                    if (st == FieldStatus.PENDING
                            || st == FieldStatus.AWAITING_GUIDE
                            || st == FieldStatus.BLOCKED) {
                        return Optional.empty();
                    }
                }
                if (!reconCoordinator.hasCompletedTerminalReconstruct(ctx, inst)) {
                    return Optional.empty();
                }
            }

            if (hasUnresolvedEffectiveProblem(ctx.queryProblems())) {
                return Optional.empty();
            }

            List<InstanceSnapshot> activePreorder = collectActiveBusinessPreorder(ctx);
            MissingAndDeferredSummary summary = collectActiveMissingFieldsAndDeferredChecks(ctx, activePreorder);
            if (summary.missingFields().isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new PendingMissingConfirmation(
                    summary.missingFields(),
                    summary.deferredChecks()
            ));
        } catch (StateRejectedException ex) {
            return Optional.empty();
        }
    }

    // ==================== 步骤 5.9 单连接三阶段守卫与同连接结果读取入口 ====================

    /**
     * 阶段 5 单连接写事务内的三阶段纯内核守卫接口（零 Spring / 上层业务依赖，消除外层预检连接与内层事务连接重入
     * {@code run_execution} 主键 {@code FOR UPDATE} 的双连接自死锁）：
     * <ol>
     *   <li>{@link #verifyExpectedCurrent}：紧随按主键 {@code FOR UPDATE} 锁定 {@code run_execution} 后立即核对确认依据，
     *       严格先于 {@code run_plan} 存在性与执行状态核对；</li>
     *   <li>{@link #verifyPlanSupported}：紧随 {@code run_plan} 存在性与执行状态核对通过后立即核对阶段 7 动态类型支持性，
     *       严格先于入口参数/存活根实例与 {@code materials} 核对；</li>
     *   <li>{@link #resolveModelProvider}：在全部计划、参数、根实例及 {@code materials} 核对通过后最后执行，
     *       解析并校验真实可用模型实例，严格早于登记 {@code raw_docs} 或流转运行状态。</li>
     * </ol>
     */
    public interface Stage5LockedGuard {
        void verifyExpectedCurrent(ExecutionMetadataRow lockedMeta) throws SQLException;

        void verifyPlanSupported(StoredPlanSnapshotRow storedPlan, PlanSnapshotIndex planIndex) throws SQLException;

        ResolvedModelProvider resolveModelProvider(Connection conn) throws SQLException;
    }

    /**
     * 在阶段 5 单连接写事务正常收敛后、{@code commit()} 之前，于同一 {@link Connection} 上构造最终返回视图的通用读取回调。
     */
    @FunctionalInterface
    public interface LockedOutcomeReader<R, T> {
        T read(Connection conn, long lockedExecRowId, R result) throws SQLException;
    }

    /**
     * 在阶段 5 单连接写事务正常收敛后、{@code commit()} 之前，于同一 {@link Connection} 上构造最终返回视图的读取回调。
     */
    @FunctionalInterface
    public interface LockedResultReader<T> extends LockedOutcomeReader<RunExecuteResult, T> {
        @Override
        T read(Connection conn, long lockedExecRowId, RunExecuteResult result) throws SQLException;
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入三阶段守卫启动阶段 5 执行，并在提交前通过 {@code resultReader} 同连接读取运行态快照。
     */
    public <T> T executeStartStage5WithGuard(
            String executionId,
            List<RawDocInput> rawDocs,
            List<String> materials,
            String promptVersion,
            Stage5LockedGuard guard,
            AiInvocationBackend backend,
            LockedResultReader<T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(resultReader, "resultReader");
        requireExecutionIdLexical(executionId);
        if (rawDocs == null && materials == null) {
            throw new RunException(RunErrorCode.FORMAT_KEY_MISSING, "raw_docs 与 materials 必须二选一提供");
        }
        if (rawDocs != null && materials != null) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs 与 materials 互斥，不能同时提供");
        }
        final List<RawDocInput> safeRawDocs;
        final List<String> safeMaterials;
        final List<MaterialPosition> parsedMaterials;
        if (rawDocs != null) {
            validateRawDocsLayer2(rawDocs);
            safeRawDocs = List.copyOf(rawDocs);
            safeMaterials = null;
            parsedMaterials = null;
        } else {
            parsedMaterials = validateMaterialsLayer2(materials);
            safeMaterials = List.copyOf(materials);
            safeRawDocs = null;
        }
        String effectivePv = validatePromptVersionLayer2(promptVersion);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            // 第 3 层 ②：确认依据 expected_current 比对（严格先于 run_plan 与状态核对）
            guard.verifyExpectedCurrent(lockedMeta);

            // 第 3 层 ③：run_plan 快照存在性核对
            StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
            PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());

            // 第 3 层 ④：执行状态必须为已就绪（PLANNED）
            if (lockedMeta.record().status() != ExecutionStatus.PLANNED) {
                throw new RunException(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        "仅处于 '已就绪' 的执行允许启动，当前状态为 "
                                + lockedMeta.record().status().label() + ": " + executionId
                );
            }

            // 第 3 层 ⑤：阶段 7 未实现动态类型前置保护
            guard.verifyPlanSupported(storedPlan, planIndex);

            // 第 3 层 ⑥：入口类型不含未绑定依据参数
            TypePlanEntry entryTp = planIndex.typePlan(planIndex.entryType());
            if (entryTp == null) {
                throw new StateRejectedException(
                        "执行计划缺少 entry_type 对应的 type_plan: " + planIndex.entryType()
                );
            }
            if (!entryTp.params().isEmpty()) {
                throw new RunException(
                        RunErrorCode.ENTRY_PARAMS_UNBOUND,
                        "单环节启动不支持带未绑定依据参数的入口类型: " + planIndex.entryType()
                );
            }

            // 第 3 层 ⑦：materials 分支核对文档存在性与码点边界（严格先于模型解析）
            if (parsedMaterials != null) {
                validateTopMaterialsOnConnection(conn, lockedExecRowId, parsedMaterials);
            }

            // 第 3 层 ⑧：真实模型实例解析与通道可用性核对（在登记 raw_docs 或写实例前执行）
            ResolvedModelProvider resolvedProvider = Objects.requireNonNull(
                    guard.resolveModelProvider(conn),
                    "guard.resolveModelProvider 返回了 null"
            );

            List<String> rootMaterials;
            if (parsedMaterials != null) {
                rootMaterials = safeMaterials;
            } else {
                rootMaterials = new ArrayList<>(safeRawDocs.size());
                for (RawDocInput docInput : safeRawDocs) {
                    MaterialDocRecord registered = registerRawDocOnConnection(
                            conn, lockedExecRowId, executionId, docInput
                    );
                    rootMaterials.add(registered.doc());
                }
            }

            ExecutionRecord runningExec = LinkRuntimeService.markExecutionRunningOnConnection(
                    conn, lockedExecRowId, executionId
            );
            createRootOnConnectionTranslatingError(
                    conn, lockedExecRowId, executionId, rootMaterials
            );

            ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                    conn,
                    lockedExecRowId,
                    runningExec,
                    planIndex,
                    srcService,
                    instService,
                    probService
            );
            Stage5ExecutionEngine engine = new Stage5ExecutionEngine(
                    ctx,
                    unitService,
                    resolvedProvider.instanceKey(),
                    effectivePv,
                    resolvedProvider,
                    backend,
                    false
            );
            RunExecuteResult execResult = engine.runToCompletionOrPause();
            return resultReader.read(conn, lockedExecRowId, execResult);
        });
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入三阶段守卫增量恢复阶段 5 执行，并在提交前通过 {@code resultReader} 同连接读取运行态快照。
     */
    public <T> T executeResumeStage5WithGuard(
            String executionId,
            String promptVersion,
            Stage5LockedGuard guard,
            AiInvocationBackend backend,
            LockedResultReader<T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(resultReader, "resultReader");
        requireExecutionIdLexical(executionId);
        String effectivePv = validatePromptVersionLayer2(promptVersion);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            // 第 3 层 ②：确认依据 expected_current 比对（严格先于 run_plan 与状态核对）
            guard.verifyExpectedCurrent(lockedMeta);

            // 第 3 层 ③：run_plan 快照存在性核对
            StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
            PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());

            // 第 3 层 ④：执行状态必须为执行中（RUNNING）
            if (lockedMeta.record().status() != ExecutionStatus.RUNNING) {
                throw new RunException(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        "仅处于 '执行中' 的执行允许继续推进，当前状态为 "
                                + lockedMeta.record().status().label() + ": " + executionId
                );
            }

            // 第 3 层 ⑤：阶段 7 未实现动态类型前置保护
            guard.verifyPlanSupported(storedPlan, planIndex);

            // 第 3 层 ⑥：存在未作废的存活根实例，且入口类型不含未绑定依据参数
            ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                    conn,
                    lockedExecRowId,
                    lockedMeta.record(),
                    planIndex,
                    srcService,
                    instService,
                    probService
            );
            InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
            if (activeRoot == null) {
                throw new RunException(
                        RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                        "当前执行不存在未作废的存活根实例: " + executionId
                );
            }
            TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
            if (rootTp == null) {
                throw new StateRejectedException(
                        "活跃根实例 " + activeRoot.instanceId() + " 类型与执行计划不匹配: " + activeRoot.type()
                );
            }
            if (!rootTp.params().isEmpty()) {
                throw new RunException(
                        RunErrorCode.ENTRY_PARAMS_UNBOUND,
                        "单环节继续执行不支持带未绑定依据参数的入口类型: " + activeRoot.type()
                );
            }

            // 第 3 层 ⑦：真实模型实例解析与通道可用性核对
            ResolvedModelProvider resolvedProvider = Objects.requireNonNull(
                    guard.resolveModelProvider(conn),
                    "guard.resolveModelProvider 返回了 null"
            );

            RunExecuteResult execResult = runResumeEngineAndSettleDanglingVoidedProblems(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedProvider.instanceKey(),
                    effectivePv,
                    resolvedProvider,
                    backend
            );
            return resultReader.read(conn, lockedExecRowId, execResult);
        });
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入三阶段守卫生成队首引导问题（业务表零写入，仅提交 {@code ai_cache}/{@code ai_call_log}），
     * 并在提交前通过 {@code resultReader} 同连接读取运行态快照（供步骤 6.2 业务 HTTP {@code POST /api/executions/guide-question} 复用）。
     */
    public <T> T executeGuideQuestionStage5WithGuard(
            String executionId,
            String promptVersion,
            Stage5LockedGuard guard,
            AiInvocationBackend backend,
            LockedOutcomeReader<GuideQuestionResult, T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(resultReader, "resultReader");
        requireExecutionIdLexical(executionId);
        String effectivePv = validatePromptVersionLayer2(promptVersion);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithGuard(
                    conn, lockedExecRowId, lockedMeta, executionId, guard
            );

            // 严格先于真实模型可用性检查定位首项待引导问题
            SelectedGuideTarget selected = GuideTargetSelector.selectNextAwaitingGuideTarget(ctx);
            if (selected == null) {
                throw new RunException(
                        RunErrorCode.NO_GUIDANCE_PENDING,
                        "当前执行活跃实例树不存在待引导问题: " + executionId
                );
            }

            ResolvedModelProvider resolvedProvider = Objects.requireNonNull(
                    guard.resolveModelProvider(conn),
                    "guard.resolveModelProvider 返回了 null"
            );

            GuideQuestionResult guideResult = unitService.invokeGuideQuestionOnSelectedTarget(
                    ctx,
                    selected,
                    null,
                    resolvedProvider.instanceKey(),
                    effectivePv,
                    resolvedProvider,
                    backend
            );
            return resultReader.read(conn, lockedExecRowId, guideResult);
        });
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入三阶段守卫执行用户补充回答默认本实例重新生成，
     * 并在提交前通过 {@code resultReader} 同连接读取运行态快照（供步骤 6.2 业务 HTTP {@code POST /api/executions/answer} 复用）。
     */
    public <T> T executeAnswerLocalStage5WithGuard(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String promptVersion,
            Stage5LockedGuard guard,
            AiInvocationBackend backend,
            LockedOutcomeReader<AnswerRunResult, T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(resultReader, "resultReader");
        requireExecutionIdLexical(executionId);
        if (problemId != null) {
            requireProblemIdLexical(problemId);
        }
        if (askingField != null) {
            requireIdentifierLexical(askingField);
            if (problemId == null) {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "未指定 problem_id 时禁止单传 asking_field"
                );
            }
        }
        validateQuestionTextLayer2(questionText);
        validateAnswerTextLayer2(answerText);
        String effectivePv = validatePromptVersionLayer2(promptVersion);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithGuard(
                    conn, lockedExecRowId, lockedMeta, executionId, guard
            );
            ResolvedAnswerTarget resolvedTarget = resolveAnswerTargetLayer3(
                    conn, lockedExecRowId, ctx, problemId, askingField
            );
            ResolvedModelProvider resolvedProvider = Objects.requireNonNull(
                    guard.resolveModelProvider(conn),
                    "guard.resolveModelProvider 返回了 null"
            );
            AnswerRunResult answerResult = runAnswerLocalCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedTarget,
                    questionText,
                    answerText,
                    resolvedProvider.instanceKey(),
                    effectivePv,
                    resolvedProvider,
                    backend
            );
            return resultReader.read(conn, lockedExecRowId, answerResult);
        });
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入三阶段守卫执行用户补充回答影响范围判定与从判定起点向下重新生成，
     * 并在提交前通过 {@code resultReader} 同连接读取运行态快照（供步骤 6.3–6.4 业务 HTTP {@code POST /api/executions/answer} 复用）。
     */
    public <T> T executeAnswerWithImpactStage5WithGuard(
            String executionId,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String promptVersion,
            Stage5LockedGuard guard,
            AiInvocationBackend backend,
            LockedOutcomeReader<AnswerRunResult, T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(resultReader, "resultReader");
        requireExecutionIdLexical(executionId);
        if (problemId != null) {
            requireProblemIdLexical(problemId);
        }
        if (askingField != null) {
            requireIdentifierLexical(askingField);
            if (problemId == null) {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "未指定 problem_id 时禁止单传 asking_field"
                );
            }
        }
        validateQuestionTextLayer2(questionText);
        validateAnswerTextLayer2(answerText);
        String effectivePv = validatePromptVersionLayer2(promptVersion);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithGuard(
                    conn, lockedExecRowId, lockedMeta, executionId, guard
            );
            ResolvedAnswerTarget resolvedTarget = resolveAnswerTargetLayer3(
                    conn, lockedExecRowId, ctx, problemId, askingField
            );
            ResolvedModelProvider resolvedProvider = Objects.requireNonNull(
                    guard.resolveModelProvider(conn),
                    "guard.resolveModelProvider 返回了 null"
            );
            AnswerRunResult answerResult = runAnswerWithImpactCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedTarget,
                    questionText,
                    answerText,
                    resolvedProvider.instanceKey(),
                    effectivePv,
                    resolvedProvider,
                    backend
            );
            return resultReader.read(conn, lockedExecRowId, answerResult);
        });
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入三阶段守卫执行待引导问题整单记为暂缺与不动点级联，
     * 并在提交前通过 {@code resultReader} 同连接读取运行态快照（供步骤 6.2 业务 HTTP {@code POST /api/executions/mark-missing-temp} 复用）。
     */
    public <T> T executeMarkMissingTempStage5WithGuard(
            String executionId,
            String problemId,
            String providedBy,
            String provideWhen,
            String promptVersion,
            Stage5LockedGuard guard,
            AiInvocationBackend backend,
            LockedOutcomeReader<MarkMissingTempResult, T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(resultReader, "resultReader");
        requireExecutionIdLexical(executionId);
        if (problemId != null) {
            requireProblemIdLexical(problemId);
        }
        validateMissingMetaLayer2(providedBy, provideWhen);
        String effectivePv = validatePromptVersionLayer2(promptVersion);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithGuard(
                    conn, lockedExecRowId, lockedMeta, executionId, guard
            );
            ResolvedMissingTempTarget resolvedTarget = resolveMissingTempTargetLayer3(ctx, problemId);
            ResolvedModelProvider resolvedProvider = Objects.requireNonNull(
                    guard.resolveModelProvider(conn),
                    "guard.resolveModelProvider 返回了 null"
            );
            checkMissingMetaColumnWidthOrThrow(providedBy, provideWhen);

            MarkMissingTempResult missingResult = runMarkMissingTempCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedTarget,
                    providedBy,
                    provideWhen,
                    resolvedProvider.instanceKey(),
                    effectivePv,
                    resolvedProvider,
                    backend
            );
            return resultReader.read(conn, lockedExecRowId, missingResult);
        });
    }

    /**
     * 在单条显式写事务 {@link Connection} 上嵌入业务前置守卫执行暂缺字段与暂缓校验人工确认结束
     *（**不调用** {@link Stage5LockedGuard#resolveModelProvider}，零 AI 模型依赖），
     * 并在提交前通过 {@code resultReader} 同连接读取运行态快照（供步骤 6.4 业务 HTTP {@code POST /api/executions/confirm-missing-temp} 复用）。
     */
    public <T> T executeConfirmMissingTempStage5WithGuard(
            String executionId,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks,
            Stage5LockedGuard guard,
            LockedOutcomeReader<ConfirmMissingTempResult, T> resultReader
    ) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(resultReader, "resultReader");
        validateConfirmMissingTempLayer2Args(
                executionId,
                decision,
                expectedMissingFields,
                expectedDeferredChecks
        );
        List<String> safeMissing = List.copyOf(expectedMissingFields);
        List<String> safeDeferred = List.copyOf(expectedDeferredChecks);

        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithGuard(
                    conn, lockedExecRowId, lockedMeta, executionId, guard
            );
            ConfirmMissingTempResult confirmResult = runConfirmMissingTempCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    decision,
                    safeMissing,
                    safeDeferred
            );
            return resultReader.read(conn, lockedExecRowId, confirmResult);
        });
    }

    private ExecutionScheduleContext prepareRunningStage5ContextWithGuard(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String executionId,
            Stage5LockedGuard guard
    ) throws SQLException {
        guard.verifyExpectedCurrent(lockedMeta);
        StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
        PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());
        if (lockedMeta.record().status() != ExecutionStatus.RUNNING) {
            throw new RunException(
                    RunErrorCode.EXECUTION_STATE_INVALID,
                    "仅处于 '执行中' 的执行允许执行该操作，当前状态为 "
                            + lockedMeta.record().status().label() + ": " + executionId
            );
        }
        guard.verifyPlanSupported(storedPlan, planIndex);
        ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                conn,
                lockedExecRowId,
                lockedMeta.record(),
                planIndex,
                srcService,
                instService,
                probService
        );
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            throw new RunException(
                    RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                    "当前执行不存在未作废的存活根实例: " + executionId
            );
        }
        TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
        if (rootTp == null) {
            throw new StateRejectedException(
                    "活跃根实例 " + activeRoot.instanceId() + " 类型与执行计划不匹配: " + activeRoot.type()
            );
        }
        if (!rootTp.params().isEmpty()) {
            throw new RunException(
                    RunErrorCode.ENTRY_PARAMS_UNBOUND,
                    "单环节执行不支持带未绑定依据参数的入口类型: " + activeRoot.type()
            );
        }
        return ctx;
    }

    // ==================== 单连接显式事务（主键 FOR UPDATE + 共享账本锁）核心实现 ====================

    @FunctionalInterface
    private interface LockedStage5Work<T> {
        T execute(Connection conn, long lockedExecRowId, ExecutionMetadataRow lockedMeta)
                throws SQLException;
    }

    private RunExecuteResult executeStartStage5(
            String executionId,
            List<RawDocInput> rawDocs,
            List<String> rawMaterials,
            List<MaterialPosition> parsedMaterials,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleStage5Transaction(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            // 第 3 层 ②：PLAN_NOT_FOUND 严格先于 EXECUTION_STATE_INVALID
            StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
            PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());

            // 第 3 层 ③：执行状态必须为已就绪（PLANNED）
            if (lockedMeta.record().status() != ExecutionStatus.PLANNED) {
                throw new RunException(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        "仅处于 '已就绪' 的执行允许启动，当前状态为 "
                                + lockedMeta.record().status().label() + ": " + executionId
                );
            }

            // 第 3 层 ④：入口类型不含未绑定依据参数
            TypePlanEntry entryTp = planIndex.typePlan(planIndex.entryType());
            if (entryTp == null) {
                throw new StateRejectedException(
                        "执行计划缺少 entry_type 对应的 type_plan: " + planIndex.entryType()
                );
            }
            if (!entryTp.params().isEmpty()) {
                throw new RunException(
                        RunErrorCode.ENTRY_PARAMS_UNBOUND,
                        "单环节启动不支持带未绑定依据参数的入口类型: " + planIndex.entryType()
                );
            }

            // 第 3 层 ⑤：materials 分支先核对文档存在性与码点边界（严格先于模型启用核对）
            if (parsedMaterials != null) {
                validateTopMaterialsOnConnection(conn, lockedExecRowId, parsedMaterials);
            }

            // 第 3 层 ⑥：在登记 raw_docs 前核对模型实例存在且已启用（失败零残留回滚）
            ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

            List<String> rootMaterials;
            if (parsedMaterials != null) {
                rootMaterials = rawMaterials;
            } else {
                rootMaterials = new ArrayList<>(rawDocs.size());
                for (RawDocInput docInput : rawDocs) {
                    MaterialDocRecord registered = registerRawDocOnConnection(
                            conn, lockedExecRowId, executionId, docInput
                    );
                    rootMaterials.add(registered.doc());
                }
            }

            ExecutionRecord runningExec = LinkRuntimeService.markExecutionRunningOnConnection(
                    conn, lockedExecRowId, executionId
            );
            createRootOnConnectionTranslatingError(
                    conn, lockedExecRowId, executionId, rootMaterials
            );

            ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                    conn,
                    lockedExecRowId,
                    runningExec,
                    planIndex,
                    srcService,
                    instService,
                    probService
            );
            Stage5ExecutionEngine engine = new Stage5ExecutionEngine(
                    ctx,
                    unitService,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend,
                    false
            );
            return engine.runToCompletionOrPause();
        });
    }

    private RunExecuteResult executeResumeStage5(
            String executionId,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleStage5Transaction(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            // 第 3 层 ②：PLAN_NOT_FOUND 严格先于 EXECUTION_STATE_INVALID
            StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
            PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());

            // 第 3 层 ③：执行状态必须为执行中（RUNNING），严格先于 ROOT_INSTANCE_NOT_FOUND 与 MODEL_INSTANCE_*
            if (lockedMeta.record().status() != ExecutionStatus.RUNNING) {
                throw new RunException(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        "仅处于 '执行中' 的执行允许继续推进，当前状态为 "
                                + lockedMeta.record().status().label() + ": " + executionId
                );
            }

            // 第 3 层 ④：存在未作废的存活根实例，且入口类型不含未绑定依据参数
            ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                    conn,
                    lockedExecRowId,
                    lockedMeta.record(),
                    planIndex,
                    srcService,
                    instService,
                    probService
            );
            InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
            if (activeRoot == null) {
                throw new RunException(
                        RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                        "当前执行不存在未作废的存活根实例: " + executionId
                );
            }
            TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
            if (rootTp == null || !rootTp.params().isEmpty()) {
                throw new StateRejectedException(
                        "活跃根实例 " + activeRoot.instanceId() + " 类型与执行计划不匹配或入口含未绑定参数"
                );
            }

            // 第 3 层 ⑤：核对模型实例存在且已启用
            ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);

            return runResumeEngineAndSettleDanglingVoidedProblems(
                    conn,
                    lockedExecRowId,
                    ctx,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend
            );
        });
    }

    private RunExecuteResult runResumeEngineAndSettleDanglingVoidedProblems(
            Connection conn,
            long lockedExecRowId,
            ExecutionScheduleContext ctx,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider resolvedProvider,
            AiInvocationBackend backend
    ) throws SQLException {
        List<DanglingVoidedUserProblem> danglingVoidedProblems =
                findDanglingVoidedUserProblemsBeforeResume(ctx);
        int prevProbCount = ctx.queryProblems().size();

        Stage5ExecutionEngine engine = new Stage5ExecutionEngine(
                ctx,
                unitService,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend,
                true
        );
        engine.runPhasesWithoutFinalizing();

        if (!danglingVoidedProblems.isEmpty()) {
            settleDanglingVoidedUserProblemsAfterResume(ctx, danglingVoidedProblems, prevProbCount);
        }
        engine.finalizeExecutionEnding64();
        InstanceSnapshot latestRoot = Objects.requireNonNull(
                ctx.findActiveRootInstance(),
                "继续执行完成后未找到存活根实例: " + ctx.executionId()
        );
        return new RunExecuteResult(
                ctx.execution(),
                latestRoot.instanceId(),
                InstanceSentenceRenderer.renderCompositeInstance(ctx, latestRoot.instanceId()),
                ctx.queryAllCompositesOrdered(),
                ctx.queryProblems(),
                RunUnassignedRepository.querySnapshotsOfExecutionOrdered(conn, lockedExecRowId)
        );
    }

    private AnswerRunResult executeAnswerLocalStage5(
            String executionId,
            String explicitProblemId,
            String explicitAskingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithoutGuard(
                    conn, lockedExecRowId, lockedMeta, executionId
            );
            ResolvedAnswerTarget resolvedTarget = resolveAnswerTargetLayer3(
                    conn, lockedExecRowId, ctx, explicitProblemId, explicitAskingField
            );
            ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);
            return runAnswerLocalCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedTarget,
                    questionText,
                    answerText,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend
            );
        });
    }

    private AnswerRunResult executeAnswerWithImpactStage5(
            String executionId,
            String explicitProblemId,
            String explicitAskingField,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithoutGuard(
                    conn, lockedExecRowId, lockedMeta, executionId
            );
            ResolvedAnswerTarget resolvedTarget = resolveAnswerTargetLayer3(
                    conn, lockedExecRowId, ctx, explicitProblemId, explicitAskingField
            );
            ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);
            return runAnswerWithImpactCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedTarget,
                    questionText,
                    answerText,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend
            );
        });
    }

    private MarkMissingTempResult executeMarkMissingTempStage5(
            String executionId,
            String explicitProblemId,
            String providedBy,
            String provideWhen,
            String modelInstance,
            String promptVersion,
            AiInvocationBackend backend
    ) {
        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithoutGuard(
                    conn, lockedExecRowId, lockedMeta, executionId
            );
            ResolvedMissingTempTarget resolvedTarget = resolveMissingTempTargetLayer3(ctx, explicitProblemId);
            ResolvedModelProvider resolvedProvider = resolveEnabledModelOrThrowLayer3(conn, modelInstance);
            checkMissingMetaColumnWidthOrThrow(providedBy, provideWhen);
            return runMarkMissingTempCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    resolvedTarget,
                    providedBy,
                    provideWhen,
                    modelInstance,
                    promptVersion,
                    resolvedProvider,
                    backend
            );
        });
    }

    private ExecutionScheduleContext prepareRunningStage5ContextWithoutGuard(
            Connection conn,
            long lockedExecRowId,
            ExecutionMetadataRow lockedMeta,
            String executionId
    ) throws SQLException {
        StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
        PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());
        if (lockedMeta.record().status() != ExecutionStatus.RUNNING) {
            throw new RunException(
                    RunErrorCode.EXECUTION_STATE_INVALID,
                    "仅处于 '执行中' 的执行允许继续推进，当前状态为 "
                            + lockedMeta.record().status().label() + ": " + executionId
            );
        }
        ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                conn,
                lockedExecRowId,
                lockedMeta.record(),
                planIndex,
                srcService,
                instService,
                probService
        );
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            throw new RunException(
                    RunErrorCode.ROOT_INSTANCE_NOT_FOUND,
                    "当前执行不存在未作废的存活根实例: " + executionId
            );
        }
        TypePlanEntry rootTp = planIndex.typePlan(activeRoot.type());
        if (rootTp == null || !rootTp.params().isEmpty()) {
            throw new StateRejectedException(
                    "活跃根实例 " + activeRoot.instanceId() + " 类型与执行计划不匹配或入口含未绑定参数"
            );
        }
        return ctx;
    }

    private record ResolvedAnswerTarget(
            ProblemSnapshot problem,
            InstanceSnapshot askingInstance,
            String askingField
    ) {
    }

    private record ResolvedMissingTempTarget(
            ProblemSnapshot problem,
            InstanceSnapshot hostInstance,
            List<String> targetFields
    ) {
    }

    private static ResolvedAnswerTarget resolveAnswerTargetLayer3(
            Connection conn,
            long lockedExecRowId,
            ExecutionScheduleContext ctx,
            String explicitProblemId,
            String explicitAskingField
    ) throws SQLException {
        final ProblemSnapshot pOrig;
        final InstanceSnapshot askingInst;
        final String chosenAf;

        if (explicitProblemId == null) {
            SelectedGuideTarget selected = GuideTargetSelector.selectNextAwaitingGuideTarget(ctx);
            if (selected == null) {
                throw new RunException(
                        RunErrorCode.NO_GUIDANCE_PENDING,
                        "当前执行活跃实例树不存在待引导问题: " + ctx.executionId()
                );
            }
            pOrig = selected.problem();
            askingInst = selected.hostInstance();
            chosenAf = selected.askingField();
        } else {
            ProblemSnapshot foundProb = findProblemInExecution(ctx, explicitProblemId);
            if (foundProb == null) {
                throw new RunException(
                        RunErrorCode.PROBLEM_NOT_FOUND,
                        "本执行中未找到问题记录: " + explicitProblemId
                );
            }
            pOrig = foundProb;
            AwaitingGuideProblemInfo pInfo = GuideTargetSelector.resolveAwaitingGuideProblemInfo(
                    ctx, explicitProblemId
            );
            if (pInfo == null) {
                throw new RunException(
                        RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                        "目标问题当前不处于活跃待引导状态: " + explicitProblemId
                );
            }
            askingInst = pInfo.hostInstance();
            TypePlanEntry askTp = Objects.requireNonNull(ctx.planIndex().typePlan(askingInst.type()));
            if (explicitAskingField != null) {
                if (!askTp.fieldOrder().contains(explicitAskingField)) {
                    throw new RunException(
                            RunErrorCode.FIELD_NOT_DECLARED,
                            "提问实例类型 " + askingInst.type() + " 未声明字段: " + explicitAskingField
                    );
                }
                if (!pInfo.fields().contains(explicitAskingField)) {
                    throw new RunException(
                            RunErrorCode.FORMAT_VALUE_INVALID,
                            "字段 " + explicitAskingField + " 不属于问题 " + explicitProblemId + " 的待引导字段集合"
                    );
                }
                chosenAf = explicitAskingField;
            } else {
                List<AnnotationRowSnapshot> execAnns = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                        conn, lockedExecRowId
                );
                chosenAf = GuideTargetSelector.selectFieldAndHistoryForProblem(
                                ctx.queryProblems(),
                                execAnns,
                                pOrig,
                                pInfo.fields()
                        )
                        .askingField();
            }
        }

        if (chosenAf.length() > RunAnnotationRepository.MAX_ASKING_FIELD_IDENT_LENGTH) {
            throw new RunException(
                    RunErrorCode.STORAGE_CONFLICT,
                    "asking_field 超过 128 列宽上限: " + chosenAf.length()
            );
        }
        return new ResolvedAnswerTarget(pOrig, askingInst, chosenAf);
    }

    private static ResolvedMissingTempTarget resolveMissingTempTargetLayer3(
            ExecutionScheduleContext ctx,
            String explicitProblemId
    ) throws SQLException {
        if (explicitProblemId == null) {
            SelectedGuideTarget selected = GuideTargetSelector.selectNextAwaitingGuideTarget(ctx);
            if (selected == null) {
                throw new RunException(
                        RunErrorCode.NO_GUIDANCE_PENDING,
                        "当前执行活跃实例树不存在待引导问题: " + ctx.executionId()
                );
            }
            return new ResolvedMissingTempTarget(
                    selected.problem(),
                    selected.hostInstance(),
                    selected.fields()
            );
        }

        ProblemSnapshot pTarget = findProblemInExecution(ctx, explicitProblemId);
        if (pTarget == null) {
            throw new RunException(
                    RunErrorCode.PROBLEM_NOT_FOUND,
                    "本执行中未找到问题记录: " + explicitProblemId
            );
        }
        AwaitingGuideProblemInfo pInfo = GuideTargetSelector.resolveAwaitingGuideProblemInfo(ctx, explicitProblemId);
        if (pInfo == null) {
            throw new RunException(
                    RunErrorCode.PROBLEM_NOT_AWAITING_GUIDE,
                    "目标问题当前不处于活跃待引导状态: " + explicitProblemId
            );
        }
        return new ResolvedMissingTempTarget(pTarget, pInfo.hostInstance(), pInfo.fields());
    }

    private AnswerRunResult runAnswerLocalCoreOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionScheduleContext ctx,
            ResolvedAnswerTarget target,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider resolvedProvider,
            AiInvocationBackend backend
    ) throws SQLException {
        String executionId = ctx.executionId();
        ProblemSnapshot pOrig = target.problem();
        InstanceSnapshot askingInst = target.askingInstance();
        String chosenAf = target.askingField();

        // 1. 记录推进前作废集合、问题总数与活跃待引导问题列表
        Set<String> preVoidedIds = new HashSet<>();
        for (InstanceSnapshot snap : ctx.queryAllCompositesOrdered()) {
            if (snap.voided()) {
                preVoidedIds.add(snap.instanceId());
            }
        }
        int prevProbCount = ctx.queryProblems().size();
        List<AwaitingGuideProblemInfo> preGuideInfos = GuideTargetSelector.listActiveAwaitingGuideProblems(ctx);

        // 2. 登记 "用户补充" 新素材文档并并入提问实例
        MaterialDocRecord registeredDoc = registerRawDocOnConnection(
                conn,
                lockedExecRowId,
                executionId,
                RawDocInput.of(MaterialSourceKind.USER_SUPPLEMENT.label(), answerText)
        );
        String answerDocPos = registeredDoc.doc();
        ctx.appendMaterialOnConnection(
                askingInst.instanceId(),
                answerDocPos,
                InstanceMaterialSource.USER_SUPPLEMENT.label()
        );

        // 3. 初始化增量恢复引擎，从提问实例触发重新生成并推进两阶段收敛
        Stage5ExecutionEngine engine = new Stage5ExecutionEngine(
                ctx,
                unitService,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend,
                true
        );
        engine.seedPreExecutedChecksForResume();

        InstanceSnapshot askingLatest = Objects.requireNonNull(ctx.findComposite(askingInst.instanceId()));
        InstanceSnapshot newStartInst = engine.regenerateInstanceForEngine(
                askingLatest,
                "用户补充回答触发本实例重新生成",
                null,
                null
        );
        engine.runPhase1ToFixedPoint();
        engine.runPhase2ReconstructAndComplete();

        // 4. 两阶段收敛后写入 DEFAULT_LOCAL 人工注解
        long askingInstRowId = queryCompositeInstanceRowId(conn, lockedExecRowId, askingInst.instanceId());
        long newStartRowId = queryCompositeInstanceRowId(conn, lockedExecRowId, newStartInst.instanceId());
        long problemRowId = queryProblemRowId(conn, lockedExecRowId, pOrig.problemNo());
        long materialDocRowId = queryMaterialDocRowId(conn, lockedExecRowId, registeredDoc.docNo());

        AnnotationRowSnapshot annSnap = RunAnnotationRepository.insertOnConnection(
                conn,
                lockedExecRowId,
                executionId,
                askingInstRowId,
                askingInst.instanceId(),
                askingInst.position(),
                chosenAf,
                problemRowId,
                pOrig.problemId(),
                materialDocRowId,
                answerDocPos,
                questionText,
                AnnotationImpactStatus.DEFAULT_LOCAL,
                null,
                null,
                null,
                null,
                null,
                askingInstRowId,
                askingInst.instanceId(),
                newStartRowId,
                newStartInst.instanceId()
        );

        // 5. 按从根向下的结构槽位路径一对一结算被作废子树内全部原未结待引导用户问题，并单次执行三分支结束判定
        settleVoidedSubtreeUserProblems(ctx, pOrig, preGuideInfos, preVoidedIds, prevProbCount);
        engine.finalizeExecutionEnding64();

        InstanceSnapshot activeRoot = Objects.requireNonNull(
                ctx.findActiveRootInstance(),
                "执行收敛后未找到存活根实例: " + executionId
        );
        String renderedRoot = InstanceSentenceRenderer.renderCompositeInstance(ctx, activeRoot.instanceId());
        List<InstanceSnapshot> instancesOut = ctx.queryAllCompositesOrdered();
        List<ProblemSnapshot> problemsOut = ctx.queryProblems();
        List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );
        List<AnnotationRowSnapshot> annotationsOut = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );

        return new AnswerRunResult(
                ctx.execution(),
                annSnap,
                activeRoot.instanceId(),
                renderedRoot,
                instancesOut,
                problemsOut,
                unassignedOut,
                annotationsOut
        );
    }

    private AnswerRunResult runAnswerWithImpactCoreOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionScheduleContext ctx,
            ResolvedAnswerTarget target,
            String questionText,
            String answerText,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider resolvedProvider,
            AiInvocationBackend backend
    ) throws SQLException {
        String executionId = ctx.executionId();
        ProblemSnapshot pOrig = target.problem();
        InstanceSnapshot askingInst = target.askingInstance();
        String chosenAf = target.askingField();

        // 1. 记录推进前作废集合、问题总数与活跃待引导问题列表
        Set<String> preVoidedIds = new HashSet<>();
        for (InstanceSnapshot snap : ctx.queryAllCompositesOrdered()) {
            if (snap.voided()) {
                preVoidedIds.add(snap.instanceId());
            }
        }
        int prevProbCount = ctx.queryProblems().size();
        List<AwaitingGuideProblemInfo> preGuideInfos = GuideTargetSelector.listActiveAwaitingGuideProblems(ctx);

        // 2. 登记 "用户补充" 新素材文档并追加至提问实例
        MaterialDocRecord registeredDoc = registerRawDocOnConnection(
                conn,
                lockedExecRowId,
                executionId,
                RawDocInput.of(MaterialSourceKind.USER_SUPPLEMENT.label(), answerText)
        );
        String answerDocPos = registeredDoc.doc();
        ctx.appendMaterialOnConnection(
                askingInst.instanceId(),
                answerDocPos,
                InstanceMaterialSource.USER_SUPPLEMENT.label()
        );

        // 3. 同源调用 "影响范围判定"（在 [answerDocPos] 单文档内唯一定位依据；调用期 AI 错误提交已登记文档、素材追加与 FAILED 日志，注解零新增）
        InstanceSnapshot askingAfterDoc = Objects.requireNonNull(ctx.findComposite(askingInst.instanceId()));
        ImpactScopeAiOutcome impactAi = unitService.invokeImpactScopeAiOnConnection(
                ctx,
                askingAfterDoc,
                answerDocPos,
                answerText,
                questionText,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend
        );

        // 4. 确定重新生成起点（propagate=true 时若终点祖先已 COMPLETED 先回退 PROCESSING 并将补充文档并入终点素材）
        final InstanceSnapshot regenStartInst;
        final String voidReason;
        final AnnotationImpactStatus impactStatus;
        final InstanceSnapshot targetInst;
        if (impactAi.propagate()) {
            InstanceSnapshot rawTarget = Objects.requireNonNull(impactAi.targetInstance());
            InstanceSnapshot latestTarget = Objects.requireNonNull(ctx.findComposite(rawTarget.instanceId()));
            if (latestTarget.status() == InstanceStatus.COMPLETED) {
                ctx.reopenCompletedInstanceToProcessingOnConnection(latestTarget.instanceId());
                latestTarget = Objects.requireNonNull(ctx.findComposite(latestTarget.instanceId()));
            }
            if (!containsMaterialPosition(latestTarget, answerDocPos)) {
                ctx.appendMaterialOnConnection(
                        latestTarget.instanceId(),
                        answerDocPos,
                        InstanceMaterialSource.USER_SUPPLEMENT.label()
                );
                latestTarget = Objects.requireNonNull(ctx.findComposite(latestTarget.instanceId()));
            }
            targetInst = latestTarget;
            regenStartInst = latestTarget;
            voidReason = "影响范围判定向上传递触发终点祖先重新生成";
            impactStatus = AnnotationImpactStatus.PROPAGATED;
        } else {
            targetInst = null;
            regenStartInst = askingAfterDoc;
            voidReason = "用户补充回答触发本实例重新生成";
            impactStatus = AnnotationImpactStatus.NO_PROPAGATE;
        }

        // 5. 初始化增量恢复引擎，从判定起点重新生成并推进两阶段收敛
        Stage5ExecutionEngine engine = new Stage5ExecutionEngine(
                ctx,
                unitService,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend,
                true
        );
        engine.seedPreExecutedChecksForResume();

        InstanceSnapshot newStartInst = engine.regenerateInstanceForEngine(
                regenStartInst,
                voidReason,
                null,
                null
        );
        engine.runPhase1ToFixedPoint();
        engine.runPhase2ReconstructAndComplete();

        // 6. 两阶段收敛后落表 NO_PROPAGATE 或 PROPAGATED 人工注解（填入新旧起点实例 ID）
        long askingInstRowId = queryCompositeInstanceRowId(conn, lockedExecRowId, askingInst.instanceId());
        long regenStartRowId = impactStatus == AnnotationImpactStatus.PROPAGATED
                ? queryCompositeInstanceRowId(conn, lockedExecRowId, regenStartInst.instanceId())
                : askingInstRowId;
        long newStartRowId = queryCompositeInstanceRowId(conn, lockedExecRowId, newStartInst.instanceId());
        long problemRowId = queryProblemRowId(conn, lockedExecRowId, pOrig.problemNo());
        long materialDocRowId = queryMaterialDocRowId(conn, lockedExecRowId, registeredDoc.docNo());

        Long targetRowId = impactStatus == AnnotationImpactStatus.PROPAGATED ? regenStartRowId : null;
        String targetIdent = impactStatus == AnnotationImpactStatus.PROPAGATED ? targetInst.instanceId() : null;
        String targetPosition = impactStatus == AnnotationImpactStatus.PROPAGATED ? targetInst.position() : null;
        List<String> evidencePositions = impactStatus == AnnotationImpactStatus.PROPAGATED
                ? impactAi.evidencePositions()
                : null;

        AnnotationRowSnapshot annSnap = RunAnnotationRepository.insertOnConnection(
                conn,
                lockedExecRowId,
                executionId,
                askingInstRowId,
                askingInst.instanceId(),
                askingInst.position(),
                chosenAf,
                problemRowId,
                pOrig.problemId(),
                materialDocRowId,
                answerDocPos,
                questionText,
                impactStatus,
                targetRowId,
                targetIdent,
                targetPosition,
                evidencePositions,
                impactAi.reason(),
                regenStartRowId,
                regenStartInst.instanceId(),
                newStartRowId,
                newStartInst.instanceId()
        );

        // 7. 按从根向下的结构槽位路径一对一结算被作废子树内全部原未结待引导用户问题，并单次执行三分支结束判定
        settleVoidedSubtreeUserProblems(ctx, pOrig, preGuideInfos, preVoidedIds, prevProbCount);
        engine.finalizeExecutionEnding64();

        InstanceSnapshot activeRoot = Objects.requireNonNull(
                ctx.findActiveRootInstance(),
                "执行收敛后未找到存活根实例: " + executionId
        );
        String renderedRoot = InstanceSentenceRenderer.renderCompositeInstance(ctx, activeRoot.instanceId());
        List<InstanceSnapshot> instancesOut = ctx.queryAllCompositesOrdered();
        List<ProblemSnapshot> problemsOut = ctx.queryProblems();
        List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );
        List<AnnotationRowSnapshot> annotationsOut = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );

        return new AnswerRunResult(
                ctx.execution(),
                annSnap,
                activeRoot.instanceId(),
                renderedRoot,
                instancesOut,
                problemsOut,
                unassignedOut,
                annotationsOut
        );
    }

    private static boolean containsMaterialPosition(InstanceSnapshot inst, String position) {
        for (InstanceMaterialEntry entry : inst.materials()) {
            if (position.equals(entry.position())) {
                return true;
            }
        }
        return false;
    }

    private MarkMissingTempResult runMarkMissingTempCoreOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionScheduleContext ctx,
            ResolvedMissingTempTarget target,
            String providedBy,
            String provideWhen,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider resolvedProvider,
            AiInvocationBackend backend
    ) throws SQLException {
        String executionId = ctx.executionId();
        ProblemSnapshot pTarget = target.problem();
        String hostId = target.hostInstance().instanceId();
        String hostPos = target.hostInstance().position();
        List<String> targetFields = target.targetFields();

        Stage5ExecutionEngine engine = new Stage5ExecutionEngine(
                ctx,
                unitService,
                modelInstance,
                promptVersion,
                resolvedProvider,
                backend,
                true
        );
        engine.seedPreExecutedChecksForResume();

        // 1. 先作废并清空 F(pTarget) 关联字段已有的旧子节点或旧提取结果（voided_by = hostInst）
        Long cachedHostRowId = null;
        for (String fid : targetFields) {
            InstanceSnapshot hostNow = Objects.requireNonNull(ctx.findComposite(hostId));
            FieldStateSnapshot fRec = Objects.requireNonNull(DependencyPredicates.findFieldState(hostNow, fid));
            if (fRec.result() != null || (fRec.items() != null && !fRec.items().isEmpty())) {
                if (cachedHostRowId == null) {
                    cachedHostRowId = queryCompositeInstanceRowId(conn, lockedExecRowId, hostId);
                }
                List<Long> voidedRows = instService.voidAndResetFieldForPropagationOnConnection(
                        conn,
                        lockedExecRowId,
                        hostId,
                        fid,
                        "字段记为暂缺而作废旧节点",
                        cachedHostRowId
                );
                ctx.invalidateInstancesCache();
                if (!voidedRows.isEmpty()) {
                    List<String> voidedIdents = instService.backfillVoidedByAndListIdentsOrderedOnConnection(
                            conn,
                            lockedExecRowId,
                            voidedRows,
                            cachedHostRowId
                    );
                    ctx.invalidateInstancesCache();
                    engine.discardVoidedSessionKeys(new HashSet<>(voidedIdents));
                }
            }
        }

        // 2. 为 pTarget 追加步骤并整单记为暂缺
        List<String> involvedPositions = UnitRuntimeService.toFieldInstancePositions(hostPos, targetFields);
        ctx.appendProblemStepOnConnection(
                pTarget.problemId(),
                "记为暂缺",
                "用户确认暂时无法提供（由" + providedBy + "于" + provideWhen + "提供），已记为暂缺"
        );
        ProblemSnapshot resolvedProbSnap = ctx.resolveProblemOnConnection(new ResolveProblemInput(
                executionId,
                pTarget.problemId(),
                "记为暂缺",
                involvedPositions,
                providedBy,
                provideWhen
        )).problem();

        engine.reconCoordinator().invalidateInstanceReconstructState(hostId);
        engine.invalidateChecksForChangedFields(
                Objects.requireNonNull(ctx.findComposite(hostId)),
                new HashSet<>(targetFields)
        );

        // 3. 沿活跃树 plan.dependencies 与父子传参边执行机械不动点暂缺级联（含此前已确认的下游字段）
        while (true) {
            boolean cascadedAny = false;
            for (InstanceSnapshot instSnap : engine.activeDfsInstances()) {
                InstanceSnapshot inst = ctx.findComposite(instSnap.instanceId());
                if (inst == null || inst.voided()) {
                    continue;
                }
                TypePlanEntry tPlan = Objects.requireNonNull(ctx.planIndex().typePlan(inst.type()));
                Map<String, BoundParam> boundParams = engine.boundParams(inst);
                for (String fid : tPlan.fieldOrder()) {
                    inst = Objects.requireNonNull(ctx.findComposite(instSnap.instanceId()));
                    FieldStateSnapshot curField = Objects.requireNonNull(
                            DependencyPredicates.findFieldState(inst, fid)
                    );
                    if (curField.status() == FieldStatus.MISSING_TEMP) {
                        continue;
                    }
                    DependencyPredicates.FieldDependencyClassification depCls =
                            DependencyPredicates.classifyFieldDependencies(ctx, inst, tPlan, boundParams, fid);
                    if (depCls.isCascadeMissing()) {
                        engine.cascadeFieldToMissingTemp(
                                inst,
                                fid,
                                depCls.providedBy(),
                                depCls.provideWhen(),
                                "因上游字段暂缺级联而作废"
                        );
                        cascadedAny = true;
                    }
                }
            }
            if (!cascadedAny) {
                break;
            }
        }

        // 4. 继续推进其余就绪分支与终态还原检查，并单次执行三分支结束判定
        engine.runPhase1ToFixedPoint();
        engine.runPhase2ReconstructAndComplete();
        engine.finalizeExecutionEnding64();

        MissingAndDeferredSummary summary = collectActiveMissingFieldsAndDeferredChecks(
                ctx, engine.activeDfsInstances()
        );
        InstanceSnapshot activeRoot = Objects.requireNonNull(
                ctx.findActiveRootInstance(),
                "执行收敛后未找到存活根实例: " + executionId
        );
        String renderedRoot = InstanceSentenceRenderer.renderCompositeInstance(ctx, activeRoot.instanceId());
        List<InstanceSnapshot> instancesOut = ctx.queryAllCompositesOrdered();
        List<ProblemSnapshot> problemsOut = ctx.queryProblems();
        List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );
        List<AnnotationRowSnapshot> annotationsOut = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );

        return new MarkMissingTempResult(
                ctx.execution(),
                resolvedProbSnap,
                summary.missingFields(),
                summary.deferredChecks(),
                activeRoot.instanceId(),
                renderedRoot,
                instancesOut,
                problemsOut,
                unassignedOut,
                annotationsOut
        );
    }

    private ConfirmMissingTempResult executeConfirmMissingTempStage5(
            String executionId,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks
    ) {
        return runInSingleStage5TransactionWithResult(executionId, (conn, lockedExecRowId, lockedMeta) -> {
            ExecutionScheduleContext ctx = prepareRunningStage5ContextWithoutGuard(
                    conn, lockedExecRowId, lockedMeta, executionId
            );
            return runConfirmMissingTempCoreOnLockedConnection(
                    conn,
                    lockedExecRowId,
                    ctx,
                    decision,
                    expectedMissingFields,
                    expectedDeferredChecks
            );
        });
    }

    private ConfirmMissingTempResult runConfirmMissingTempCoreOnLockedConnection(
            Connection conn,
            long lockedExecRowId,
            ExecutionScheduleContext ctx,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks
    ) throws SQLException {
        String executionId = ctx.executionId();
        InstanceSnapshot activeRoot = Objects.requireNonNull(
                ctx.findActiveRootInstance(),
                "待确认暂缺上下文缺少存活根实例: " + executionId
        );

        List<InstanceSnapshot> activePostorder = collectActiveBusinessPostorder(ctx);
        ReconCoordinator reconCoordinator = new ReconCoordinator(unitService);
        for (InstanceSnapshot inst : activePostorder) {
            for (FieldStateSnapshot f : inst.fields()) {
                FieldStatus st = f.status();
                if (st == FieldStatus.PENDING
                        || st == FieldStatus.AWAITING_GUIDE
                        || st == FieldStatus.BLOCKED) {
                    throw new RunException(
                            RunErrorCode.EXECUTION_STATE_INVALID,
                            "活跃实例树仍存在待处理、待引导或受阻字段，尚未进入待确认暂缺状态: " + executionId
                    );
                }
            }
            if (!reconCoordinator.hasCompletedTerminalReconstruct(ctx, inst)) {
                throw new RunException(
                        RunErrorCode.EXECUTION_STATE_INVALID,
                        "活跃实例 " + inst.instanceId() + " 尚未完成终态还原检查: " + executionId
                );
            }
        }

        if (hasUnresolvedEffectiveProblem(ctx.queryProblems())) {
            throw new RunException(
                    RunErrorCode.EXECUTION_STATE_INVALID,
                    "当前执行仍存在未结有效问题，不允许执行暂缺确认结束: " + executionId
            );
        }

        List<InstanceSnapshot> activePreorder = collectActiveBusinessPreorder(ctx);
        MissingAndDeferredSummary summary = collectActiveMissingFieldsAndDeferredChecks(ctx, activePreorder);
        List<String> actualMissing = summary.missingFields();
        List<String> actualDeferred = summary.deferredChecks();
        if (actualMissing.isEmpty()) {
            throw new RunException(
                    RunErrorCode.EXECUTION_STATE_INVALID,
                    "当前执行活跃实例树不存在暂缺字段: " + executionId
            );
        }

        if (!Set.copyOf(expectedMissingFields).equals(Set.copyOf(actualMissing))
                || !Set.copyOf(expectedDeferredChecks).equals(Set.copyOf(actualDeferred))) {
            throw new RunException(
                    RunErrorCode.MISSING_CONFIRMATION_STALE,
                    "待确认的暂缺字段或暂缓校验清单已发生变化，请刷新最新运行状态后重新确认: " + executionId
            );
        }

        if ("确认完成".equals(decision)) {
            for (InstanceSnapshot inst : activePostorder) {
                if (inst.status() != InstanceStatus.COMPLETED) {
                    ctx.completeInstanceOnConnection(inst.instanceId());
                }
            }
            ctx.completeExecutionOnConnection();
        } else {
            ctx.markExecutionIncompleteOnConnection();
        }

        String renderedRoot = InstanceSentenceRenderer.renderCompositeInstance(ctx, activeRoot.instanceId());
        List<InstanceSnapshot> instancesOut = ctx.queryAllCompositesOrdered();
        List<ProblemSnapshot> problemsOut = ctx.queryProblems();
        List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );
        List<AnnotationRowSnapshot> annotationsOut = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                conn, lockedExecRowId
        );

        return new ConfirmMissingTempResult(
                ctx.execution(),
                decision,
                actualMissing,
                actualDeferred,
                activeRoot.instanceId(),
                renderedRoot,
                instancesOut,
                problemsOut,
                unassignedOut,
                annotationsOut
        );
    }

    private static List<InstanceSnapshot> collectActiveBusinessPreorder(ExecutionScheduleContext ctx) {
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            return List.of();
        }
        List<InstanceSnapshot> ordered = new ArrayList<>();
        walkActiveBusinessPreorder(ctx, activeRoot, ordered);
        return List.copyOf(ordered);
    }

    private static void walkActiveBusinessPreorder(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            List<InstanceSnapshot> ordered
    ) {
        if (inst == null || inst.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return;
        }
        ordered.add(inst);
        TypePlanEntry tPlan = ctx.planIndex().typePlan(inst.type());
        if (tPlan == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + inst.type());
        }
        for (String fid : tPlan.fieldOrder()) {
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(inst, fid);
            if (fRec == null) {
                continue;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er != null && er.valueKind() == ValueKind.COMPOSITE) {
                    walkActiveBusinessPreorder(ctx, ctx.findComposite(er.childInstanceId()), ordered);
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        walkActiveBusinessPreorder(ctx, ctx.findComposite(it.childInstanceId()), ordered);
                    }
                }
            }
        }
    }

    private static List<InstanceSnapshot> collectActiveBusinessPostorder(ExecutionScheduleContext ctx) {
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            return List.of();
        }
        List<InstanceSnapshot> ordered = new ArrayList<>();
        walkActiveBusinessPostorder(ctx, activeRoot, ordered);
        return List.copyOf(ordered);
    }

    private static void walkActiveBusinessPostorder(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            List<InstanceSnapshot> ordered
    ) {
        if (inst == null || inst.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return;
        }
        TypePlanEntry tPlan = ctx.planIndex().typePlan(inst.type());
        if (tPlan == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + inst.type());
        }
        for (String fid : tPlan.fieldOrder()) {
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(inst, fid);
            if (fRec == null) {
                continue;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er != null && er.valueKind() == ValueKind.COMPOSITE) {
                    walkActiveBusinessPostorder(ctx, ctx.findComposite(er.childInstanceId()), ordered);
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        walkActiveBusinessPostorder(ctx, ctx.findComposite(it.childInstanceId()), ordered);
                    }
                }
            }
        }
        ordered.add(inst);
    }

    private static boolean hasUnresolvedEffectiveProblem(List<ProblemSnapshot> problems) {
        if (problems.isEmpty()) {
            return false;
        }
        Set<String> supersededIds = new HashSet<>();
        for (ProblemSnapshot p : problems) {
            if (p.causeProblemId() != null) {
                supersededIds.add(p.causeProblemId());
            }
        }
        for (ProblemSnapshot p : problems) {
            if (p.outcome() == null && !supersededIds.contains(p.problemId())) {
                return true;
            }
        }
        return false;
    }

    // ==================== 结构槽位问题结算与暂缺/暂缓校验汇总（对齐 reference_run.py） ====================

    private record StructuralSlotSegment(String parentField, Integer itemSeq) {
    }

    private record DanglingVoidedUserProblem(
            ProblemSnapshot problem,
            List<StructuralSlotSegment> slot,
            boolean isFieldLevel,
            String field,
            ProblemKind kind
    ) {
    }

    private static List<DanglingVoidedUserProblem> findDanglingVoidedUserProblemsBeforeResume(
            ExecutionScheduleContext ctx
    ) {
        List<ProblemSnapshot> allProbs = ctx.queryProblems();
        if (allProbs.isEmpty()) {
            return List.of();
        }
        Set<String> supersededIds = new HashSet<>();
        for (ProblemSnapshot p : allProbs) {
            if (p.causeProblemId() != null) {
                supersededIds.add(p.causeProblemId());
            }
        }
        List<DanglingVoidedUserProblem> out = new ArrayList<>();
        for (ProblemSnapshot p : allProbs) {
            if (p.outcome() != null
                    || p.handTo() != ProblemHandTo.USER
                    || supersededIds.contains(p.problemId())
                    || p.positionKind() != ProblemPositionKind.INSTANCE) {
                continue;
            }
            InstancePosition parsedPos = InstancePosition.parse(p.position());
            InstanceSnapshot hostInst;
            String probFid;
            if (parsedPos.path().isEmpty()) {
                hostInst = ctx.findComposite(parsedPos.root());
                probFid = null;
            } else {
                List<PathSegment> segs = parsedPos.path();
                PathSegment last = segs.get(segs.size() - 1);
                String parentIdent = segs.size() == 1
                        ? parsedPos.root()
                        : segs.get(segs.size() - 2).id();
                if (!last.hasId()) {
                    hostInst = ctx.findComposite(parentIdent);
                    probFid = last.field();
                } else {
                    InstanceSnapshot maybeComp = ctx.findComposite(last.id());
                    if (maybeComp != null) {
                        hostInst = maybeComp;
                        probFid = null;
                    } else {
                        hostInst = ctx.findComposite(parentIdent);
                        probFid = last.field();
                    }
                }
            }
            if (hostInst != null && hostInst.voided()) {
                out.add(new DanglingVoidedUserProblem(
                        p,
                        compositeStructuralSlot(ctx, hostInst),
                        probFid != null,
                        probFid,
                        p.kind()
                ));
            }
        }
        return List.copyOf(out);
    }

    private static void settleDanglingVoidedUserProblemsAfterResume(
            ExecutionScheduleContext ctx,
            List<DanglingVoidedUserProblem> danglingOldEntries,
            int prevProbCount
    ) throws SQLException {
        List<ProblemSnapshot> allProbsNow = ctx.queryProblems();
        Map<String, ProblemSnapshot> probById = new LinkedHashMap<>(allProbsNow.size());
        for (ProblemSnapshot p : allProbsNow) {
            probById.put(p.problemId(), p);
        }
        Set<String> postCutProbIds = new HashSet<>();
        for (int i = prevProbCount; i < allProbsNow.size(); i++) {
            postCutProbIds.add(allProbsNow.get(i).problemId());
        }

        record NewRootCandidate(
                ProblemSnapshot tip,
                ProblemSnapshot root,
                int rootNo,
                List<StructuralSlotSegment> slot,
                boolean isFieldLevel,
                String field,
                ProblemKind tipKind
        ) {
        }

        List<NewRootCandidate> unclaimedCands = new ArrayList<>();
        Set<String> seenRoots = new HashSet<>();
        for (AwaitingGuideProblemInfo newInfo : GuideTargetSelector.listActiveAwaitingGuideProblems(ctx)) {
            ProblemSnapshot pTip = newInfo.problem();
            ProblemSnapshot curP = pTip;
            while (curP.causeProblemId() != null && probById.containsKey(curP.causeProblemId())) {
                ProblemSnapshot cause = probById.get(curP.causeProblemId());
                if (cause.outcome() != null) {
                    break;
                }
                curP = cause;
            }
            ProblemSnapshot pNewRoot = curP;
            if (pNewRoot.causeProblemId() != null || !seenRoots.add(pNewRoot.problemId())) {
                continue;
            }
            // 只认领当前活跃实例树上（含上次重建半途或本次 resume 新产出）的未认领问题根
            if (!postCutProbIds.contains(pTip.problemId()) && newInfo.hostInstance().voided()) {
                continue;
            }
            unclaimedCands.add(new NewRootCandidate(
                    pTip,
                    pNewRoot,
                    pNewRoot.problemNo(),
                    compositeStructuralSlot(ctx, newInfo.hostInstance()),
                    newInfo.isFieldLevel(),
                    newInfo.isFieldLevel() ? newInfo.anchorField() : null,
                    pTip.kind()
            ));
        }
        unclaimedCands.sort(Comparator.comparingInt(NewRootCandidate::rootNo));

        danglingOldEntries = new ArrayList<>(danglingOldEntries);
        danglingOldEntries.sort(Comparator.comparingInt(e -> e.problem().problemNo()));

        for (int idxOld = 0; idxOld < danglingOldEntries.size(); idxOld++) {
            DanglingVoidedUserProblem oldE = danglingOldEntries.get(idxOld);
            ProblemSnapshot pOld = oldE.problem();

            List<NewRootCandidate> sameSlot = new ArrayList<>();
            for (NewRootCandidate c : unclaimedCands) {
                if (c.rootNo() > pOld.problemNo() && Objects.equals(c.slot(), oldE.slot())) {
                    sameSlot.add(c);
                }
            }
            Set<String> remainingFieldClaimsOnSlot = new HashSet<>();
            for (int rIdx = idxOld + 1; rIdx < danglingOldEntries.size(); rIdx++) {
                DanglingVoidedUserProblem rem = danglingOldEntries.get(rIdx);
                if (rem.isFieldLevel() && Objects.equals(rem.slot(), oldE.slot())) {
                    remainingFieldClaimsOnSlot.add(rem.field());
                }
            }

            NewRootCandidate chosen = null;
            if (oldE.isFieldLevel()) {
                for (NewRootCandidate c : sameSlot) {
                    if (c.isFieldLevel() && Objects.equals(c.field(), oldE.field())) {
                        chosen = c;
                        break;
                    }
                }
            } else {
                for (NewRootCandidate c : sameSlot) {
                    if (!c.isFieldLevel() && c.tipKind() == oldE.kind()) {
                        chosen = c;
                        break;
                    }
                }
                if (chosen == null) {
                    for (NewRootCandidate c : sameSlot) {
                        if (!c.isFieldLevel()) {
                            chosen = c;
                            break;
                        }
                    }
                }
                if (chosen == null) {
                    for (NewRootCandidate c : sameSlot) {
                        if (!remainingFieldClaimsOnSlot.contains(c.field())) {
                            chosen = c;
                            break;
                        }
                    }
                }
            }

            if (chosen != null) {
                unclaimedCands.remove(chosen);
                ProblemSnapshot pNewRoot = chosen.root();
                ctx.linkCauseProblemOnConnection(pNewRoot.problemId(), pOld.problemId());
                ctx.appendProblemStepOnConnection(
                        pOld.problemId(),
                        "用户补充",
                        "用户补充回答后重新生成，仍有待引导问题 " + pNewRoot.problemId()
                );
            } else {
                ctx.appendProblemStepOnConnection(
                        pOld.problemId(),
                        "用户补充解决",
                        "用户补充回答后重新生成，问题已消除"
                );
                ctx.resolveProblemOnConnection(new ResolveProblemInput(
                        ctx.executionId(),
                        pOld.problemId(),
                        "用户补充解决",
                        null,
                        null,
                        null
                ));
            }
        }
    }

    private static List<StructuralSlotSegment> compositeStructuralSlot(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst
    ) {
        List<StructuralSlotSegment> segs = new ArrayList<>();
        InstanceSnapshot cur = inst;
        while (cur.parentInstanceId() != null) {
            segs.add(new StructuralSlotSegment(cur.parentField(), cur.itemSeq()));
            cur = ctx.findComposite(cur.parentInstanceId());
            if (cur == null) {
                return null;
            }
        }
        Collections.reverse(segs);
        return List.copyOf(segs);
    }

    private static void settleVoidedSubtreeUserProblems(
            ExecutionScheduleContext ctx,
            ProblemSnapshot pOrig,
            List<AwaitingGuideProblemInfo> preActiveGuideInfos,
            Set<String> preVoidedIds,
            int prevProbCount
    ) throws SQLException {
        Set<String> newlyVoidedIds = new HashSet<>();
        for (InstanceSnapshot snap : ctx.queryAllCompositesOrdered()) {
            if (snap.voided() && !preVoidedIds.contains(snap.instanceId())) {
                newlyVoidedIds.add(snap.instanceId());
            }
        }

        record OldProblemEntry(
                ProblemSnapshot problem,
                List<StructuralSlotSegment> slot,
                boolean isFieldLevel,
                String field,
                ProblemKind kind
        ) {
        }

        List<OldProblemEntry> oldEntries = new ArrayList<>();
        for (AwaitingGuideProblemInfo info : preActiveGuideInfos) {
            if (!newlyVoidedIds.contains(info.hostInstance().instanceId())) {
                continue;
            }
            oldEntries.add(new OldProblemEntry(
                    info.problem(),
                    compositeStructuralSlot(ctx, info.hostInstance()),
                    info.isFieldLevel(),
                    info.isFieldLevel() ? info.anchorField() : null,
                    info.problem().kind()
            ));
        }
        oldEntries.sort(Comparator
                .comparingInt((OldProblemEntry e) -> e.problem().problemId().equals(pOrig.problemId()) ? 0 : 1)
                .thenComparingInt(e -> e.problem().problemNo()));

        List<ProblemSnapshot> allProbsNow = ctx.queryProblems();
        List<ProblemSnapshot> newProbs = prevProbCount < allProbsNow.size()
                ? allProbsNow.subList(prevProbCount, allProbsNow.size())
                : List.of();
        Map<String, ProblemSnapshot> newProbById = new LinkedHashMap<>(newProbs.size());
        for (ProblemSnapshot np : newProbs) {
            newProbById.put(np.problemId(), np);
        }

        record NewRootCandidate(
                ProblemSnapshot tip,
                ProblemSnapshot root,
                int rootNo,
                List<StructuralSlotSegment> slot,
                boolean isFieldLevel,
                String field,
                ProblemKind tipKind
        ) {
        }

        List<NewRootCandidate> unclaimedCands = new ArrayList<>();
        Set<String> seenRoots = new HashSet<>();
        for (AwaitingGuideProblemInfo newInfo : GuideTargetSelector.listActiveAwaitingGuideProblems(ctx)) {
            ProblemSnapshot pTip = newInfo.problem();
            if (!newProbById.containsKey(pTip.problemId())) {
                continue;
            }
            ProblemSnapshot curP = pTip;
            while (curP.causeProblemId() != null && newProbById.containsKey(curP.causeProblemId())) {
                curP = newProbById.get(curP.causeProblemId());
            }
            ProblemSnapshot pNewRoot = curP;
            if (pNewRoot.causeProblemId() != null || !seenRoots.add(pNewRoot.problemId())) {
                continue;
            }
            unclaimedCands.add(new NewRootCandidate(
                    pTip,
                    pNewRoot,
                    pNewRoot.problemNo(),
                    compositeStructuralSlot(ctx, newInfo.hostInstance()),
                    newInfo.isFieldLevel(),
                    newInfo.isFieldLevel() ? newInfo.anchorField() : null,
                    pTip.kind()
            ));
        }
        unclaimedCands.sort(Comparator.comparingInt(NewRootCandidate::rootNo));

        for (int idxOld = 0; idxOld < oldEntries.size(); idxOld++) {
            OldProblemEntry oldE = oldEntries.get(idxOld);
            ProblemSnapshot pOld = oldE.problem();
            boolean isOrig = pOld.problemId().equals(pOrig.problemId());

            List<NewRootCandidate> sameSlot = new ArrayList<>();
            for (NewRootCandidate c : unclaimedCands) {
                if (Objects.equals(c.slot(), oldE.slot())) {
                    sameSlot.add(c);
                }
            }
            Set<String> remainingFieldClaimsOnSlot = new HashSet<>();
            for (int rIdx = idxOld + 1; rIdx < oldEntries.size(); rIdx++) {
                OldProblemEntry rem = oldEntries.get(rIdx);
                if (rem.isFieldLevel() && Objects.equals(rem.slot(), oldE.slot())) {
                    remainingFieldClaimsOnSlot.add(rem.field());
                }
            }

            NewRootCandidate chosen = null;
            if (oldE.isFieldLevel()) {
                for (NewRootCandidate c : sameSlot) {
                    if (c.isFieldLevel() && Objects.equals(c.field(), oldE.field())) {
                        chosen = c;
                        break;
                    }
                }
                if (chosen == null && isOrig) {
                    for (NewRootCandidate c : sameSlot) {
                        if (!(c.isFieldLevel() && remainingFieldClaimsOnSlot.contains(c.field()))) {
                            chosen = c;
                            break;
                        }
                    }
                }
            } else {
                for (NewRootCandidate c : sameSlot) {
                    if (!c.isFieldLevel() && c.tipKind() == oldE.kind()) {
                        chosen = c;
                        break;
                    }
                }
                if (chosen == null) {
                    for (NewRootCandidate c : sameSlot) {
                        if (!c.isFieldLevel()) {
                            chosen = c;
                            break;
                        }
                    }
                }
                if (chosen == null) {
                    for (NewRootCandidate c : sameSlot) {
                        if (!remainingFieldClaimsOnSlot.contains(c.field())) {
                            chosen = c;
                            break;
                        }
                    }
                }
            }

            if (chosen != null) {
                unclaimedCands.remove(chosen);
                ProblemSnapshot pNewRoot = chosen.root();
                ctx.linkCauseProblemOnConnection(pNewRoot.problemId(), pOld.problemId());
                ctx.appendProblemStepOnConnection(
                        pOld.problemId(),
                        "用户补充",
                        "用户补充回答后重新生成，仍有待引导问题 " + pNewRoot.problemId()
                );
            } else {
                ctx.appendProblemStepOnConnection(
                        pOld.problemId(),
                        "用户补充解决",
                        "用户补充回答后重新生成，问题已消除"
                );
                ctx.resolveProblemOnConnection(new ResolveProblemInput(
                        ctx.executionId(),
                        pOld.problemId(),
                        "用户补充解决",
                        null,
                        null,
                        null
                ));
            }
        }
    }

    private record MissingAndDeferredSummary(List<String> missingFields, List<String> deferredChecks) {
    }

    private static MissingAndDeferredSummary collectActiveMissingFieldsAndDeferredChecks(
            ExecutionScheduleContext ctx,
            List<InstanceSnapshot> activeDfs
    ) {
        List<String> missingFields = new ArrayList<>();
        for (ActiveFieldSlot slot : GuideTargetSelector.iterActiveFieldInterleavedPreorder(ctx)) {
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(slot.instance(), slot.field());
            if (fRec != null && fRec.status() == FieldStatus.MISSING_TEMP) {
                missingFields.add(slot.instance().position() + "/" + slot.field());
            }
        }

        Set<String> seenAts = new LinkedHashSet<>();
        for (InstanceSnapshot inst : activeDfs) {
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
            TypePlanEntry tPlan = Objects.requireNonNull(ctx.planIndex().typePlan(inst.type()));
            Map<String, FieldDef> fDefMap = UnitRuntimeService.indexDeclaredFields(tDef);
            Map<String, BoundParam> boundParams = DependencyPredicates.deriveBoundParamsAlongAncestors(ctx, inst);

            // 1. 先按 S4 扫描已确认非空字段上因 "暂缺" 未能判定的 field_checks
            for (String fid : tPlan.fieldOrder()) {
                FieldStateSnapshot fRec = Objects.requireNonNull(DependencyPredicates.findFieldState(inst, fid));
                if (fRec.status() != FieldStatus.CONFIRMED) {
                    continue;
                }
                FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid));
                Quantity fq = fDef.quantity();
                if (fq == Quantity.OPTIONAL && fRec.result() == null) {
                    continue;
                }
                boolean isCompF = fDef.refTarget() == null
                        && !InstRuntimeService.SIX_VALUE_BUILTINS.contains(fDef.type().format());
                List<CheckDef> fCDefs = fDef.fieldChecks();
                List<CheckPlanEntry> fCPlans = tPlan.fieldChecks(fid);
                for (int i = 0; i < fCDefs.size(); i++) {
                    CheckDef cd = fCDefs.get(i);
                    CheckPlanEntry cp = fCPlans.get(i);
                    if (fq == Quantity.LIST && fRec.items().isEmpty() && "每项".equals(cp.scope())) {
                        continue;
                    }
                    Set<String> refFids;
                    Set<String> refPids;
                    if ("表达式".equals(cp.form())) {
                        ExprReferencedHeads heads = UnitValueCodec.extractExprReferencedHeads(cd.content());
                        refFids = new HashSet<>(cp.usedFields());
                        if (isCompF || heads.fieldHeads().contains(fid)) {
                            refFids.add(fid);
                        }
                        refPids = heads.paramHeads();
                    } else {
                        List<BracePath> bps = UnitValueCodec.extractNlBracePaths(cd.content());
                        boolean usesSelfSub = false;
                        refFids = new HashSet<>();
                        refPids = new HashSet<>();
                        for (BracePath bp : bps) {
                            String h = bp.segments().get(0);
                            if (h.startsWith("$")) {
                                refPids.add(h.substring(1));
                            } else if (h.equals(fid)) {
                                if (bp.segments().size() >= 2) {
                                    usesSelfSub = true;
                                }
                            } else {
                                refFids.add(h);
                            }
                        }
                        if (!isCompF || usesSelfSub) {
                            refFids.add(fid);
                        }
                    }

                    if (anyFieldOrParamTouchesMissingTemp(ctx, inst, boundParams, refFids, refPids)) {
                        seenAts.add(cp.at());
                    }
                }
            }

            // 2. 再按 1..k 扫描因 "暂缺" 未能满足 isTypeCheckReady 的 type_checks
            List<CheckDef> tcDefs = tDef.typeChecks();
            List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
            for (int i = 0; i < tcDefs.size(); i++) {
                CheckDef tcd = tcDefs.get(i);
                CheckPlanEntry tcp = tcPlans.get(i);
                if (UnitRuntimeService.isTypeCheckReady(ctx, inst, tPlan, boundParams, tcd, tcp)) {
                    continue;
                }
                Set<String> refFids;
                Set<String> refPids;
                if ("表达式".equals(tcp.form())) {
                    ExprReferencedHeads heads = UnitValueCodec.extractExprReferencedHeads(tcd.content());
                    refFids = new HashSet<>(tcp.usedFields());
                    refPids = heads.paramHeads();
                } else {
                    List<BracePath> bps = UnitValueCodec.extractNlBracePaths(tcd.content());
                    if (bps.isEmpty()) {
                        refFids = new HashSet<>(tPlan.fieldOrder());
                        refPids = Set.of();
                    } else {
                        refFids = new HashSet<>();
                        refPids = new HashSet<>();
                        for (BracePath bp : bps) {
                            String h = bp.segments().get(0);
                            if (h.startsWith("$")) {
                                refPids.add(h.substring(1));
                            } else {
                                refFids.add(h);
                            }
                        }
                    }
                }

                if (anyFieldOrParamTouchesMissingTemp(ctx, inst, boundParams, refFids, refPids)) {
                    seenAts.add(tcp.at());
                }
            }
        }

        return new MissingAndDeferredSummary(List.copyOf(missingFields), List.copyOf(seenAts));
    }

    private static boolean anyFieldOrParamTouchesMissingTemp(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            Map<String, BoundParam> boundParams,
            Set<String> refFids,
            Set<String> refPids
    ) {
        for (String uf : refFids) {
            if (DependencyPredicates.fieldTouchesMissingTemp(ctx, inst, uf)) {
                return true;
            }
        }
        for (String pid : refPids) {
            if (DependencyPredicates.paramTouchesMissingTemp(ctx, boundParams.get(pid))) {
                return true;
            }
        }
        return false;
    }

    private static ProblemSnapshot findProblemInExecution(ExecutionScheduleContext ctx, String problemId) {
        for (ProblemSnapshot p : ctx.queryProblems()) {
            if (p.problemId().equals(problemId)) {
                return p;
            }
        }
        return null;
    }

    private static long queryCompositeInstanceRowId(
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

    private static long queryProblemRowId(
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

    private static long queryMaterialDocRowId(
            Connection conn,
            long executionRowId,
            int docNo
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_material_doc WHERE execution_id = ? AND doc_no = ?"
        )) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, docNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到素材文档物理行: src/d" + docNo);
                }
                return rs.getLong(1);
            }
        }
    }

    private RunExecuteResult runInSingleStage5Transaction(
            String executionId,
            LockedStage5Work<RunExecuteResult> work
    ) {
        return runInSingleStage5TransactionWithResult(executionId, work);
    }

    private <T> T runInSingleStage5TransactionWithResult(
            String executionId,
            LockedStage5Work<T> work
    ) {
        if (executionId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
            throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        Long precheckedExecRowId = precheckExecutionRowIdReadOnly(executionId);
        if (precheckedExecRowId == null) {
            throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        ReentrantLock sharedLock = UnitRuntimeService.sharedCrossExecutionLedgerLock();
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            boolean crossExecLocked = false;
            try {
                // 第一把锁：写事务首条 SQL 直接按主键 FOR UPDATE 排他锁定目标 run_execution
                ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(
                                conn, precheckedExecRowId
                        )
                        .orElseThrow(() -> new RunException(
                                RunErrorCode.EXECUTION_NOT_FOUND,
                                "未找到执行记录: " + executionId
                        ));
                if (!lockedMeta.record().executionId().equals(executionId)) {
                    throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
                }

                // 第二把锁：获取与 UnitRuntimeService 共用的静态跨执行共享账本公平锁
                sharedLock.lock();
                crossExecLocked = true;

                T result = work.execute(conn, precheckedExecRowId, lockedMeta);
                conn.commit();
                return result;
            } catch (Throwable t) {
                if (t instanceof Error err) {
                    safeRollback(conn);
                    throw err;
                }
                RuntimeException translated = translateStage5TransactionThrowable(t);
                if (translated instanceof RunException rex && rex.errorCode().isInvocationAiError()) {
                    conn.commit();
                } else {
                    safeRollback(conn);
                }
                throw translated;
            } finally {
                try {
                    restoreAutoCommitQuietly(conn, originalAutoCommit);
                } finally {
                    if (crossExecLocked) {
                        sharedLock.unlock();
                    }
                }
            }
        } catch (SQLException ex) {
            throw ExecutionScheduleContext.translateSqlException(ex);
        }
    }

    // ==================== 单写事务启动核心实现 ====================

    private SkeletonRunResult executeStartSkeleton(
            String executionId,
            List<RawDocInput> rawDocs,
            List<String> rawMaterials,
            List<MaterialPosition> parsedMaterials,
            StepScript stepScript
    ) {
        if (executionId.length() > InstRuntimeService.MAX_IDENT_LENGTH) {
            throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        Long precheckedExecRowId = precheckExecutionRowIdReadOnly(executionId);
        if (precheckedExecRowId == null) {
            throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.write(dataSource, conn -> {
            try {
                // 写事务首条 SQL 直接按主键排他锁定目标 run_execution
                ExecutionMetadataRow lockedMeta = LinkRuntimeService.lockExecutionMetadataById(
                                conn, precheckedExecRowId
                        )
                        .orElseThrow(() -> new RunException(
                                RunErrorCode.EXECUTION_NOT_FOUND,
                                "未找到执行记录: " + executionId
                        ));
                if (!lockedMeta.record().executionId().equals(executionId)) {
                    throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
                }

                // 第 3 层 ②：PLAN_NOT_FOUND 严格先于 EXECUTION_STATE_INVALID
                StoredPlanSnapshotRow storedPlan = queryStoredPlanTranslatingError(conn, executionId);
                PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(storedPlan.plan());

                // 第 3 层 ③：执行状态必须为已就绪（PLANNED）
                if (lockedMeta.record().status() != ExecutionStatus.PLANNED) {
                    throw new RunException(
                            RunErrorCode.EXECUTION_STATE_INVALID,
                            "仅处于 '已就绪' 的执行允许启动，当前状态为 "
                                    + lockedMeta.record().status().label() + ": " + executionId
                    );
                }

                // 第 3 层 ④：入口类型不含未绑定依据参数
                TypePlanEntry entryTp = planIndex.typePlan(planIndex.entryType());
                if (entryTp == null) {
                    throw new StateRejectedException(
                            "执行计划缺少 entry_type 对应的 type_plan: " + planIndex.entryType()
                    );
                }
                if (!entryTp.params().isEmpty()) {
                    throw new RunException(
                            RunErrorCode.ENTRY_PARAMS_UNBOUND,
                            "骨架启动不支持带依据参数的入口类型: " + planIndex.entryType()
                    );
                }

                // 第 3 层 ⑤：顶层素材核对或按当前最大 doc_no + 1 连续登记原始文档
                List<String> rootMaterials;
                if (parsedMaterials != null) {
                    validateTopMaterialsOnConnection(conn, precheckedExecRowId, parsedMaterials);
                    rootMaterials = rawMaterials;
                } else {
                    rootMaterials = new ArrayList<>(rawDocs.size());
                    for (RawDocInput docInput : rawDocs) {
                        MaterialDocRecord registered = registerRawDocOnConnection(
                                conn, precheckedExecRowId, executionId, docInput
                        );
                        rootMaterials.add(registered.doc());
                    }
                }

                // 第 3 层 ⑥：状态流转为 RUNNING -> 创建根实例 -> S4 深度优先推进与收口
                var runningExec = LinkRuntimeService.markExecutionRunningOnConnection(
                        conn, precheckedExecRowId, executionId
                );
                InstanceSnapshot rootInstance = createRootOnConnectionTranslatingError(
                        conn, precheckedExecRowId, executionId, rootMaterials
                );

                ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                        conn,
                        precheckedExecRowId,
                        runningExec,
                        planIndex,
                        srcService,
                        instService,
                        probService
                );
                ExecutionEngine.runSchedule(
                        ctx,
                        rootInstance.instanceId(),
                        new StepScriptDriver(stepScript),
                        ExecutionCompletionPolicy.SKELETON_FIXED
                );

                InstanceSnapshot finalRoot = ctx.findActiveRootInstance();
                if (finalRoot == null) {
                    throw new IllegalStateException("启动执行完成后未找到存活根实例: " + executionId);
                }
                return new SkeletonRunResult(
                        ctx.execution(),
                        finalRoot.instanceId(),
                        ctx.advancedFields(),
                        ctx.queryAllCompositesOrdered(),
                        ctx.queryProblems()
                );
            } catch (SQLException ex) {
                throw ExecutionScheduleContext.translateSqlException(ex);
            }
        });
    }

    // ==================== 第 2 层静态参数核对与底层异常白名单映射 ====================

    public static void requireExecutionIdLexical(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new RunException(RunErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
    }

    public static int requireProblemIdLexical(String problemId) {
        if (problemId == null || !problemId.startsWith("p") || problemId.length() < 2) {
            throw new RunException(RunErrorCode.PROBLEM_ID_INVALID, "问题标识词法不合法: " + problemId);
        }
        try {
            return LexChars.parsePositiveInt(problemId.substring(1), LexErrorCode.INSTANCE_POSITION_INVALID);
        } catch (LexException ex) {
            throw new RunException(RunErrorCode.PROBLEM_ID_INVALID, "问题标识词法不合法: " + problemId, ex);
        }
    }

    public static void requireIdentifierLexical(String ident) {
        if (ident == null || !LexChars.isIdentifier(ident)) {
            throw new RunException(RunErrorCode.IDENTIFIER_INVALID, "字段标识符词法不合法: " + ident);
        }
    }

    public static void validateQuestionTextLayer2(String questionText) {
        if (!InstRuntimeService.isPlainTextValid(questionText, true)) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "question_text 必须是非空白且不含控制字符的文本"
            );
        }
    }

    public static void validateAnswerTextLayer2(String answerText) {
        if (answerText == null) {
            throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, "answer_text 不能为空");
        }
        try {
            SrcRuntimeService.validateAndCountCodePoints(answerText);
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.MATERIAL_CONTENT_EMPTY) {
                throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, ex.getMessage(), ex);
            }
            throw new IllegalStateException("校验补充回答正文出现未预期 SrcErrorCode: " + ex.code(), ex);
        }
    }

    public static void validateMissingMetaLayer2(String providedBy, String provideWhen) {
        if (!InstRuntimeService.isPlainTextValid(providedBy, false)
                || !InstRuntimeService.isPlainTextValid(provideWhen, false)) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "provided_by 与 provide_when 必须为不含英文双引号的合法非空普通文本"
            );
        }
    }

    public static void validateConfirmMissingTempLayer2Args(
            String executionId,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks
    ) {
        // 第 2 层：① execution_id -> ② decision -> ③ expected_missing_fields -> ④ expected_deferred_checks
        requireExecutionIdLexical(executionId);
        if (!"确认完成".equals(decision) && !"放弃".equals(decision)) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "decision 必须为 '确认完成' 或 '放弃': " + decision
            );
        }
        if (expectedMissingFields == null || expectedMissingFields.isEmpty()) {
            throw new RunException(
                    RunErrorCode.FORMAT_STRUCTURE_INVALID,
                    "expected_missing_fields 必须是非空数组"
            );
        }
        List<InstancePosition> parsedMissing = new ArrayList<>(expectedMissingFields.size());
        for (String mp : expectedMissingFields) {
            if (mp == null) {
                throw new RunException(
                        RunErrorCode.INSTANCE_POSITION_INVALID,
                        "expected_missing_fields 元素必须是合法实例位置字符串"
                );
            }
            try {
                parsedMissing.add(InstancePosition.parse(mp));
            } catch (LexException | IllegalArgumentException ex) {
                throw new RunException(
                        RunErrorCode.INSTANCE_POSITION_INVALID,
                        "expected_missing_fields 实例位置词法不合法: " + mp,
                        ex
                );
            }
        }
        Set<String> seenMissing = new HashSet<>(expectedMissingFields.size());
        for (int i = 0; i < expectedMissingFields.size(); i++) {
            String raw = expectedMissingFields.get(i);
            InstancePosition parsed = parsedMissing.get(i);
            if (parsed.path().isEmpty()
                    || parsed.path().get(parsed.path().size() - 1).hasId()
                    || !seenMissing.add(raw)) {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "expected_missing_fields 必须为不重复的字段级实例位置: " + raw
                );
            }
        }

        if (expectedDeferredChecks == null) {
            throw new RunException(
                    RunErrorCode.FORMAT_STRUCTURE_INVALID,
                    "expected_deferred_checks 必须是数组"
            );
        }
        List<DefPosition> parsedDeferred = new ArrayList<>(expectedDeferredChecks.size());
        for (String dp : expectedDeferredChecks) {
            if (dp == null) {
                throw new RunException(
                        RunErrorCode.DEF_POSITION_INVALID,
                        "expected_deferred_checks 元素必须是合法定义位置字符串"
                );
            }
            try {
                parsedDeferred.add(DefPosition.parse(dp));
            } catch (LexException | IllegalArgumentException ex) {
                throw new RunException(
                        RunErrorCode.DEF_POSITION_INVALID,
                        "expected_deferred_checks 定义位置词法不合法: " + dp,
                        ex
                );
            }
        }
        Set<String> seenDeferred = new HashSet<>(expectedDeferredChecks.size());
        for (int i = 0; i < expectedDeferredChecks.size(); i++) {
            String raw = expectedDeferredChecks.get(i);
            DefPosition parsed = parsedDeferred.get(i);
            DefMember mem = parsed.member();
            boolean isCheckPos = (mem instanceof DefMember.TypeCheck) || (mem instanceof DefMember.FieldCheck);
            if (!isCheckPos || !seenDeferred.add(raw)) {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "expected_deferred_checks 必须为不重复的类型校验或字段校验定义位置: " + raw
                );
            }
        }
    }

    private static void checkMissingMetaColumnWidthOrThrow(String providedBy, String provideWhen) {
        if (providedBy.length() > InstRuntimeService.MAX_MISSING_META_LENGTH
                || provideWhen.length() > InstRuntimeService.MAX_MISSING_META_LENGTH) {
            throw new RunException(
                    RunErrorCode.STORAGE_CONFLICT,
                    "provided_by 或 provide_when 超过 255 列宽上限"
            );
        }
    }

    private static void validateRawDocsLayer2(List<RawDocInput> rawDocs) {
        if (rawDocs == null) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "raw_docs 必须是数组");
        }
        if (rawDocs.isEmpty()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs 不能为空数组");
        }
        for (RawDocInput doc : rawDocs) {
            if (doc == null) {
                throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs 元素不能为 null");
            }
            if (MaterialSourceKind.tryFromLabel(doc.sourceLabel()).isEmpty()) {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "素材文档来源仅允许 '原始数据' 或 '用户补充': " + doc.sourceLabel()
                );
            }
            if (doc.content() == null) {
                throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, "素材文档正文不能为空");
            }
            try {
                SrcRuntimeService.validateAndCountCodePoints(doc.content());
            } catch (SrcException ex) {
                if (ex.code() == SrcErrorCode.MATERIAL_CONTENT_EMPTY) {
                    throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, ex.getMessage(), ex);
                }
                throw new IllegalStateException("校验文档正文出现未预期 SrcErrorCode: " + ex.code(), ex);
            }
        }
    }

    private static List<MaterialPosition> validateMaterialsLayer2(List<String> materials) {
        if (materials == null) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "materials 必须是数组");
        }
        if (materials.isEmpty()) {
            throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "materials 不能为空数组");
        }
        List<MaterialPosition> out = new ArrayList<>(materials.size());
        for (String mp : materials) {
            if (mp == null) {
                throw new RunException(RunErrorCode.MATERIAL_POSITION_INVALID, "素材位置不能为空");
            }
            try {
                out.add(MaterialPosition.parse(mp));
            } catch (LexException ex) {
                throw new RunException(RunErrorCode.MATERIAL_POSITION_INVALID, "素材位置词法不合法: " + mp, ex);
            }
        }
        return out;
    }

    private Long precheckExecutionRowIdReadOnly(String executionId) {
        return JdbcTransactions.read(
                dataSource,
                conn -> LinkRuntimeService.findExecutionRowIdByIdent(conn, executionId)
        );
    }

    private static StoredPlanSnapshotRow queryStoredPlanTranslatingError(
            Connection conn,
            String executionId
    ) throws SQLException {
        try {
            return LinkRuntimeService.queryStoredPlanSnapshotByIdent(conn, executionId);
        } catch (LinkException ex) {
            LinkErrorCode code = ex.code();
            if (code == LinkErrorCode.EXECUTION_NOT_FOUND) {
                throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, ex.getMessage(), ex);
            }
            if (code == LinkErrorCode.PLAN_NOT_FOUND) {
                throw new RunException(RunErrorCode.PLAN_NOT_FOUND, ex.getMessage(), ex);
            }
            throw new IllegalStateException("读取执行计划快照出现未列入白名单的 LinkErrorCode: " + code, ex);
        }
    }

    private static void validateTopMaterialsOnConnection(
            Connection conn,
            long executionRowId,
            List<MaterialPosition> parsedMaterials
    ) throws SQLException {
        try {
            InstRuntimeService.validateMaterialPositionsOnConnection(conn, executionRowId, parsedMaterials);
        } catch (InstException ex) {
            InstErrorCode code = ex.code();
            if (code == InstErrorCode.MATERIAL_DOC_NOT_FOUND) {
                throw new RunException(RunErrorCode.MATERIAL_DOC_NOT_FOUND, ex.getMessage(), ex);
            }
            if (code == InstErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS) {
                throw new RunException(RunErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS, ex.getMessage(), ex);
            }
            throw new IllegalStateException("校验顶层 materials 出现未列入白名单的 InstErrorCode: " + code, ex);
        }
    }

    private MaterialDocRecord registerRawDocOnConnection(
            Connection conn,
            long lockedExecRowId,
            String executionId,
            RawDocInput docInput
    ) throws SQLException {
        try {
            return srcService.registerDocOnConnection(
                    conn,
                    lockedExecRowId,
                    executionId,
                    docInput.sourceLabel(),
                    docInput.content(),
                    null
            );
        } catch (SrcException ex) {
            SrcErrorCode code = ex.code();
            if (code == SrcErrorCode.MATERIAL_CONTENT_EMPTY) {
                throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, ex.getMessage(), ex);
            }
            if (code == SrcErrorCode.FORMAT_VALUE_INVALID) {
                throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, ex.getMessage(), ex);
            }
            if (code == SrcErrorCode.EXECUTION_NOT_FOUND) {
                throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, ex.getMessage(), ex);
            }
            throw new IllegalStateException("登记 raw_docs 出现未列入白名单的 SrcErrorCode: " + code, ex);
        }
    }

    private InstanceSnapshot createRootOnConnectionTranslatingError(
            Connection conn,
            long lockedExecRowId,
            String executionId,
            List<String> rootMaterials
    ) throws SQLException {
        try {
            return instService.createRootOnConnection(conn, lockedExecRowId, executionId, rootMaterials);
        } catch (InstException ex) {
            InstErrorCode code = ex.code();
            if (code == InstErrorCode.MATERIAL_DOC_NOT_FOUND) {
                throw new RunException(RunErrorCode.MATERIAL_DOC_NOT_FOUND, ex.getMessage(), ex);
            }
            if (code == InstErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS) {
                throw new RunException(RunErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS, ex.getMessage(), ex);
            }
            if (code == InstErrorCode.STORAGE_CONFLICT) {
                throw new RunException(RunErrorCode.STORAGE_CONFLICT, ex.getMessage(), ex);
            }
            if (code == InstErrorCode.EXECUTION_NOT_FOUND) {
                throw new RunException(RunErrorCode.EXECUTION_NOT_FOUND, ex.getMessage(), ex);
            }
            throw new IllegalStateException("创建根实例出现未列入白名单的内部 InstErrorCode: " + code, ex);
        }
    }

    public static String validateModelInstanceLayer2(String modelInstance) {
        String effectiveMi = modelInstance == null
                ? AiModelRoutingConfig.FAKE_DEFAULT_INSTANCE
                : modelInstance;
        if (!AiModelRoutingConfig.isValidKeyIdent64(effectiveMi)) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "model_instance 格式不合法: " + effectiveMi
            );
        }
        return effectiveMi;
    }

    public static String validatePromptVersionLayer2(String promptVersion) {
        String effectivePv = promptVersion == null ? "v1" : promptVersion;
        if (!PromptTemplateLoader.isValidPromptVersion(effectivePv)) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "prompt_version 格式不合法: " + effectivePv
            );
        }
        return effectivePv;
    }

    private static ResolvedModelProvider resolveEnabledModelOrThrowLayer3(
            Connection conn,
            String modelInstance
    ) throws SQLException {
        try {
            return AiRuntimeService.checkModelEnabledOnConnection(conn, modelInstance);
        } catch (AiException ex) {
            throw switch (ex.code()) {
                case MODEL_INSTANCE_NOT_FOUND -> new RunException(
                        RunErrorCode.MODEL_INSTANCE_NOT_FOUND,
                        ex.getMessage(),
                        ex
                );
                case MODEL_INSTANCE_DISABLED -> new RunException(
                        RunErrorCode.MODEL_INSTANCE_DISABLED,
                        ex.getMessage(),
                        ex
                );
                default -> new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        ex.getMessage(),
                        ex
                );
            };
        }
    }

    private static RuntimeException translateStage5TransactionThrowable(Throwable t) {
        if (t instanceof RunException rex) {
            return rex;
        }
        if (t instanceof UnitException uex) {
            UnitErrorCode uCode = uex.errorCode();
            if (uex.isInvocationAiAborted()) {
                return switch (uCode) {
                    case FAKE_AI_NO_MATCH -> new RunException(RunErrorCode.FAKE_AI_NO_MATCH, uex.getMessage(), uex);
                    case AI_INVOCATION_FAILED -> new RunException(
                            RunErrorCode.AI_INVOCATION_FAILED,
                            uex.getMessage(),
                            uex
                    );
                    case AI_OUTPUT_INVALID -> new RunException(RunErrorCode.AI_OUTPUT_INVALID, uex.getMessage(), uex);
                    default -> new IllegalStateException("未列入第 8 层调用期 AI 白名单的 UnitErrorCode: " + uCode, uex);
                };
            }
            if (uCode == UnitErrorCode.STORAGE_CONFLICT) {
                return new RunException(RunErrorCode.STORAGE_CONFLICT, uex.getMessage(), uex);
            }
            return new IllegalStateException("第 8 层单连接事务捕获未放行的内部 UnitErrorCode: " + uCode, uex);
        }
        if (t instanceof InstException iex) {
            if (iex.code() == InstErrorCode.STORAGE_CONFLICT) {
                return new RunException(RunErrorCode.STORAGE_CONFLICT, iex.getMessage(), iex);
            }
            return new IllegalStateException("第 8 层单连接事务捕获未放行的内部 InstErrorCode: " + iex.code(), iex);
        }
        if (t instanceof ProbException pex) {
            if (pex.code() == ProbErrorCode.STORAGE_CONFLICT) {
                return new RunException(RunErrorCode.STORAGE_CONFLICT, pex.getMessage(), pex);
            }
            return new IllegalStateException("第 8 层单连接事务捕获未放行的内部 ProbErrorCode: " + pex.code(), pex);
        }
        if (t instanceof SQLException sqlEx) {
            return ExecutionScheduleContext.translateSqlException(sqlEx);
        }
        if (t instanceof RuntimeException rex) {
            return rex;
        }
        return new IllegalStateException("第 8 层单连接事务捕获未预期受检异常: " + t.getMessage(), t);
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
