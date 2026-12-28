package me.mzj.baton.lang.run;

import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.ExecutionMetadataRow;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.src.MaterialDocRecord;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 5.1 执行器骨架运行态服务门面（纯 JDBC，零 Spring / Web 层依赖）：
 * <ul>
 *   <li>{@link #startSkeletonWithRawDocs} 与 {@link #startSkeletonWithMaterials}：写事务外只读预查 {@code run_execution.id}，
 *       进入单个 {@link JdbcTransactions#write} 事务后首条 SQL 直接按主键 {@code FOR UPDATE} 排他锁定 {@code run_execution}，
 *       严格按第 3 层顺序核对计划快照、执行状态、入口参数与顶层素材，流转为 {@code RUNNING}、创建根实例并驱动 {@link ExecutionEngine}
 *       推进至不动点；中途任何异常整单原子回滚（零 {@code run_ident} 消耗、零脏写残留）；</li>
 *   <li>{@link #resumeSkeleton}：在同一主键排他锁保护的单写事务内从存活根实例恢复 {@code S4} 深度优先推进并自底向上收口；</li>
 *   <li>{@link #getState}：在 {@link JdbcTransactions#readConsistentSnapshot}（{@code REPEATABLE_READ} + 显式回滚事务）
 *       中跨表读取同一一致性快照的执行摘要、当前存活根实例标识、复合实例列表与问题列表。</li>
 * </ul>
 */
public final class RunRuntimeService {

    private final DataSource dataSource;
    private final SrcRuntimeService srcService;
    private final InstRuntimeService instService;
    private final ProbRuntimeService probService;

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
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.srcService = Objects.requireNonNull(srcService, "srcService");
        this.instService = Objects.requireNonNull(instService, "instService");
        this.probService = Objects.requireNonNull(probService, "probService");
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
}
