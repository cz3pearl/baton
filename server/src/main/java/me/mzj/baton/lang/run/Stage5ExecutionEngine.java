package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.AiRuntimeService.ResolvedModelProvider;
import me.mzj.baton.lang.ai.StrictJsonParser;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstException;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProbErrorCode;
import me.mzj.baton.lang.prob.ProbException;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemOutcome;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.RecordProblemInput;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.run.ExecutionScheduleContext.ChasedActiveItem;
import me.mzj.baton.lang.run.PlanSnapshotIndex.CheckPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.DependencyEdge;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.ParamPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.unit.DeferredCheckEntry;
import me.mzj.baton.lang.unit.ReconCoordinator;
import me.mzj.baton.lang.unit.ReconCoordinator.OmissionProblemRecord;
import me.mzj.baton.lang.unit.ReconCoordinator.SingleReconstructOutcome;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitException;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import me.mzj.baton.lang.unit.UnitRuntimeService.CheckFailureInfo;
import me.mzj.baton.lang.unit.UnitRuntimeService.CompositeCoreOutcome;
import me.mzj.baton.lang.unit.UnitRuntimeService.EngineAncestorResetEntry;
import me.mzj.baton.lang.unit.UnitRuntimeService.EngineRegeneratePrepareOutcome;
import me.mzj.baton.lang.unit.UnitRuntimeService.FieldCheckKey;
import me.mzj.baton.lang.unit.UnitRuntimeService.FieldChecksOutcome;
import me.mzj.baton.lang.unit.UnitRuntimeService.ListCoreOutcome;
import me.mzj.baton.lang.unit.UnitRuntimeService.LocalReextractOutcome;
import me.mzj.baton.lang.unit.UnitRuntimeService.SingleTypeCheckEvalOutcome;
import me.mzj.baton.lang.unit.UnitValueCodec;
import me.mzj.baton.lang.unit.UnitValueCodec.BracePath;
import me.mzj.baton.lang.unit.UnitValueCodec.ExprReferencedHeads;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.8 第 8 层同轮两阶段与增量恢复执行引擎（规范 {@code 五、4}、{@code 五、7}、{@code 五、11}、
 * {@code 五、12 G1–G4}、{@code 五、14}、{@code 五、15}、{@code 五、16}、{@code 六}，
 * 逐函数对齐 {@code reference_run.py#ExecutionEngine}）：
 * <ul>
 *   <li>第一阶段（{@link #runPhase1ToFixedPoint()}）：按“优先级 1 全树前序 DFS 扫描单步新就绪校验 ->
 *       优先级 2 推进单个依赖已解锁 {@code "待处理"} 静态字段（复合单值与复合列表均以 {@code enterChild = false} /
 *       {@code enterChildren = false} 仅落地直接子实例不内联递归）”循环迭代至不动点，并在不动点统一结算待决矛盾重生成问题；</li>
 *   <li>第二阶段（{@link #runPhase2ReconstructAndComplete()}）：按后序自底向上执行终态还原检查与未归属即时冒泡；
 *       首次检出遗漏时合并记录 {@code p1}（首轮 {@code unassigned} 绝不落表），触发单次作废重建并回跳第一阶段推进新子树；
 *       收敛后全树最终冒泡、后序统一按四项充要条件完结实例，并在活跃根实例完成且无未结有效问题时将执行流转为
 *       {@code "已结束" / "完成"}；</li>
 *   <li>{@code run.resume} 增量预填（{@link #seedPreExecutedChecksForResume()}）：仅在 {@code "处理中"} 活跃实例上识别用户补充新确认字段
 *       （不失效已完结终态还原检查），按暂停前完结谓词与历史自然语言校验通过日志（类型校验精确匹配紧凑规范 {@code bindings}）
 *       预填已执行校验集合，确保绝不重抽已确认字段、绝不重跑已通过校验。</li>
 * </ul>
 */
public final class Stage5ExecutionEngine {

    private static final String DOWNSTREAM_RESET_VOID_REASON = "因上游依赖重新生成而作废";

    private static final Set<String> STATIC_ENGINE_FIELD_VALUE_KINDS = Set.of(
            "内置值类型",
            "静态复合类型",
            "引用"
    );

    private static final String SELECT_SUCCESS_NL_CHECK_LOGS_SQL = """
            SELECT call_kind,
                   instance_position,
                   prompt,
                   reply
            FROM ai_call_log
            WHERE execution_id = ?
              AND status = 'SUCCESS'
              AND reply IS NOT NULL
              AND call_kind IN (?, ?)
            ORDER BY id ASC
            """;

    private static final String SELECT_COMPOSITE_ROW_ID_SQL = """
            SELECT id
            FROM run_instance
            WHERE execution_id = ?
              AND ident = ?
              AND node_kind = 'COMPOSITE'
            """;

    private record ExecutedFieldCheckKey(String instanceId, String field, String checkAt) {
    }

    private record ExecutedTypeCheckKey(String instanceId, int checkIndex1Based) {
    }

    private record RegenFieldKey(String instanceId, String field) {
    }

    private record LoggedNlFieldPassKey(String fieldInstancePosition, String checkText) {
    }

    private record LoggedNlTypePassKey(String instancePosition, String checkText, String compactBindingsJson) {
    }

    private final ExecutionScheduleContext ctx;
    private final UnitRuntimeService unitService;
    private final ReconCoordinator reconCoordinator;
    private final String modelInstance;
    private final String promptVersion;
    private final ResolvedModelProvider provider;
    private final AiInvocationBackend backend;
    private final boolean isResume;

    private final Set<ExecutedFieldCheckKey> executedFieldChecks = new HashSet<>();
    private final Set<ExecutedTypeCheckKey> executedTypeChecks = new HashSet<>();
    private final Map<RegenFieldKey, ProblemSnapshot> pendingRegenInjections = new HashMap<>();
    private final Map<String, ProblemSnapshot> contradictionRegenLineage = new HashMap<>();
    private final Map<String, ProblemSnapshot> pendingContradictionP1 = new LinkedHashMap<>();
    private final Map<String, ProblemSnapshot> omissionRegenLineage = new HashMap<>();

    public Stage5ExecutionEngine(
            ExecutionScheduleContext ctx,
            UnitRuntimeService unitService,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend,
            boolean isResume
    ) {
        this.ctx = Objects.requireNonNull(ctx, "ctx");
        this.unitService = Objects.requireNonNull(unitService, "unitService");
        this.reconCoordinator = new ReconCoordinator(unitService);
        this.modelInstance = Objects.requireNonNull(modelInstance, "modelInstance");
        this.promptVersion = Objects.requireNonNull(promptVersion, "promptVersion");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.isResume = isResume;
    }

    /**
     * 驱动当前执行完成第一阶段与第二阶段推进，不在此处结转 {@code run_execution} 终态
     *（供调用方在完成问题结算等收尾动作后统一单次调用 {@link #finalizeExecutionEnding64()}）。
     */
    void runPhasesWithoutFinalizing() {
        try {
            if (isResume) {
                seedPreExecutedChecksForResume();
            }
            runPhase1ToFixedPoint();
            runPhase2ReconstructAndComplete();
        } catch (UnitException uex) {
            throw translateUnitException(uex);
        } catch (InstException iex) {
            throw translateInstException(iex);
        } catch (ProbException pex) {
            throw translateProbException(pex);
        } catch (SQLException sqlEx) {
            throw ExecutionScheduleContext.translateSqlException(sqlEx);
        }
    }

    /**
     * 驱动当前执行完成第一阶段与第二阶段闭环调度（或停在待引导/待确认暂缺暂停态），单次结转三分支结束状态并返回规范输出快照模型。
     */
    public RunExecuteResult runToCompletionOrPause() {
        runPhasesWithoutFinalizing();
        try {
            finalizeExecutionEnding64();

            InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
            if (activeRoot == null) {
                throw new IllegalStateException("执行收敛后未找到存活根实例: " + ctx.executionId());
            }
            String renderedRoot = InstanceSentenceRenderer.renderCompositeInstance(ctx, activeRoot.instanceId());
            List<InstanceSnapshot> instancesOut = ctx.queryAllCompositesOrdered();
            List<ProblemSnapshot> problemsOut = ctx.queryProblems();
            List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                    ctx.connection(),
                    ctx.executionRowId()
            );
            return new RunExecuteResult(
                    ctx.execution(),
                    activeRoot.instanceId(),
                    renderedRoot,
                    instancesOut,
                    problemsOut,
                    unassignedOut
            );
        } catch (UnitException uex) {
            throw translateUnitException(uex);
        } catch (InstException iex) {
            throw translateInstException(iex);
        } catch (ProbException pex) {
            throw translateProbException(pex);
        } catch (SQLException sqlEx) {
            throw ExecutionScheduleContext.translateSqlException(sqlEx);
        }
    }

    // =========================================================================
    // 1. run.resume 增量解锁边界预填（获批方案 5.5 节）
    // =========================================================================

    ReconCoordinator reconCoordinator() {
        return reconCoordinator;
    }

    void seedPreExecutedChecksForResume() throws SQLException {
        Set<String> userResolvedPositions = new HashSet<>();
        for (ProblemSnapshot p : ctx.queryProblems()) {
            if (p.outcome() == ProblemOutcome.RESOLVED_USER) {
                userResolvedPositions.add(p.position());
            }
        }

        List<InstanceSnapshot> activeInsts = new ArrayList<>();
        for (InstanceSnapshot r : ctx.queryAllCompositesOrdered()) {
            if (r.nodeKind() == InstanceNodeKind.COMPOSITE
                    && !r.voided()
                    && !InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(r.type())) {
                activeInsts.add(r);
            }
        }

        // 仅在 "处理中" 活跃业务复合实例上识别用户新补充确认的字段集合（不将其所在实例或祖先加入 reconstructInvalidated）
        Set<RegenFieldKey> newlySupplemented = new HashSet<>();
        for (InstanceSnapshot inst : activeInsts) {
            if (inst.status() != InstanceStatus.PROCESSING) {
                continue;
            }
            String ipos = inst.position();
            for (FieldStateSnapshot fRec : inst.fields()) {
                if (fRec.status() != FieldStatus.CONFIRMED) {
                    continue;
                }
                String fid = fRec.field();
                String fpos = ipos + "/" + fid;
                boolean isUserSrc = false;
                if (fRec.quantity() != Quantity.LIST) {
                    ExtractionResultSnapshot er = fRec.result();
                    if (er != null && er.source().kind() == ValueSourceKind.USER_SUPPLEMENT) {
                        isUserSrc = true;
                    }
                } else {
                    for (ExtractionResultSnapshot it : fRec.items()) {
                        if (it.source().kind() == ValueSourceKind.USER_SUPPLEMENT) {
                            isUserSrc = true;
                            break;
                        }
                    }
                }
                if (isUserSrc || userResolvedPositions.contains(fpos)) {
                    newlySupplemented.add(new RegenFieldKey(inst.instanceId(), fid));
                }
            }
        }

        // 扫描本执行已有 SUCCESS 自然语言字段校验与自然语言类型校验通过日志
        Set<LoggedNlFieldPassKey> loggedNlFieldPasses = new HashSet<>();
        Set<LoggedNlTypePassKey> loggedNlTypePasses = new HashSet<>();
        loadLoggedNaturalLanguagePasses(loggedNlFieldPasses, loggedNlTypePasses);

        for (InstanceSnapshot inst : activeInsts) {
            String iid = inst.instanceId();
            String ipos = inst.position();
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
            TypePlanEntry tPlan = requireTypePlan(inst.type());
            Map<String, BoundParam> boundParams = boundParams(inst);

            if (inst.status() == InstanceStatus.COMPLETED) {
                for (CheckPlanEntry cp : tPlan.checks()) {
                    if ("字段校验".equals(cp.kind()) && cp.field() != null) {
                        executedFieldChecks.add(new ExecutedFieldCheckKey(iid, cp.field(), cp.at()));
                    }
                }
                int tcCount = tPlan.typeChecks().size();
                for (int idx1 = 1; idx1 <= tcCount; idx1++) {
                    executedTypeChecks.add(new ExecutedTypeCheckKey(iid, idx1));
                }
                continue;
            }

            // 遍历全部 "已确认" 字段（不跳过 newlySupplemented 字段）
            for (FieldDef fDef : tDef.fields()) {
                String fid = fDef.identifier().value();
                Quantity fq = fDef.quantity();
                FieldStateSnapshot fRec = Objects.requireNonNull(DependencyPredicates.findFieldState(inst, fid));
                if (fRec.status() != FieldStatus.CONFIRMED) {
                    continue;
                }
                List<CheckDef> fCDefs = fDef.fieldChecks();
                List<CheckPlanEntry> fCPlans = tPlan.fieldChecks(fid);
                if (fCDefs.size() != fCPlans.size()) {
                    throw new StateRejectedException(
                            "执行计划字段校验条数 (" + fCPlans.size() + ") 与类型定义 (" + fCDefs.size() + ") 不一致: "
                                    + inst.type() + "#" + fid
                    );
                }

                if (fq == Quantity.OPTIONAL && fRec.result() == null) {
                    for (CheckPlanEntry cp : fCPlans) {
                        executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, cp.at()));
                    }
                    continue;
                }

                boolean isCompField = fDef.refTarget() == null
                        && !InstRuntimeService.SIX_VALUE_BUILTINS.contains(fDef.type().format());
                boolean isDirectUserScalar = newlySupplemented.contains(new RegenFieldKey(iid, fid)) && !isCompField;
                boolean selfPreReady = isDirectUserScalar || prePauseFieldReady(inst, fid, newlySupplemented);

                for (int i = 0; i < fCDefs.size(); i++) {
                    CheckDef cd = fCDefs.get(i);
                    CheckPlanEntry cp = fCPlans.get(i);
                    String at = cp.at();
                    if (fq == Quantity.LIST && fRec.items().isEmpty() && "每项".equals(cp.scope())) {
                        executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                        continue;
                    }
                    if ("表达式".equals(cp.form())) {
                        ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cd.content());
                        boolean extReady = true;
                        for (String uf : cp.usedFields()) {
                            if (!uf.equals(fid) && !prePauseFieldReady(inst, uf, newlySupplemented)) {
                                extReady = false;
                                break;
                            }
                        }
                        if (extReady) {
                            for (String pid : refs.paramHeads()) {
                                if (!prePauseParamReady(boundParams.get(pid), newlySupplemented)) {
                                    extReady = false;
                                    break;
                                }
                            }
                        }
                        boolean needSelf = refs.fieldHeads().contains(fid) || isCompField;
                        if (extReady && (!needSelf || selfPreReady)) {
                            executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                        }
                    } else {
                        if (loggedNlFieldPasses.contains(new LoggedNlFieldPassKey(ipos + "/" + fid, cd.content()))) {
                            executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                            continue;
                        }
                        List<BracePath> bps = UnitValueCodec.extractNlBracePaths(cd.content());
                        boolean usesSelfSub = false;
                        boolean extReady = true;
                        for (BracePath bp : bps) {
                            String head = bp.segments().get(0);
                            if (head.equals(fid)) {
                                if (bp.segments().size() >= 2) {
                                    usesSelfSub = true;
                                }
                            } else if (head.startsWith("$")) {
                                if (!prePauseParamReady(boundParams.get(head.substring(1)), newlySupplemented)) {
                                    extReady = false;
                                }
                            } else {
                                if (!prePauseFieldReady(inst, head, newlySupplemented)) {
                                    extReady = false;
                                }
                            }
                        }
                        if (isCompField && !usesSelfSub) {
                            if (extReady) {
                                executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                            }
                        } else if (selfPreReady && extReady) {
                            executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                        }
                    }
                }
            }

            // 预填暂停前早已执行通过的 type_checks
            List<CheckDef> tcDefs = tDef.typeChecks();
            List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
            if (tcDefs.size() != tcPlans.size()) {
                throw new StateRejectedException(
                        "执行计划类型校验条数 (" + tcPlans.size() + ") 与类型定义 (" + tcDefs.size() + ") 不一致: "
                                + inst.type()
                );
            }
            boolean hasNoPending = !ReconCoordinator.hasAnyPendingField(inst);
            for (int idx0 = 0; idx0 < tcDefs.size(); idx0++) {
                int idx1 = idx0 + 1;
                CheckDef tcd = tcDefs.get(idx0);
                CheckPlanEntry tcp = tcPlans.get(idx0);
                if ("表达式".equals(tcp.form())) {
                    ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(tcd.content());
                    boolean allReady = true;
                    for (String uf : tcp.usedFields()) {
                        if (!prePauseFieldReady(inst, uf, newlySupplemented)) {
                            allReady = false;
                            break;
                        }
                    }
                    if (allReady) {
                        for (String pid : refs.paramHeads()) {
                            if (!prePauseParamReady(boundParams.get(pid), newlySupplemented)) {
                                allReady = false;
                                break;
                            }
                        }
                    }
                    if (allReady) {
                        executedTypeChecks.add(new ExecutedTypeCheckKey(iid, idx1));
                    }
                } else {
                    if (!hasNoPending) {
                        continue;
                    }
                    List<BracePath> bps = UnitValueCodec.extractNlBracePaths(tcd.content());
                    boolean refsPreReady = true;
                    if (bps.isEmpty()) {
                        for (String fn : tPlan.fieldOrder()) {
                            if (!prePauseFieldReady(inst, fn, newlySupplemented)) {
                                refsPreReady = false;
                                break;
                            }
                        }
                    } else {
                        for (BracePath bp : bps) {
                            String head = bp.segments().get(0);
                            if (head.startsWith("$")) {
                                if (!prePauseParamReady(boundParams.get(head.substring(1)), newlySupplemented)) {
                                    refsPreReady = false;
                                    break;
                                }
                            } else if (!prePauseFieldReady(inst, head, newlySupplemented)) {
                                refsPreReady = false;
                                break;
                            }
                        }
                    }
                    if (refsPreReady) {
                        executedTypeChecks.add(new ExecutedTypeCheckKey(iid, idx1));
                        continue;
                    }
                    if (UnitRuntimeService.isTypeCheckReady(ctx, inst, tPlan, boundParams, tcd, tcp)) {
                        ArrayNode curBindings = UnitRuntimeService.buildNlTypeCheckBindings(
                                ctx,
                                inst,
                                tDef,
                                tPlan,
                                boundParams,
                                tcd
                        );
                        String curBindingsJson = CanonicalJsonPrinter.printCompactJsonNode(curBindings);
                        if (loggedNlTypePasses.contains(new LoggedNlTypePassKey(ipos, tcd.content(), curBindingsJson))) {
                            executedTypeChecks.add(new ExecutedTypeCheckKey(iid, idx1));
                        }
                    }
                }
            }
        }
    }

    private void loadLoggedNaturalLanguagePasses(
            Set<LoggedNlFieldPassKey> loggedNlFieldPasses,
            Set<LoggedNlTypePassKey> loggedNlTypePasses
    ) throws SQLException {
        String fieldCheckKind = AiCallKind.FIELD_CHECK_NL.label();
        String typeCheckKind = AiCallKind.TYPE_CHECK_NL.label();

        try (PreparedStatement ps = ctx.connection().prepareStatement(SELECT_SUCCESS_NL_CHECK_LOGS_SQL)) {
            ps.setLong(1, ctx.executionRowId());
            ps.setString(2, fieldCheckKind);
            ps.setString(3, typeCheckKind);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String callKind = rs.getString(1);
                    String instancePosition = rs.getString(2);
                    String prompt = rs.getString(3);
                    String reply = rs.getString(4);
                    if (callKind == null || instancePosition == null || prompt == null || reply == null) {
                        continue;
                    }
                    int nlIdx = prompt.indexOf('\n');
                    if (nlIdx < 0) {
                        continue;
                    }
                    final JsonNode pObj;
                    final JsonNode rObj;
                    try {
                        pObj = StrictJsonParser.parse(prompt.substring(nlIdx + 1), AiErrorCode.AI_OUTPUT_INVALID);
                        rObj = StrictJsonParser.parse(reply, AiErrorCode.AI_OUTPUT_INVALID);
                    } catch (AiException ignored) {
                        continue;
                    }
                    if (pObj == null || !pObj.isObject() || rObj == null || !rObj.isObject()) {
                        continue;
                    }
                    JsonNode concNode = rObj.get("conclusion");
                    JsonNode checkTextNode = pObj.get("check_text");
                    if (concNode == null
                            || !concNode.isTextual()
                            || !"是".equals(concNode.textValue())
                            || checkTextNode == null
                            || !checkTextNode.isTextual()) {
                        continue;
                    }
                    String checkText = checkTextNode.textValue();
                    if (fieldCheckKind.equals(callKind)) {
                        loggedNlFieldPasses.add(new LoggedNlFieldPassKey(instancePosition, checkText));
                    } else if (typeCheckKind.equals(callKind)) {
                        JsonNode bindingsNode = pObj.get("bindings");
                        String compactBindingsJson = CanonicalJsonPrinter.printCompactJsonNode(
                                bindingsNode != null ? bindingsNode : NullNode.getInstance()
                        );
                        loggedNlTypePasses.add(new LoggedNlTypePassKey(
                                instancePosition,
                                checkText,
                                compactBindingsJson
                        ));
                    }
                }
            }
        }
    }

    private boolean prePauseSubtreeReady(
            InstanceSnapshot cInst,
            Set<String> seen,
            Set<RegenFieldKey> newlySupplemented
    ) {
        if (cInst == null || cInst.nodeKind() != InstanceNodeKind.COMPOSITE || cInst.voided()) {
            return false;
        }
        if (seen.contains(cInst.instanceId())) {
            return true;
        }
        Set<String> nxt = new HashSet<>(seen);
        nxt.add(cInst.instanceId());

        for (FieldStateSnapshot fr : cInst.fields()) {
            if (fr.status() != FieldStatus.CONFIRMED
                    || newlySupplemented.contains(new RegenFieldKey(cInst.instanceId(), fr.field()))) {
                return false;
            }
            if (fr.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fr.result();
                if (er == null) {
                    continue;
                }
                ValueKind vk = er.valueKind();
                if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                    if (!prePauseSubtreeReady(ctx.findComposite(er.childInstanceId()), nxt, newlySupplemented)) {
                        return false;
                    }
                } else if (vk == ValueKind.REF) {
                    ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                    if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                        return false;
                    }
                    if (chased.isComposite()
                            && !prePauseSubtreeReady(chased.compositeChild(), nxt, newlySupplemented)) {
                        return false;
                    }
                }
            } else {
                for (ExtractionResultSnapshot it : fr.items()) {
                    ValueKind vk = it.valueKind();
                    if (vk == ValueKind.COMPOSITE) {
                        if (!prePauseSubtreeReady(ctx.findComposite(it.childInstanceId()), nxt, newlySupplemented)) {
                            return false;
                        }
                    } else if (vk == ValueKind.REF) {
                        ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                        if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                            return false;
                        }
                        if (chased.isComposite()
                                && !prePauseSubtreeReady(chased.compositeChild(), nxt, newlySupplemented)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private boolean prePauseFieldReady(
            InstanceSnapshot owner,
            String fid,
            Set<RegenFieldKey> newlySupplemented
    ) {
        if (newlySupplemented.contains(new RegenFieldKey(owner.instanceId(), fid))) {
            return false;
        }
        FieldStateSnapshot fr = DependencyPredicates.findFieldState(owner, fid);
        if (fr == null || fr.status() != FieldStatus.CONFIRMED) {
            return false;
        }
        if (fr.quantity() != Quantity.LIST) {
            ExtractionResultSnapshot er = fr.result();
            if (er == null) {
                return true;
            }
            ValueKind vk = er.valueKind();
            if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
                return prePauseSubtreeReady(ctx.findComposite(er.childInstanceId()), Set.of(), newlySupplemented);
            }
            if (vk == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(er.refTargetId());
                if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                    return false;
                }
                return !chased.isComposite()
                        || prePauseSubtreeReady(chased.compositeChild(), Set.of(), newlySupplemented);
            }
            return true;
        }

        for (ExtractionResultSnapshot it : fr.items()) {
            ValueKind vk = it.valueKind();
            if (vk == ValueKind.COMPOSITE) {
                if (!prePauseSubtreeReady(ctx.findComposite(it.childInstanceId()), Set.of(), newlySupplemented)) {
                    return false;
                }
            } else if (vk == ValueKind.REF) {
                ChasedActiveItem chased = ctx.chaseActiveListItem(it.refTargetId());
                if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                    return false;
                }
                if (chased.isComposite()
                        && !prePauseSubtreeReady(chased.compositeChild(), Set.of(), newlySupplemented)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean prePauseParamReady(
            BoundParam bp,
            Set<RegenFieldKey> newlySupplemented
    ) {
        if (bp == null) {
            return false;
        }
        if (BoundParam.PASSING_BY_VALUE.equals(bp.passingMode())) {
            return true;
        }
        for (String iid : bp.itemIds()) {
            ChasedActiveItem chased = ctx.chaseActiveListItem(iid);
            if (chased == null || chased.extraction().status() != FieldStatus.CONFIRMED) {
                return false;
            }
            if (chased.isComposite()
                    && !prePauseSubtreeReady(chased.compositeChild(), Set.of(), newlySupplemented)) {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // 2. 第一阶段：DFS + S4 推进与实时校验解锁至不动点（获批方案 5.3 节）
    // =========================================================================

    void runPhase1ToFixedPoint() throws SQLException {
        while (true) {
            if (scanAndExecuteReadyChecksOnce()) {
                continue;
            }
            if (advanceOneUnlockedPendingField()) {
                continue;
            }
            break;
        }

        // 第一阶段达不动点后，结算所有尚未失败结案的矛盾重建问题 p1
        if (pendingContradictionP1.isEmpty()) {
            return;
        }
        List<Map.Entry<String, ProblemSnapshot>> entries = new ArrayList<>(pendingContradictionP1.entrySet());
        pendingContradictionP1.clear();
        for (Map.Entry<String, ProblemSnapshot> entry : entries) {
            String newIid = entry.getKey();
            ProblemSnapshot p1 = entry.getValue();
            InstanceSnapshot cInst = ctx.findComposite(newIid);
            if (cInst == null || cInst.voided()) {
                continue;
            }
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(cInst.type());
            TypePlanEntry tPlan = requireTypePlan(cInst.type());
            Map<String, BoundParam> boundParams = boundParams(cInst);
            List<CheckDef> tcDefs = tDef.typeChecks();
            List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
            boolean anyDeferred = false;
            for (int i = 0; i < tcDefs.size(); i++) {
                if (!UnitRuntimeService.isTypeCheckReady(
                        ctx,
                        cInst,
                        tPlan,
                        boundParams,
                        tcDefs.get(i),
                        tcPlans.get(i)
                )) {
                    anyDeferred = true;
                    break;
                }
            }
            if (anyDeferred) {
                ctx.appendProblemStepOnConnection(
                        p1.problemId(),
                        "重新生成实例",
                        "已触发本实例重新生成，新实例存在未完结字段暂缓类型校验复核"
                );
            } else {
                ctx.appendProblemStepOnConnection(p1.problemId(), "重新生成实例", "自动重试通过");
                ctx.resolveProblemOnConnection(new ResolveProblemInput(
                        ctx.executionId(),
                        p1.problemId(),
                        "自动解决",
                        null,
                        null,
                        null
                ));
            }
        }
    }

    private boolean scanAndExecuteReadyChecksOnce() throws SQLException {
        for (InstanceSnapshot instSnap : activeDfsInstances()) {
            InstanceSnapshot inst = ctx.findComposite(instSnap.instanceId());
            if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
                continue;
            }
            String iid = inst.instanceId();
            String instPos = inst.position();
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
            TypePlanEntry tPlan = requireTypePlan(inst.type());
            Map<String, FieldDef> fDefMap = UnitRuntimeService.indexDeclaredFields(tDef);
            Map<String, BoundParam> boundParams = boundParams(inst);

            // 1. 先按 S4 field_order 扫描本实例已确认字段上尚未执行且现已满足就绪条件的 field_checks
            for (String fid : tPlan.fieldOrder()) {
                FieldStateSnapshot fRec = Objects.requireNonNull(DependencyPredicates.findFieldState(inst, fid));
                if (fRec.status() != FieldStatus.CONFIRMED) {
                    continue;
                }
                FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid));
                List<CheckPlanEntry> fCPlans = tPlan.fieldChecks(fid);
                Set<String> allAts = new HashSet<>(fCPlans.size());
                Set<String> unexecutedAts = new HashSet<>(fCPlans.size());
                for (CheckPlanEntry cp : fCPlans) {
                    allAts.add(cp.at());
                    if (!executedFieldChecks.contains(new ExecutedFieldCheckKey(iid, fid, cp.at()))) {
                        unexecutedAts.add(cp.at());
                    }
                }
                if (unexecutedAts.isEmpty()) {
                    continue;
                }

                Set<String> skipAts = new HashSet<>(allAts);
                skipAts.removeAll(unexecutedAts);

                FieldChecksOutcome fcOutcome = unitService.evaluatePostLandedFieldChecksOnConnection(
                        ctx,
                        inst,
                        tDef,
                        tPlan,
                        boundParams,
                        fDef,
                        skipAts,
                        null,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                for (String at : fcOutcome.executedAts()) {
                    executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                }

                if (!fcOutcome.passed()) {
                    CheckFailureInfo failInfo = Objects.requireNonNull(fcOutcome.failureInfo());
                    String fieldPos = instPos + "/" + fid;
                    FieldPlanEntry fPlan = Objects.requireNonNull(tPlan.field(fid));
                    boolean isCompField = "静态复合类型".equals(fPlan.valueKind());
                    if (isCompField) {
                        UnitRuntimeService.recordAndHandPostLandedCompositeCheckFailure(ctx, fieldPos, failInfo);
                        resetDownstreamFieldsAcrossAncestors(
                                Objects.requireNonNull(ctx.findComposite(iid)),
                                Set.of(fid)
                        );
                        return true;
                    }

                    ProblemSnapshot p1 = ctx.recordProblemOnConnection(new RecordProblemInput(
                            ctx.executionId(),
                            ProblemKind.UNCLEAR.label(),
                            fieldPos,
                            null,
                            failInfo.foundAt(),
                            failInfo.judgment(),
                            null
                    ));
                    inst = Objects.requireNonNull(ctx.findComposite(iid));
                    if (!failInfo.noRetryRelTime()
                            && !reconCoordinator.hasCompletedTerminalReconstruct(ctx, inst)
                            && UnitRuntimeService.canLocallyReextractUnusedFields(inst, tPlan, List.of(fid))
                            && !hasActiveAncestorConsumer(inst, Set.of(fid))) {
                        String retryAct = "选择".equals(fPlan.fillMode()) ? "重新选择" : "重新抽取";
                        InstanceSnapshot resetInst = ctx.putFieldOnConnection(new PutFieldInput(
                                iid,
                                fid,
                                FieldStatus.PENDING,
                                null,
                                null,
                                false,
                                null,
                                false,
                                null
                        ));
                        List<DeferredCheckEntry> deferredAfter = unitService.runSingleValueOrRefOnConnection(
                                ctx,
                                resetInst,
                                tDef,
                                tPlan,
                                boundParams,
                                fDef,
                                fPlan,
                                modelInstance,
                                promptVersion,
                                provider,
                                backend,
                                p1,
                                false,
                                p1
                        );
                        for (CheckPlanEntry cp : fCPlans) {
                            executedFieldChecks.remove(new ExecutedFieldCheckKey(iid, fid, cp.at()));
                        }
                        InstanceSnapshot afterInst = Objects.requireNonNull(ctx.findComposite(iid));
                        FieldStateSnapshot afterField =
                                Objects.requireNonNull(DependencyPredicates.findFieldState(afterInst, fid));
                        if (afterField.status() == FieldStatus.CONFIRMED) {
                            Set<String> defAts = new HashSet<>(deferredAfter.size());
                            for (DeferredCheckEntry d : deferredAfter) {
                                defAts.add(d.at());
                            }
                            for (CheckPlanEntry cp : fCPlans) {
                                if (!defAts.contains(cp.at())) {
                                    executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, cp.at()));
                                }
                            }
                            ctx.appendProblemStepOnConnection(p1.problemId(), retryAct, "自动重试通过");
                            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                                    ctx.executionId(),
                                    p1.problemId(),
                                    "自动解决",
                                    null,
                                    null,
                                    null
                            ));
                            invalidateChecksForChangedFields(afterInst, Set.of(fid));
                        } else {
                            resetDownstreamFieldsAcrossAncestors(afterInst, Set.of(fid));
                        }
                    } else {
                        String stepMsg = failInfo.noRetryRelTime()
                                ? "相对时间先后无法确定，不自动重试，直接请用户确认"
                                : "暂缓字段校验解锁后未通过，不原地重试，转交用户引导";
                        UnitRuntimeService.handProblemDirectlyToUser(
                                ctx,
                                p1.problemId(),
                                stepMsg,
                                List.of(fieldPos)
                        );
                        resetDownstreamFieldsAcrossAncestors(
                                Objects.requireNonNull(ctx.findComposite(iid)),
                                Set.of(fid)
                        );
                    }
                    return true;
                }

                if (!fcOutcome.executedAts().isEmpty()) {
                    return true;
                }
            }

            // 2. 再按声明顺序 1..k 扫描本实例尚未执行且现已满足判定时机与完结就绪的 type_checks
            List<CheckDef> tcDefs = tDef.typeChecks();
            List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
            for (int idx0 = 0; idx0 < tcDefs.size(); idx0++) {
                int idx1 = idx0 + 1;
                ExecutedTypeCheckKey tcKey = new ExecutedTypeCheckKey(iid, idx1);
                if (executedTypeChecks.contains(tcKey)) {
                    continue;
                }
                CheckDef tcd = tcDefs.get(idx0);
                CheckPlanEntry tcp = tcPlans.get(idx0);
                if (!UnitRuntimeService.isTypeCheckReady(ctx, inst, tPlan, boundParams, tcd, tcp)) {
                    continue;
                }

                executedTypeChecks.add(tcKey);
                SingleTypeCheckEvalOutcome tcRes = unitService.evaluateSingleReadyTypeCheckOnConnection(
                        ctx,
                        inst,
                        tDef,
                        tPlan,
                        boundParams,
                        tcd,
                        tcp,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                if (tcRes.passed()) {
                    return true;
                }

                handleTypeCheckFailureInEngine(inst, tDef, tPlan, boundParams, idx1, tcRes);
                return true;
            }
        }
        return false;
    }

    private void handleTypeCheckFailureInEngine(
            InstanceSnapshot inst,
            CompositeTypeDef tDef,
            TypePlanEntry tPlan,
            Map<String, BoundParam> boundParams,
            int idx1,
            SingleTypeCheckEvalOutcome tcRes
    ) throws SQLException {
        String iid = inst.instanceId();
        String instPos = inst.position();
        int tcTotal = tDef.typeChecks().size();

        // 防二次自动重建：若本实例已是由矛盾重生成出来的 C'，直交用户并将 1..tcTotal 全部记入 executedTypeChecks 止损
        if (contradictionRegenLineage.containsKey(iid)) {
            ProblemSnapshot causeP1 = contradictionRegenLineage.get(iid);
            pendingContradictionP1.remove(iid);
            ProblemSnapshot p2 = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    tcRes.problemKind().label(),
                    instPos,
                    null,
                    tcRes.foundAt(),
                    tcRes.judgment(),
                    causeP1.problemId()
            ));
            List<String> inv2 = tcRes.invFields().isEmpty() ? tPlan.fieldOrder() : tcRes.invFields();
            List<String> inv2Pos = UnitRuntimeService.toFieldInstancePositions(instPos, inv2);
            UnitRuntimeService.finalizeRetryFailureChain(
                    ctx,
                    causeP1.problemId(),
                    "重新生成实例",
                    p2,
                    inv2Pos
            );
            markAllTypeChecksExecutedForStopLoss(iid, tcTotal);
            resetDownstreamFieldsAcrossAncestors(
                    Objects.requireNonNull(ctx.findComposite(iid)),
                    new HashSet<>(inv2)
            );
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

        // 不同事件相对时间无法比较得 "不清楚" -> 不重试直交用户并止损
        if (tcRes.problemKind() == ProblemKind.UNCLEAR) {
            List<String> targets = tcRes.invFields().isEmpty() ? tPlan.fieldOrder() : tcRes.invFields();
            List<String> invPos = UnitRuntimeService.toFieldInstancePositions(instPos, targets);
            UnitRuntimeService.handProblemDirectlyToUser(
                    ctx,
                    p1.problemId(),
                    "相对时间先后无法确定，不自动重试，直接请用户确认",
                    invPos
            );
            markAllTypeChecksExecutedForStopLoss(iid, tcTotal);
            resetDownstreamFieldsAcrossAncestors(
                    Objects.requireNonNull(ctx.findComposite(iid)),
                    new HashSet<>(targets)
            );
            return;
        }

        List<String> invFields = tcRes.invFields();
        // 纯参数类型校验矛盾（invFields 为空）-> 全字段置待引导直交用户并止损
        if (invFields.isEmpty()) {
            List<String> allPos = UnitRuntimeService.toFieldInstancePositions(instPos, tPlan.fieldOrder());
            UnitRuntimeService.handProblemDirectlyToUser(
                    ctx,
                    p1.problemId(),
                    "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导",
                    allPos
            );
            markAllTypeChecksExecutedForStopLoss(iid, tcTotal);
            resetDownstreamFieldsAcrossAncestors(
                    Objects.requireNonNull(ctx.findComposite(iid)),
                    new HashSet<>(tPlan.fieldOrder())
            );
            return;
        }

        // 尚未完成终态还原检查且涉及字段全为无已处理下游消费者（含跨层祖先消费者）的单值值/单值引用字段 -> 单次局部重抽与复核
        InstanceSnapshot latestInst = Objects.requireNonNull(ctx.findComposite(iid));
        if (!reconCoordinator.hasCompletedTerminalReconstruct(ctx, latestInst)
                && UnitRuntimeService.canLocallyReextractUnusedFields(latestInst, tPlan, invFields)
                && !hasActiveAncestorConsumer(latestInst, new HashSet<>(invFields))) {
            LocalReextractOutcome reOutcome = unitService.executeLocalReextractForContradictionOnConnection(
                    ctx,
                    iid,
                    tDef,
                    tPlan,
                    boundParams,
                    p1,
                    invFields,
                    idx1,
                    modelInstance,
                    promptVersion,
                    provider,
                    backend
            );
            for (FieldCheckKey dfk : reOutcome.deferredFieldChecks()) {
                executedFieldChecks.remove(new ExecutedFieldCheckKey(iid, dfk.field(), dfk.checkAt()));
            }
            for (FieldCheckKey vfk : reOutcome.verifiedFieldChecks()) {
                executedFieldChecks.add(new ExecutedFieldCheckKey(iid, vfk.field(), vfk.checkAt()));
            }
            InstanceSnapshot postReInst = Objects.requireNonNull(ctx.findComposite(iid));
            Set<String> candidateBlocked = new HashSet<>(invFields);
            if (reOutcome.failedOtherFid() != null) {
                candidateBlocked.add(reOutcome.failedOtherFid());
            }
            Set<String> newlyBlocked = new HashSet<>();
            for (String candFid : candidateBlocked) {
                FieldStateSnapshot candSnap = DependencyPredicates.findFieldState(postReInst, candFid);
                if (candSnap != null
                        && (candSnap.status() == FieldStatus.AWAITING_GUIDE
                                || candSnap.status() == FieldStatus.BLOCKED)) {
                    newlyBlocked.add(candFid);
                }
            }
            if (!newlyBlocked.isEmpty()) {
                resetDownstreamFieldsAcrossAncestors(postReInst, newlyBlocked);
            } else {
                invalidateAncestorChecksForSubtree(postReInst);
            }

            if (reOutcome.resolved()) {
                for (Integer dtc : reOutcome.deferredTypeChecks()) {
                    executedTypeChecks.remove(new ExecutedTypeCheckKey(iid, dtc));
                }
                for (Integer vtc : reOutcome.verifiedTypeChecks()) {
                    executedTypeChecks.add(new ExecutedTypeCheckKey(iid, vtc));
                }
                List<CheckDef> tcDefs = tDef.typeChecks();
                List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
                Set<String> invSet = new HashSet<>(invFields);
                for (int restIdx = idx1 + 1; restIdx <= tcTotal; restIdx++) {
                    if (UnitRuntimeService.typeCheckReferencesAny(
                            tcDefs.get(restIdx - 1),
                            tcPlans.get(restIdx - 1),
                            invSet
                    )) {
                        executedTypeChecks.remove(new ExecutedTypeCheckKey(iid, restIdx));
                    }
                }
            } else {
                markAllTypeChecksExecutedForStopLoss(iid, tcTotal);
            }
            return;
        }

        // 其余非局部矛盾 -> 三步无冲突作废重建空 "处理中" 新实例 C'，交外层循环推进
        InstanceSnapshot newInst = regenerateInstanceForEngine(
                latestInst,
                "因问题 " + p1.problemId() + " 重新生成",
                invFields,
                p1
        );
        contradictionRegenLineage.put(newInst.instanceId(), p1);
        pendingContradictionP1.put(newInst.instanceId(), p1);
    }

    private void markAllTypeChecksExecutedForStopLoss(String instanceId, int tcTotal) {
        for (int restIdx = 1; restIdx <= tcTotal; restIdx++) {
            executedTypeChecks.add(new ExecutedTypeCheckKey(instanceId, restIdx));
        }
    }

    private boolean advanceOneUnlockedPendingField() throws SQLException {
        for (InstanceSnapshot instSnap : activeDfsInstances()) {
            InstanceSnapshot inst = ctx.findComposite(instSnap.instanceId());
            if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
                continue;
            }
            String iid = inst.instanceId();
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
            TypePlanEntry tPlan = requireTypePlan(inst.type());
            Map<String, FieldDef> fDefMap = UnitRuntimeService.indexDeclaredFields(tDef);
            Map<String, BoundParam> boundParams = boundParams(inst);

            for (String fid : tPlan.fieldOrder()) {
                FieldStateSnapshot fState = Objects.requireNonNull(DependencyPredicates.findFieldState(inst, fid));
                if (fState.status() != FieldStatus.PENDING) {
                    continue;
                }
                FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid));
                FieldPlanEntry fPlan = Objects.requireNonNull(tPlan.field(fid));
                String vk = fPlan.valueKind();
                if (!STATIC_ENGINE_FIELD_VALUE_KINDS.contains(vk)) {
                    continue;
                }
                DependencyPredicates.FieldDependencyClassification depCls =
                        DependencyPredicates.classifyFieldDependencies(ctx, inst, tPlan, boundParams, fid);
                if (depCls.isWait()) {
                    continue;
                }
                if (depCls.isCascadeMissing()) {
                    pendingRegenInjections.remove(new RegenFieldKey(iid, fid));
                    cascadeFieldToMissingTemp(
                            inst,
                            fid,
                            depCls.providedBy(),
                            depCls.provideWhen(),
                            "因上游字段暂缺级联而作废"
                    );
                    return true;
                }

                ProblemSnapshot injProb = pendingRegenInjections.remove(new RegenFieldKey(iid, fid));
                Quantity fq = fDef.quantity();
                List<CheckPlanEntry> fCPlans = tPlan.fieldChecks(fid);

                if (fq != Quantity.LIST && ("内置值类型".equals(vk) || "引用".equals(vk))) {
                    final List<DeferredCheckEntry> deferred;
                    if (fq == Quantity.REQUIRED) {
                        deferred = unitService.runLookupChainOnConnection(
                                ctx,
                                inst,
                                tDef,
                                tPlan,
                                boundParams,
                                fDef,
                                fPlan,
                                modelInstance,
                                promptVersion,
                                provider,
                                backend,
                                injProb
                        ).deferredChecks();
                    } else {
                        deferred = unitService.runSingleValueOrRefOnConnection(
                                ctx,
                                inst,
                                tDef,
                                tPlan,
                                boundParams,
                                fDef,
                                fPlan,
                                modelInstance,
                                promptVersion,
                                provider,
                                backend,
                                injProb,
                                true,
                                null
                        );
                    }
                    InstanceSnapshot afterInst = Objects.requireNonNull(ctx.findComposite(iid));
                    FieldStateSnapshot afterField =
                            Objects.requireNonNull(DependencyPredicates.findFieldState(afterInst, fid));
                    if (afterField.status() == FieldStatus.CONFIRMED) {
                        Set<String> defAts = new HashSet<>(deferred.size());
                        for (DeferredCheckEntry d : deferred) {
                            defAts.add(d.at());
                        }
                        for (CheckPlanEntry cp : fCPlans) {
                            if (!defAts.contains(cp.at())) {
                                executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, cp.at()));
                            }
                        }
                    }
                } else if (fq != Quantity.LIST && "静态复合类型".equals(vk)) {
                    CompositeCoreOutcome compOut = unitService.runCompositeFieldOnConnection(
                            ctx,
                            inst,
                            tDef,
                            tPlan,
                            boundParams,
                            fDef,
                            false,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            injProb
                    );
                    for (String at : compOut.executedCheckAts()) {
                        executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                    }
                } else {
                    ListCoreOutcome listOut = unitService.runListFieldOnConnection(
                            ctx,
                            inst,
                            tDef,
                            tPlan,
                            boundParams,
                            fDef,
                            fPlan,
                            false,
                            modelInstance,
                            promptVersion,
                            provider,
                            backend,
                            injProb
                    );
                    for (String at : listOut.executedCheckAts()) {
                        executedFieldChecks.add(new ExecutedFieldCheckKey(iid, fid, at));
                    }
                }
                return true;
            }
        }
        return false;
    }

    // =========================================================================
    // 3. 第二阶段：后序终态还原检查、遗漏重建回跳、未归属收敛与执行完结（获批方案 5.4 节）
    // =========================================================================

    void runPhase2ReconstructAndComplete() throws SQLException {
        Set<String> unsolvedOmissionInsts = new HashSet<>();
        Map<String, ProblemSnapshot> deferredOmissionP1 = new LinkedHashMap<>();

        while (true) {
            boolean restartedByOmissionRegen = false;

            for (InstanceSnapshot instSnap : activePostorderInstances()) {
                InstanceSnapshot inst = ctx.findComposite(instSnap.instanceId());
                if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
                    continue;
                }
                String iid = inst.instanceId();

                // 含 "待处理" 字段的实例暂缓还原检查
                if (ReconCoordinator.hasAnyPendingField(inst)) {
                    if (deferredOmissionP1.containsKey(iid)) {
                        ProblemSnapshot p1 = deferredOmissionP1.remove(iid);
                        ctx.appendProblemStepOnConnection(
                                p1.problemId(),
                                "重新生成实例",
                                "已触发本实例重新生成，新实例存在待处理字段暂缓复核"
                        );
                    }
                    continue;
                }

                // 已完成有效终态还原检查且未因下层变更失效的实例不重跑还原检查
                if (reconCoordinator.hasCompletedTerminalReconstruct(ctx, inst)) {
                    continue;
                }

                CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
                TypePlanEntry tPlan = requireTypePlan(inst.type());
                SingleReconstructOutcome outcome = reconCoordinator.runSingleReconstructCall(
                        ctx,
                        inst,
                        tDef,
                        tPlan,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );

                if (outcome.omitted().isEmpty()) {
                    if (deferredOmissionP1.containsKey(iid)) {
                        ProblemSnapshot p1 = deferredOmissionP1.remove(iid);
                        ctx.appendProblemStepOnConnection(p1.problemId(), "重新生成实例", "自动重试通过");
                        ctx.resolveProblemOnConnection(new ResolveProblemInput(
                                ctx.executionId(),
                                p1.problemId(),
                                "自动解决",
                                null,
                                null,
                                null
                        ));
                    }
                    inst = Objects.requireNonNull(ctx.findComposite(iid));
                    reconCoordinator.persistTerminalUnassignedRows(
                            ctx,
                            inst,
                            outcome.unassigned(),
                            outcome.coveredIntervalsByField()
                    );
                    reconCoordinator.bubbleAndReportUnassigned(ctx, inst);
                    continue;
                }

                // 检出非空 omitted
                if (omissionRegenLineage.containsKey(iid)) {
                    // 同一血统第 2 轮仍遗漏：不再二次重建，串联 p1 -> p2 交用户置待引导，落表第 2 轮终态 unassigned 并立即冒泡
                    ProblemSnapshot causeP1 = omissionRegenLineage.get(iid);
                    deferredOmissionP1.remove(iid);
                    OmissionProblemRecord p2Rec = reconCoordinator.recordOmissionProblem(
                            ctx,
                            inst,
                            tDef,
                            tPlan,
                            outcome.omitted(),
                            causeP1.problemId()
                    );
                    List<String> inv2Pos = UnitRuntimeService.toFieldInstancePositions(
                            inst.position(),
                            p2Rec.involvedFieldsS4()
                    );
                    UnitRuntimeService.finalizeRetryFailureChain(
                            ctx,
                            causeP1.problemId(),
                            "重新生成实例",
                            p2Rec.problem(),
                            inv2Pos
                    );
                    unsolvedOmissionInsts.add(iid);

                    inst = Objects.requireNonNull(ctx.findComposite(iid));
                    reconCoordinator.persistTerminalUnassignedRows(
                            ctx,
                            inst,
                            outcome.unassigned(),
                            outcome.coveredIntervalsByField()
                    );
                    reconCoordinator.bubbleAndReportUnassigned(ctx, inst);
                    continue;
                }

                // 首次检出遗漏：合并记录 p1（首轮 unassigned 绝不落表），单次重建新实例并立即回跳重跑第一阶段
                OmissionProblemRecord p1Rec = reconCoordinator.recordOmissionProblem(
                        ctx,
                        inst,
                        tDef,
                        tPlan,
                        outcome.omitted(),
                        null
                );
                ProblemSnapshot p1 = p1Rec.problem();
                InstanceSnapshot newInst = regenerateInstanceForEngine(
                        inst,
                        "因问题 " + p1.problemId() + " 重新生成",
                        p1Rec.involvedFieldsS4(),
                        p1
                );
                omissionRegenLineage.put(newInst.instanceId(), p1);
                deferredOmissionP1.entrySet().removeIf(e -> {
                    InstanceSnapshot snap = ctx.findComposite(e.getKey());
                    return snap == null || snap.voided();
                });
                unsolvedOmissionInsts.removeIf(k -> {
                    InstanceSnapshot snap = ctx.findComposite(k);
                    return snap == null || snap.voided();
                });
                deferredOmissionP1.put(newInst.instanceId(), p1);

                runPhase1ToFixedPoint();
                restartedByOmissionRegen = true;
                break;
            }

            if (!restartedByOmissionRegen) {
                break;
            }
        }

        // 循环收敛后：对活跃根实例再执行一次未归属汇总消去与根守卫上报
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot != null) {
            reconCoordinator.bubbleAndReportUnassigned(ctx, activeRoot);
        }

        // 按后序自底向上统一按四项充要条件完结实例
        for (InstanceSnapshot instSnap : activePostorderInstances()) {
            InstanceSnapshot inst = ctx.findComposite(instSnap.instanceId());
            if (inst == null || inst.voided() || inst.status() == InstanceStatus.COMPLETED) {
                continue;
            }
            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
            TypePlanEntry tPlan = requireTypePlan(inst.type());
            Map<String, BoundParam> boundParams = boundParams(inst);
            reconCoordinator.tryCompleteInstance58(
                    ctx,
                    inst,
                    tDef,
                    tPlan,
                    boundParams,
                    unsolvedOmissionInsts.contains(inst.instanceId())
            );
        }
    }

    /**
     * 步骤 6.4 执行级三分支结束判定（规范 五、16，对齐 {@code reference_run.py#ExecutionEngine._finalize_execution_ending_64}）：
     * <ol>
     *   <li>活跃业务复合实例树无 {@code 待处理}/{@code 待引导}/{@code 受阻}/{@code 暂缺} 字段，活跃根实例为 {@code 已完成}
     *       且无未结有效问题 -> {@code 已结束 / 完成}；</li>
     *   <li>活跃业务复合实例树无 {@code 待处理} 且无 {@code 待引导} 字段，且存在至少 1 个 {@code 受阻} 字段
     *       （即便同时存在 {@code 暂缺} 字段或已交给设计的问题） -> {@code 已结束 / 未完成}；</li>
     *   <li>其余情况（存在 {@code 待引导} 字段，或无 {@code 受阻} 但存在 {@code 暂缺} 字段等待人工确认） -> 保持 {@code 执行中}。</li>
     * </ol>
     */
    void finalizeExecutionEnding64() {
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            return;
        }
        boolean hasPending = false;
        boolean hasGuide = false;
        boolean hasBlocked = false;
        boolean hasMissing = false;
        for (InstanceSnapshot inst : activeDfsInstances()) {
            for (FieldStateSnapshot fRec : inst.fields()) {
                FieldStatus st = fRec.status();
                if (st == FieldStatus.PENDING) {
                    hasPending = true;
                } else if (st == FieldStatus.AWAITING_GUIDE) {
                    hasGuide = true;
                } else if (st == FieldStatus.BLOCKED) {
                    hasBlocked = true;
                } else if (st == FieldStatus.MISSING_TEMP) {
                    hasMissing = true;
                }
            }
        }

        List<ProblemSnapshot> execProbs = ctx.queryProblems();
        Set<String> supersededPids = new HashSet<>();
        for (ProblemSnapshot p : execProbs) {
            if (p.causeProblemId() != null) {
                supersededPids.add(p.causeProblemId());
            }
        }
        boolean hasUnresolvedEffectiveProblem = false;
        for (ProblemSnapshot p : execProbs) {
            if (p.outcome() == null && !supersededPids.contains(p.problemId())) {
                hasUnresolvedEffectiveProblem = true;
                break;
            }
        }

        if (!hasPending && !hasGuide && !hasBlocked && !hasMissing) {
            if (activeRoot.status() == InstanceStatus.COMPLETED && !hasUnresolvedEffectiveProblem) {
                ctx.completeExecutionOnConnection();
            }
        } else if (!hasPending && !hasGuide && hasBlocked) {
            ctx.markExecutionIncompleteOnConnection();
        }
    }

    // =========================================================================
    // 4. 活跃树遍历、重生成状态重置与校验失效传播辅助方法
    // =========================================================================

    List<InstanceSnapshot> activeDfsInstances() {
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            return List.of();
        }
        List<InstanceSnapshot> ordered = new ArrayList<>();
        walkPreorder(activeRoot, ordered);
        return ordered;
    }

    private void walkPreorder(InstanceSnapshot inst, List<InstanceSnapshot> ordered) {
        if (inst == null || inst.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return;
        }
        ordered.add(inst);
        TypePlanEntry tPlan = requireTypePlan(inst.type());
        for (String fid : tPlan.fieldOrder()) {
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(inst, fid);
            if (fRec == null) {
                continue;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er != null && er.valueKind() == ValueKind.COMPOSITE) {
                    walkPreorder(ctx.findComposite(er.childInstanceId()), ordered);
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        walkPreorder(ctx.findComposite(it.childInstanceId()), ordered);
                    }
                }
            }
        }
    }

    private List<InstanceSnapshot> activePostorderInstances() {
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            return List.of();
        }
        List<InstanceSnapshot> ordered = new ArrayList<>();
        walkPostorder(activeRoot, ordered);
        return ordered;
    }

    private void walkPostorder(InstanceSnapshot inst, List<InstanceSnapshot> ordered) {
        if (inst == null || inst.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return;
        }
        TypePlanEntry tPlan = requireTypePlan(inst.type());
        for (String fid : tPlan.fieldOrder()) {
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(inst, fid);
            if (fRec == null) {
                continue;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er != null && er.valueKind() == ValueKind.COMPOSITE) {
                    walkPostorder(ctx.findComposite(er.childInstanceId()), ordered);
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        walkPostorder(ctx.findComposite(it.childInstanceId()), ordered);
                    }
                }
            }
        }
        ordered.add(inst);
    }

    Map<String, BoundParam> boundParams(InstanceSnapshot inst) {
        return DependencyPredicates.deriveBoundParamsAlongAncestors(ctx, inst);
    }

    private TypePlanEntry requireTypePlan(String typeName) {
        TypePlanEntry tp = ctx.planIndex().typePlan(typeName);
        if (tp == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + typeName);
        }
        return tp;
    }

    void invalidateChecksForChangedFields(InstanceSnapshot inst, Set<String> changedFids) {
        String iid = inst.instanceId();
        CompositeTypeDef tDef = ctx.requireCompositeTypeDef(inst.type());
        TypePlanEntry tPlan = requireTypePlan(inst.type());

        for (FieldDef fDef : tDef.fields()) {
            String fid = fDef.identifier().value();
            if (changedFids.contains(fid)) {
                continue;
            }
            List<CheckDef> fCDefs = fDef.fieldChecks();
            List<CheckPlanEntry> fCPlans = tPlan.fieldChecks(fid);
            for (int i = 0; i < fCDefs.size(); i++) {
                if (UnitRuntimeService.fieldCheckReferencesAny(fCDefs.get(i), fCPlans.get(i), changedFids)) {
                    executedFieldChecks.remove(new ExecutedFieldCheckKey(iid, fid, fCPlans.get(i).at()));
                }
            }
        }

        List<CheckDef> tcDefs = tDef.typeChecks();
        List<CheckPlanEntry> tcPlans = tPlan.typeChecks();
        for (int i = 0; i < tcDefs.size(); i++) {
            if (UnitRuntimeService.typeCheckReferencesAny(tcDefs.get(i), tcPlans.get(i), changedFids)) {
                executedTypeChecks.remove(new ExecutedTypeCheckKey(iid, i + 1));
            }
        }

        invalidateAncestorChecksForSubtree(inst);
    }

    private void invalidateAncestorChecksForSubtree(InstanceSnapshot inst) {
        if (inst.parentInstanceId() == null) {
            return;
        }
        InstanceSnapshot pInst = ctx.findComposite(inst.parentInstanceId());
        if (pInst == null
                || pInst.voided()
                || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(pInst.type())) {
            return;
        }
        if (pInst.status() == InstanceStatus.COMPLETED) {
            ctx.reopenCompletedInstanceToProcessingOnConnection(pInst.instanceId());
            pInst = Objects.requireNonNull(ctx.findComposite(pInst.instanceId()));
        }
        String pInstId = pInst.instanceId();
        reconCoordinator.invalidateInstanceReconstructState(pInstId);

        String pf = inst.parentField();
        CompositeTypeDef pDef = ctx.requireCompositeTypeDef(pInst.type());
        TypePlanEntry pTp = requireTypePlan(pInst.type());
        FieldDef pfDef = Objects.requireNonNull(UnitRuntimeService.findDeclaredField(pDef, pf));
        List<CheckDef> pfCDefs = pfDef.fieldChecks();
        List<CheckPlanEntry> pfCPlans = pTp.fieldChecks(pf);
        for (int i = 0; i < pfCDefs.size(); i++) {
            CheckDef cd = pfCDefs.get(i);
            CheckPlanEntry cp = pfCPlans.get(i);
            if ("表达式".equals(cp.form())) {
                executedFieldChecks.remove(new ExecutedFieldCheckKey(pInstId, pf, cp.at()));
            } else {
                List<BracePath> bps = UnitValueCodec.extractNlBracePaths(cd.content());
                for (BracePath bp : bps) {
                    if (bp.segments().get(0).equals(pf) && bp.segments().size() >= 2) {
                        executedFieldChecks.remove(new ExecutedFieldCheckKey(pInstId, pf, cp.at()));
                        break;
                    }
                }
            }
        }

        invalidateChecksForChangedFields(pInst, Set.of(pf));
    }

    void cascadeFieldToMissingTemp(
            InstanceSnapshot instInitial,
            String fid,
            String provBy,
            String provWhen,
            String voidReason
    ) throws SQLException {
        if (provBy.length() > InstRuntimeService.MAX_MISSING_META_LENGTH
                || provWhen.length() > InstRuntimeService.MAX_MISSING_META_LENGTH) {
            throw new RunException(
                    RunErrorCode.STORAGE_CONFLICT,
                    "暂缺提供人或提供时间超过 255 列宽上限"
            );
        }
        String hostId = instInitial.instanceId();
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(hostId));
        if (inst.status() == InstanceStatus.COMPLETED) {
            ctx.reopenCompletedInstanceToProcessingOnConnection(hostId);
            inst = Objects.requireNonNull(ctx.findComposite(hostId));
        }

        FieldStateSnapshot fRec = Objects.requireNonNull(DependencyPredicates.findFieldState(inst, fid));
        if (fRec.result() != null || (fRec.items() != null && !fRec.items().isEmpty())) {
            long hostRowId = findCompositeRowIdOrThrow(ctx.connection(), ctx.executionRowId(), hostId);
            List<Long> voidedRows = ctx.instService().voidAndResetFieldForPropagationOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    hostId,
                    fid,
                    voidReason,
                    hostRowId
            );
            ctx.invalidateInstancesCache();
            if (!voidedRows.isEmpty()) {
                List<String> voidedIdents = ctx.instService().backfillVoidedByAndListIdentsOrderedOnConnection(
                        ctx.connection(),
                        ctx.executionRowId(),
                        voidedRows,
                        hostRowId
                );
                ctx.invalidateInstancesCache();
                discardVoidedSessionKeys(new HashSet<>(voidedIdents));
            }
        }

        ctx.putFieldOnConnection(new PutFieldInput(
                hostId,
                fid,
                FieldStatus.MISSING_TEMP,
                provBy,
                provWhen,
                false,
                null,
                false,
                null
        ));

        TypePlanEntry tPlan = requireTypePlan(inst.type());
        for (CheckPlanEntry cp : tPlan.fieldChecks(fid)) {
            executedFieldChecks.remove(new ExecutedFieldCheckKey(hostId, fid, cp.at()));
        }

        reconCoordinator.invalidateInstanceReconstructState(hostId);
        invalidateChecksForChangedFields(Objects.requireNonNull(ctx.findComposite(hostId)), Set.of(fid));
    }

    boolean hasActiveAncestorConsumer(InstanceSnapshot inst, Set<String> targetFids) {
        List<InstanceSnapshot> chainUp = new ArrayList<>();
        chainUp.add(inst);
        String curPid = inst.parentInstanceId();
        while (curPid != null) {
            InstanceSnapshot pRow = ctx.findComposite(curPid);
            if (pRow == null || pRow.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(pRow.type())) {
                break;
            }
            chainUp.add(pRow);
            curPid = pRow.parentInstanceId();
        }

        for (int ancDepth = 1; ancDepth < chainUp.size(); ancDepth++) {
            InstanceSnapshot anc = chainUp.get(ancDepth);
            TypePlanEntry ancTp = requireTypePlan(anc.type());
            List<String> mountSegs = new ArrayList<>(ancDepth);
            for (int d = ancDepth - 1; d >= 0; d--) {
                mountSegs.add(chainUp.get(d).parentField());
            }
            String originFid = mountSegs.get(0);
            List<String> fo = ancTp.fieldOrder();
            int originIdx = fo.indexOf(originFid);
            if (originIdx < 0) {
                continue;
            }

            for (int fi = originIdx + 1; fi < fo.size(); fi++) {
                String fAfter = fo.get(fi);
                FieldStateSnapshot fRec = DependencyPredicates.findFieldState(anc, fAfter);
                if (fRec == null) {
                    continue;
                }
                boolean wasTouched = fRec.status() != FieldStatus.PENDING
                        || fRec.result() != null
                        || (fRec.items() != null && !fRec.items().isEmpty());
                if (!wasTouched) {
                    continue;
                }
                for (DependencyEdge dep : ancTp.dependenciesToField(fAfter)) {
                    if (!"字段".equals(dep.fromKind())) {
                        continue;
                    }
                    List<String> fp = dep.fromPath();
                    if (fp.size() > mountSegs.size() && fp.subList(0, mountSegs.size()).equals(mountSegs)) {
                        if (targetFids.contains(fp.get(mountSegs.size()))) {
                            return true;
                        }
                    } else if (fp.size() <= mountSegs.size() && fp.equals(mountSegs.subList(0, fp.size()))) {
                        if ("传参".equals(dep.kind())) {
                            FieldPlanEntry tfPlan = Objects.requireNonNull(ancTp.field(fAfter));
                            boolean isByVal = true;
                            if ("静态复合类型".equals(tfPlan.valueKind())) {
                                TypePlanEntry targetTp = requireTypePlan(tfPlan.target());
                                ParamPlanEntry pm = Objects.requireNonNull(targetTp.param(dep.toParam()));
                                isByVal = BoundParam.PASSING_BY_VALUE.equals(pm.passingMode());
                            }
                            if (isByVal) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private void resetDownstreamFieldsAcrossAncestors(
            InstanceSnapshot instInitial,
            Set<String> blockedFids
    ) throws SQLException {
        String hostId = instInitial.instanceId();
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(hostId));
        TypePlanEntry tPlan = requireTypePlan(inst.type());
        List<String> fo = tPlan.fieldOrder();

        Set<String> affectedHere = new HashSet<>();
        int minIdx = Integer.MAX_VALUE;
        for (String bf : blockedFids) {
            int idx = fo.indexOf(bf);
            if (idx >= 0) {
                affectedHere.add(bf);
                if (idx < minIdx) {
                    minIdx = idx;
                }
            }
        }
        if (affectedHere.isEmpty()) {
            return;
        }

        if (inst.status() == InstanceStatus.COMPLETED) {
            ctx.reopenCompletedInstanceToProcessingOnConnection(hostId);
            inst = Objects.requireNonNull(ctx.findComposite(hostId));
        }
        reconCoordinator.invalidateInstanceReconstructState(hostId);

        Long hostRowId = null;
        List<Long> newlyVoidedHere = new ArrayList<>();
        for (int fi = minIdx + 1; fi < fo.size(); fi++) {
            String depF = fo.get(fi);
            if (affectedHere.contains(depF)) {
                continue;
            }
            boolean dependsOnAffected = false;
            for (DependencyEdge d : tPlan.dependenciesToField(depF)) {
                if ("字段".equals(d.fromKind()) && affectedHere.contains(d.fromField())) {
                    dependsOnAffected = true;
                    break;
                }
            }
            if (!dependsOnAffected) {
                continue;
            }
            affectedHere.add(depF);

            FieldStateSnapshot dRec = Objects.requireNonNull(DependencyPredicates.findFieldState(inst, depF));
            boolean touched = dRec.status() != FieldStatus.PENDING
                    || dRec.result() != null
                    || (dRec.items() != null && !dRec.items().isEmpty());
            if (touched) {
                if (hostRowId == null) {
                    hostRowId = findCompositeRowIdOrThrow(ctx.connection(), ctx.executionRowId(), hostId);
                }
                List<Long> voidedRows = ctx.instService().voidAndResetFieldForPropagationOnConnection(
                        ctx.connection(),
                        ctx.executionRowId(),
                        hostId,
                        depF,
                        DOWNSTREAM_RESET_VOID_REASON,
                        hostRowId
                );
                newlyVoidedHere.addAll(voidedRows);
                ctx.invalidateInstancesCache();
                inst = Objects.requireNonNull(ctx.findComposite(hostId));
                for (CheckPlanEntry cp : tPlan.fieldChecks(depF)) {
                    executedFieldChecks.remove(new ExecutedFieldCheckKey(hostId, depF, cp.at()));
                }
            }
        }

        if (!newlyVoidedHere.isEmpty()) {
            List<String> voidedIdents = ctx.instService().backfillVoidedByAndListIdentsOrderedOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    newlyVoidedHere,
                    Objects.requireNonNull(hostRowId)
            );
            ctx.invalidateInstancesCache();
            discardVoidedSessionKeys(new HashSet<>(voidedIdents));
        }

        inst = Objects.requireNonNull(ctx.findComposite(hostId));
        invalidateChecksForChangedFields(inst, affectedHere);

        List<InstanceSnapshot> nodesByLevel = new ArrayList<>();
        List<Set<String>> affectedByLevel = new ArrayList<>();
        nodesByLevel.add(inst);
        affectedByLevel.add(new HashSet<>(affectedHere));
        InstanceSnapshot curChild = inst;

        while (curChild.parentInstanceId() != null) {
            String ancId = curChild.parentInstanceId();
            InstanceSnapshot anc = ctx.findComposite(ancId);
            if (anc == null || anc.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(anc.type())) {
                break;
            }
            if (anc.status() == InstanceStatus.COMPLETED) {
                ctx.reopenCompletedInstanceToProcessingOnConnection(ancId);
                anc = Objects.requireNonNull(ctx.findComposite(ancId));
            }
            reconCoordinator.invalidateInstanceReconstructState(ancId);

            TypePlanEntry ancTp = requireTypePlan(anc.type());
            String originFid = curChild.parentField();
            List<String> ancFo = ancTp.fieldOrder();
            int originFoIdx = ancFo.indexOf(originFid);
            if (originFoIdx < 0) {
                break;
            }

            Set<String> ancNewlyAffected = new HashSet<>();
            Long ancRowId = null;
            List<Long> newlyVoidedAnc = new ArrayList<>();

            for (int fi = originFoIdx + 1; fi < ancFo.size(); fi++) {
                String fAfter = ancFo.get(fi);
                boolean depends = false;
                for (DependencyEdge dep : ancTp.dependenciesToField(fAfter)) {
                    if (!"字段".equals(dep.fromKind())) {
                        continue;
                    }
                    String ff = dep.fromField();
                    if (ancNewlyAffected.contains(ff)) {
                        depends = true;
                        break;
                    }
                    if (originFid.equals(ff)) {
                        List<String> fp = dep.fromPath();
                        if (fp.size() == 1) {
                            FieldStateSnapshot originRec = DependencyPredicates.findFieldState(anc, originFid);
                            boolean originNotConfirmed =
                                    originRec == null || originRec.status() != FieldStatus.CONFIRMED;
                            boolean isByVal = false;
                            if ("传参".equals(dep.kind())) {
                                FieldPlanEntry tfPlan = Objects.requireNonNull(ancTp.field(fAfter));
                                isByVal = true;
                                if ("静态复合类型".equals(tfPlan.valueKind())) {
                                    TypePlanEntry targetTp = requireTypePlan(tfPlan.target());
                                    ParamPlanEntry pm = Objects.requireNonNull(targetTp.param(dep.toParam()));
                                    isByVal = BoundParam.PASSING_BY_VALUE.equals(pm.passingMode());
                                }
                            }
                            if (originNotConfirmed || isByVal) {
                                depends = true;
                                break;
                            }
                        } else {
                            int lvl = nodesByLevel.size() - 1;
                            for (int si = 1; si < fp.size(); si++) {
                                if (lvl < 0) {
                                    break;
                                }
                                String segK = fp.get(si);
                                if (affectedByLevel.get(lvl).contains(segK)) {
                                    depends = true;
                                    break;
                                }
                                if (lvl > 0 && segK.equals(nodesByLevel.get(lvl - 1).parentField())) {
                                    lvl -= 1;
                                } else {
                                    break;
                                }
                            }
                            if (depends) {
                                break;
                            }
                        }
                    }
                }

                if (!depends) {
                    continue;
                }
                ancNewlyAffected.add(fAfter);
                FieldStateSnapshot dRec = Objects.requireNonNull(DependencyPredicates.findFieldState(anc, fAfter));
                boolean touched = dRec.status() != FieldStatus.PENDING
                        || dRec.result() != null
                        || (dRec.items() != null && !dRec.items().isEmpty());
                if (touched) {
                    if (ancRowId == null) {
                        ancRowId = findCompositeRowIdOrThrow(ctx.connection(), ctx.executionRowId(), ancId);
                    }
                    List<Long> voidedRows = ctx.instService().voidAndResetFieldForPropagationOnConnection(
                            ctx.connection(),
                            ctx.executionRowId(),
                            ancId,
                            fAfter,
                            DOWNSTREAM_RESET_VOID_REASON,
                            ancRowId
                    );
                    newlyVoidedAnc.addAll(voidedRows);
                    ctx.invalidateInstancesCache();
                    anc = Objects.requireNonNull(ctx.findComposite(ancId));
                    for (CheckPlanEntry cp : ancTp.fieldChecks(fAfter)) {
                        executedFieldChecks.remove(new ExecutedFieldCheckKey(ancId, fAfter, cp.at()));
                    }
                }
            }

            if (!newlyVoidedAnc.isEmpty()) {
                List<String> voidedIdents = ctx.instService().backfillVoidedByAndListIdentsOrderedOnConnection(
                        ctx.connection(),
                        ctx.executionRowId(),
                        newlyVoidedAnc,
                        Objects.requireNonNull(ancRowId)
                );
                ctx.invalidateInstancesCache();
                discardVoidedSessionKeys(new HashSet<>(voidedIdents));
            }

            anc = Objects.requireNonNull(ctx.findComposite(ancId));
            Set<String> changedForChecks = new HashSet<>(ancNewlyAffected);
            changedForChecks.add(originFid);
            invalidateChecksForChangedFields(anc, changedForChecks);

            nodesByLevel.add(anc);
            affectedByLevel.add(ancNewlyAffected);
            curChild = anc;
        }
    }

    InstanceSnapshot regenerateInstanceForEngine(
            InstanceSnapshot targetInst,
            String startVoidReason,
            List<String> injectFields,
            ProblemSnapshot injectProbSnap
    ) throws SQLException {
        EngineRegeneratePrepareOutcome prep = unitService.prepareRegenerateForEngineOnConnection(
                ctx,
                targetInst,
                startVoidReason
        );
        String newId = prep.newInstanceId();

        for (EngineAncestorResetEntry reset : prep.ancestorResets()) {
            String pInstId = reset.ancestorInstanceId();
            String originFidInParent = reset.originFieldInParent();
            Set<String> affectedFields = reset.affectedFields();

            reconCoordinator.invalidateInstanceReconstructState(pInstId);

            InstanceSnapshot pInst = Objects.requireNonNull(ctx.findComposite(pInstId));
            CompositeTypeDef pDef = ctx.requireCompositeTypeDef(pInst.type());
            TypePlanEntry pTp = requireTypePlan(pInst.type());

            // 1. 失效 originFidInParent 上落地完结后才判定的表达式与引用 {本字段.子字段} 的延后自然语言 field_checks
            FieldDef pfDef = Objects.requireNonNull(UnitRuntimeService.findDeclaredField(pDef, originFidInParent));
            List<CheckDef> pfCDefs = pfDef.fieldChecks();
            List<CheckPlanEntry> pfCPlans = pTp.fieldChecks(originFidInParent);
            for (int i = 0; i < pfCDefs.size(); i++) {
                CheckDef cd = pfCDefs.get(i);
                CheckPlanEntry cp = pfCPlans.get(i);
                if ("表达式".equals(cp.form())) {
                    executedFieldChecks.remove(new ExecutedFieldCheckKey(pInstId, originFidInParent, cp.at()));
                } else {
                    List<BracePath> bps = UnitValueCodec.extractNlBracePaths(cd.content());
                    for (BracePath bp : bps) {
                        if (bp.segments().get(0).equals(originFidInParent) && bp.segments().size() >= 2) {
                            executedFieldChecks.remove(new ExecutedFieldCheckKey(pInstId, originFidInParent, cp.at()));
                            break;
                        }
                    }
                }
            }

            // 2. 失效受依赖波及重置的后序字段自身的全部 field_checks
            for (String affFid : affectedFields) {
                if (affFid.equals(originFidInParent)) {
                    continue;
                }
                for (CheckPlanEntry cp : pTp.fieldChecks(affFid)) {
                    executedFieldChecks.remove(new ExecutedFieldCheckKey(pInstId, affFid, cp.at()));
                }
            }

            // 3. 失效未重跑兄弟字段上引用了 affectedFields 的 field_checks 以及本层引用了 affectedFields 的 type_checks
            for (FieldDef fDef : pDef.fields()) {
                String fid = fDef.identifier().value();
                if (affectedFields.contains(fid)) {
                    continue;
                }
                List<CheckDef> fCDefs = fDef.fieldChecks();
                List<CheckPlanEntry> fCPlans = pTp.fieldChecks(fid);
                for (int i = 0; i < fCDefs.size(); i++) {
                    if (UnitRuntimeService.fieldCheckReferencesAny(fCDefs.get(i), fCPlans.get(i), affectedFields)) {
                        executedFieldChecks.remove(new ExecutedFieldCheckKey(pInstId, fid, fCPlans.get(i).at()));
                    }
                }
            }

            List<CheckDef> tcDefs = pDef.typeChecks();
            List<CheckPlanEntry> tcPlans = pTp.typeChecks();
            for (int i = 0; i < tcDefs.size(); i++) {
                if (UnitRuntimeService.typeCheckReferencesAny(tcDefs.get(i), tcPlans.get(i), affectedFields)) {
                    executedTypeChecks.remove(new ExecutedTypeCheckKey(pInstId, i + 1));
                }
            }
        }

        discardVoidedSessionKeys(new HashSet<>(prep.voidedIds()));

        if (injectProbSnap != null && injectFields != null && !injectFields.isEmpty()) {
            for (String fid : injectFields) {
                pendingRegenInjections.put(new RegenFieldKey(newId, fid), injectProbSnap);
            }
        }

        return Objects.requireNonNull(ctx.findComposite(newId));
    }

    void discardVoidedSessionKeys(Set<String> voidedIdentSet) {
        if (voidedIdentSet.isEmpty()) {
            return;
        }
        executedFieldChecks.removeIf(k -> voidedIdentSet.contains(k.instanceId()));
        executedTypeChecks.removeIf(k -> voidedIdentSet.contains(k.instanceId()));
        pendingRegenInjections.keySet().removeIf(k -> voidedIdentSet.contains(k.instanceId()));
        for (String vid : voidedIdentSet) {
            pendingContradictionP1.remove(vid);
        }
        reconCoordinator.discardVoidedInstancesState(voidedIdentSet);
    }

    private static long findCompositeRowIdOrThrow(
            Connection conn,
            long executionRowId,
            String instanceIdent
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_COMPOSITE_ROW_ID_SQL)) {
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

    // =========================================================================
    // 5. 单元层与底层异常向第 8 层 RunException 的白名单映射
    // =========================================================================

    private static RuntimeException translateUnitException(UnitException uex) {
        UnitErrorCode uCode = uex.errorCode();
        if (uex.isInvocationAiAborted()) {
            return switch (uCode) {
                case FAKE_AI_NO_MATCH -> new RunException(RunErrorCode.FAKE_AI_NO_MATCH, uex.getMessage(), uex);
                case AI_INVOCATION_FAILED -> new RunException(RunErrorCode.AI_INVOCATION_FAILED, uex.getMessage(), uex);
                case AI_OUTPUT_INVALID -> new RunException(RunErrorCode.AI_OUTPUT_INVALID, uex.getMessage(), uex);
                default -> new IllegalStateException("未列入第 8 层调用期 AI 白名单的 UnitErrorCode: " + uCode, uex);
            };
        }
        if (uCode == UnitErrorCode.STORAGE_CONFLICT) {
            return new RunException(RunErrorCode.STORAGE_CONFLICT, uex.getMessage(), uex);
        }
        return new IllegalStateException("第 8 层执行引擎出现未放行的内部 UnitErrorCode: " + uCode, uex);
    }

    private static RuntimeException translateInstException(InstException iex) {
        if (iex.code() == InstErrorCode.STORAGE_CONFLICT) {
            return new RunException(RunErrorCode.STORAGE_CONFLICT, iex.getMessage(), iex);
        }
        return new IllegalStateException("第 8 层执行引擎出现未放行的内部 InstErrorCode: " + iex.code(), iex);
    }

    private static RuntimeException translateProbException(ProbException pex) {
        if (pex.code() == ProbErrorCode.STORAGE_CONFLICT) {
            return new RunException(RunErrorCode.STORAGE_CONFLICT, pex.getMessage(), pex);
        }
        return new IllegalStateException("第 8 层执行引擎出现未放行的内部 ProbErrorCode: " + pex.code(), pex);
    }
}
