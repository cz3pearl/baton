package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiCallResult;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiException;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.AiOutputPostValidator;
import me.mzj.baton.lang.ai.AiRuntimeService.ResolvedModelProvider;
import me.mzj.baton.lang.ai.StrictJsonParser;
import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceMaterialEntry;
import me.mzj.baton.lang.inst.InstanceNodeKind;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.RecordProblemInput;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;
import me.mzj.baton.lang.prob.ResolveProblemInput;
import me.mzj.baton.lang.run.BoundParam;
import me.mzj.baton.lang.run.DependencyPredicates;
import me.mzj.baton.lang.run.DependencyPredicates.ComputedChildArguments;
import me.mzj.baton.lang.run.ExecutionScheduleContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.PlanSnapshotIndex.CheckPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.QuoteLocationResult;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.unit.ReconstructResult.CoveredEntry;
import me.mzj.baton.lang.unit.ReconstructResult.OmittedEntry;
import me.mzj.baton.lang.unit.RunUnassignedRepository.InstanceRangeIndex;
import me.mzj.baton.lang.unit.RunUnassignedRepository.MaterialRangeKey;
import me.mzj.baton.lang.unit.RunUnassignedRepository.StoredUnassignedRow;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot.UnassignedStatus;
import me.mzj.baton.lang.unit.UnitRuntimeService.RegenerateCoreOutcome;
import me.mzj.baton.lang.unit.UnitValueCodec.BracePath;
import me.mzj.baton.lang.unit.UnitValueCodec.ExprReferencedHeads;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 5.8 还原检查核心协调器（规范 {@code 五、14} 及联动章节 {@code 一、3}、{@code 五、7}、{@code 五、11}、
 * {@code 五、12 G1–G4}、{@code 五、15}、{@code 五、16}、{@code 六}，对齐 {@code reference_unit.py#ReconRuntime}）：
 * <ul>
 *   <li>供第 7 层 {@code unit.reconstruct} 与第 8 层 {@code Stage5ExecutionEngine} 同源共用；</li>
 *   <li>负责暂缓判定（含 {@code "待处理"} 字段零 AI 调用）、排除 {@code "待引导"}/{@code "受阻"} 字段并同源渲染组装句子发起
 *       {@code "还原检查"}、三类引文机械唯一定位、非空 {@code omitted} 合并记录实例级 {@code "遗漏"} 问题与单次无冲突作废重建
 *       （首轮同时返回的 {@code unassigned} 绝不写入 {@code run_unassigned}）、重生成后子孙自底向上还原检查、
 *       终态 {@code unassigned} 同实例区间幂等去重持久化、双向覆盖消去（{@code nextStart <= curEnd + 1} 闭区间合并，跳过直接派发复合字段）、
 *       根终态守卫上报 {@code "未归属"} 问题交设计，以及按四项充要条件将活跃业务复合实例置为 {@code "已完成"}。</li>
 * </ul>
 */
public final class ReconCoordinator {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String DEFAULT_UNASSIGNED_FALLBACK_REASON =
            "素材片段汇总至根实例仍未归属任何字段";

    private static final Set<String> GENERATION_CALL_KINDS = Set.of(
            AiCallKind.EXTRACT.label(),
            AiCallKind.SELECT.label(),
            AiCallKind.LOCATE_SOURCE.label(),
            AiCallKind.LIST_ITEMS.label(),
            AiCallKind.INFER.label()
    );

    private static final String SELECT_EXEC_LOGS_FOR_TERMINAL_CHECK_SQL = """
            SELECT id,
                   call_kind,
                   instance_position,
                   status
            FROM ai_call_log
            WHERE execution_id = ?
            ORDER BY id ASC
            """;

    private static final String SELECT_RECONSTRUCT_SUCCESS_REPLIES_DESC_SQL = """
            SELECT reply
            FROM ai_call_log
            WHERE execution_id = ?
              AND instance_position = ?
              AND call_kind = ?
              AND status = 'SUCCESS'
              AND reply IS NOT NULL
            ORDER BY id DESC
            """;

    private static final String SELECT_COMPOSITE_ROW_IDS_SQL = """
            SELECT id,
                   ident
            FROM run_instance
            WHERE execution_id = ?
              AND node_kind = 'COMPOSITE'
            """;

    private static final String SELECT_SINGLE_COMPOSITE_ROW_ID_SQL = """
            SELECT id
            FROM run_instance
            WHERE execution_id = ?
              AND ident = ?
              AND node_kind = 'COMPOSITE'
            """;

    private static final String SELECT_MATERIAL_DOC_META_SQL = """
            SELECT id,
                   doc_no,
                   char_count
            FROM run_material_doc
            WHERE execution_id = ?
            """;

    private static final String SELECT_PROBLEM_ROW_ID_BY_NO_SQL = """
            SELECT id
            FROM run_problem
            WHERE execution_id = ?
              AND problem_no = ?
            """;

    /**
     * 单个素材文档上的 1-based Unicode 码点闭区间 {@code [startPos, endPos]}。
     */
    public record DocInterval(int docNo, int startPos, int endPos) {
        public DocInterval {
            if (docNo < 1 || startPos < 1 || endPos < startPos) {
                throw new IllegalArgumentException(
                        "非法的文档区间: docNo=" + docNo + ", start=" + startPos + ", end=" + endPos
                );
            }
        }
    }

    /**
     * 同一素材文档上的 1-based 码点闭区间 {@code [start, end]}。
     */
    public record IntRange(int start, int end) {
        public IntRange {
            if (start < 1 || end < start) {
                throw new IllegalArgumentException("非法的闭区间: " + start + "~" + end);
            }
        }
    }

    /**
     * 机械定位后的单条未归属片段原始项。
     */
    public record LocatedUnassignedItem(String quote, String position, String reason) {
        public LocatedUnassignedItem {
            Objects.requireNonNull(quote, "quote");
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /**
     * 单轮 {@code "还原检查"} AI 调用与三类引文机械定位输出。
     */
    public record SingleReconstructOutcome(
            String renderedSentence,
            List<CoveredEntry> covered,
            List<OmittedEntry> omitted,
            List<LocatedUnassignedItem> unassigned,
            Map<String, List<DocInterval>> coveredIntervalsByField
    ) {
        public SingleReconstructOutcome {
            Objects.requireNonNull(renderedSentence, "renderedSentence");
            covered = List.copyOf(Objects.requireNonNull(covered, "covered"));
            omitted = List.copyOf(Objects.requireNonNull(omitted, "omitted"));
            unassigned = List.copyOf(Objects.requireNonNull(unassigned, "unassigned"));
            coveredIntervalsByField = copyCoveredMap(Objects.requireNonNull(
                    coveredIntervalsByField,
                    "coveredIntervalsByField"
            ));
        }
    }

    /**
     * 合并登记的实例级 {@code "遗漏"} 问题及按 {@code S4} 排序去重的涉及字段列表。
     */
    public record OmissionProblemRecord(ProblemSnapshot problem, List<String> involvedFieldsS4) {
        public OmissionProblemRecord {
            Objects.requireNonNull(problem, "problem");
            involvedFieldsS4 = List.copyOf(Objects.requireNonNull(involvedFieldsS4, "involvedFieldsS4"));
        }
    }

    private record InstPositionKey(String instanceId, String position) {
    }

    private record ExecLogSummaryRow(long id, String callKind, String instancePosition, String status) {
    }

    private record ExecDocMeta(long rowId, int docNo, int charCount) {
    }

    private final UnitRuntimeService unitService;
    private final Map<String, Map<String, List<DocInterval>>> terminalCoveredCache = new HashMap<>();
    private final Set<String> sessionReconstructed = new HashSet<>();
    private final Set<String> reconstructInvalidated = new HashSet<>();
    private final Map<InstPositionKey, String> unassignedReasonMemo = new HashMap<>();

    public ReconCoordinator(UnitRuntimeService unitService) {
        this.unitService = Objects.requireNonNull(unitService, "unitService");
    }

    public UnitRuntimeService unitService() {
        return unitService;
    }

    /**
     * 当活跃实例自身字段被局部重抽，或其下层子树发生重新生成时，失效该实例的当次会话终态还原检查缓存并标记需重新复核。
     */
    public void invalidateInstanceReconstructState(String instanceId) {
        if (instanceId == null) {
            return;
        }
        sessionReconstructed.remove(instanceId);
        terminalCoveredCache.remove(instanceId);
        reconstructInvalidated.add(instanceId);
    }

    /**
     * 清理已被作废实例在当前会话中的终态还原检查缓存状态。
     */
    public void discardVoidedInstancesState(Collection<String> voidedInstanceIds) {
        if (voidedInstanceIds == null || voidedInstanceIds.isEmpty()) {
            return;
        }
        for (String vid : voidedInstanceIds) {
            sessionReconstructed.remove(vid);
            terminalCoveredCache.remove(vid);
            reconstructInvalidated.remove(vid);
        }
    }

    // =========================================================================
    // 1. 第 7 层 unit.reconstruct 完整单实例协调流程（获批方案 4.2–4.5 节）
    // =========================================================================

    public ReconstructResult executeUnitReconstruct(
            ExecutionScheduleContext ctx,
            InstanceSnapshot initialInst,
            Map<String, Map<String, BoundParam>> paramsByInst,
            boolean bubbleUnassigned,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(initialInst, "initialInst");
        Objects.requireNonNull(paramsByInst, "paramsByInst");
        Objects.requireNonNull(backend, "backend");

        int prevProblemCount = ctx.queryProblems().size();
        InstanceSnapshot inst = Objects.requireNonNull(ctx.findComposite(initialInst.instanceId()));
        CompositeTypeDef typeDef = ctx.requireCompositeTypeDef(inst.type());
        TypePlanEntry typePlan = Objects.requireNonNull(ctx.planIndex().typePlan(inst.type()));

        // 1. 存在任一 "待处理" 字段 -> 零 AI 调用直接暂缓
        if (hasAnyPendingField(inst)) {
            List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                    ctx.connection(),
                    ctx.executionRowId()
            );
            return ReconstructResult.deferred(inst, unassignedOut, List.of());
        }

        // 2. 首轮还原检查
        SingleReconstructOutcome round1 = runSingleReconstructCall(
                ctx,
                inst,
                typeDef,
                typePlan,
                modelInstance,
                promptVersion,
                provider,
                backend
        );

        if (round1.omitted().isEmpty()) {
            persistTerminalUnassignedRows(
                    ctx,
                    inst,
                    round1.unassigned(),
                    round1.coveredIntervalsByField()
            );
            if (bubbleUnassigned) {
                bubbleAndReportUnassigned(ctx, inst);
            }
            inst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            Map<String, BoundParam> instBound = Objects.requireNonNull(paramsByInst.get(inst.instanceId()));
            tryCompleteInstance58(ctx, inst, typeDef, typePlan, instBound, false);

            InstanceSnapshot finalInst = Objects.requireNonNull(ctx.findComposite(inst.instanceId()));
            List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                    ctx.connection(),
                    ctx.executionRowId()
            );
            List<ProblemSnapshot> newProblems = sliceNewProblems(ctx.queryProblems(), prevProblemCount);
            return ReconstructResult.completedRound(
                    finalInst,
                    ReconstructResult.STATUS_PASSED,
                    round1.renderedSentence(),
                    round1.covered(),
                    List.of(),
                    unassignedOut,
                    newProblems
            );
        }

        // 3. 首轮检出非空 omitted：合并记录 1 条实例级 "遗漏" 问题 p1（首轮同时返回的 unassigned 绝不落表），触发单次本实例重建
        OmissionProblemRecord p1Rec = recordOmissionProblem(
                ctx,
                inst,
                typeDef,
                typePlan,
                round1.omitted(),
                null
        );
        ProblemSnapshot p1 = p1Rec.problem();
        String startVoidReason = "因问题 " + p1.problemId() + " 重新生成";

        RegenerateCoreOutcome regenOutcome = unitService.executeRegenerateCoreForOmission(
                ctx,
                inst,
                paramsByInst,
                startVoidReason,
                p1Rec.involvedFieldsS4(),
                p1,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
        discardVoidedInstancesState(regenOutcome.voidedIds());

        InstanceSnapshot newInst = Objects.requireNonNull(ctx.findComposite(regenOutcome.newTargetInstanceId()));
        // 将未重建的活跃严格祖先加入 reconstructInvalidated（清除其旧终态还原缓存）
        String curParentId = newInst.parentInstanceId();
        while (curParentId != null) {
            InstanceSnapshot anc = ctx.findComposite(curParentId);
            if (anc == null || anc.voided()) {
                break;
            }
            invalidateInstanceReconstructState(anc.instanceId());
            curParentId = anc.parentInstanceId();
        }

        Map<String, BoundParam> newBound = Objects.requireNonNull(paramsByInst.get(newInst.instanceId()));

        // 对新实例 newInst 下活跃严格业务复合子孙按后序自底向上执行单次还原检查
        reconstructDescendantsBottomUpAfterRegen(
                ctx,
                newInst,
                newBound,
                bubbleUnassigned,
                modelInstance,
                promptVersion,
                provider,
                backend
        );

        // 4. 新实例 newInst 第 2 轮（终态）分支结算
        newInst = Objects.requireNonNull(ctx.findComposite(newInst.instanceId()));
        if (hasAnyPendingField(newInst)) {
            // 分支 A：新实例含未解锁 "待处理" 字段，暂缓第 2 轮复核且不对 newInst 执行冒泡
            ctx.appendProblemStepOnConnection(
                    p1.problemId(),
                    "重新生成实例",
                    "已触发本实例重新生成，新实例存在待处理字段暂缓复核"
            );
            InstanceSnapshot finalNewInst = Objects.requireNonNull(ctx.findComposite(newInst.instanceId()));
            List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                    ctx.connection(),
                    ctx.executionRowId()
            );
            List<ProblemSnapshot> newProblems = sliceNewProblems(ctx.queryProblems(), prevProblemCount);
            return ReconstructResult.deferred(finalNewInst, unassignedOut, newProblems);
        }

        SingleReconstructOutcome round2 = runSingleReconstructCall(
                ctx,
                newInst,
                typeDef,
                typePlan,
                modelInstance,
                promptVersion,
                provider,
                backend
        );

        final String reconStatus;
        final boolean unsolvedOmission;
        if (round2.omitted().isEmpty()) {
            // 分支 B：第 2 轮无遗漏 -> p1 记自动解决
            ctx.appendProblemStepOnConnection(p1.problemId(), "重新生成实例", "自动重试通过");
            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                    ctx.executionId(),
                    p1.problemId(),
                    "自动解决",
                    null,
                    null,
                    null
            ));
            reconStatus = ReconstructResult.STATUS_PASSED_AFTER_RETRY;
            unsolvedOmission = false;
        } else {
            // 分支 C：第 2 轮仍存在遗漏 -> 不再二次重建，记录关联 p1 的 p2 转交用户并将遗漏字段置为 "待引导"
            OmissionProblemRecord p2Rec = recordOmissionProblem(
                    ctx,
                    newInst,
                    typeDef,
                    typePlan,
                    round2.omitted(),
                    p1.problemId()
            );
            List<String> inv2Positions = UnitRuntimeService.toFieldInstancePositions(
                    newInst.position(),
                    p2Rec.involvedFieldsS4()
            );
            UnitRuntimeService.finalizeRetryFailureChain(
                    ctx,
                    p1.problemId(),
                    "重新生成实例",
                    p2Rec.problem(),
                    inv2Positions
            );
            reconStatus = ReconstructResult.STATUS_FAILED_AWAITING_GUIDE;
            unsolvedOmission = true;
        }

        newInst = Objects.requireNonNull(ctx.findComposite(newInst.instanceId()));
        persistTerminalUnassignedRows(
                ctx,
                newInst,
                round2.unassigned(),
                round2.coveredIntervalsByField()
        );
        if (bubbleUnassigned) {
            bubbleAndReportUnassigned(ctx, newInst);
        }
        newInst = Objects.requireNonNull(ctx.findComposite(newInst.instanceId()));
        tryCompleteInstance58(ctx, newInst, typeDef, typePlan, newBound, unsolvedOmission);

        InstanceSnapshot finalNewInst = Objects.requireNonNull(ctx.findComposite(newInst.instanceId()));
        List<UnassignedRowSnapshot> unassignedOut = RunUnassignedRepository.querySnapshotsOfExecutionOrdered(
                ctx.connection(),
                ctx.executionRowId()
        );
        List<ProblemSnapshot> newProblems = sliceNewProblems(ctx.queryProblems(), prevProblemCount);
        return ReconstructResult.completedRound(
                finalNewInst,
                reconStatus,
                round2.renderedSentence(),
                round2.covered(),
                round2.omitted(),
                unassignedOut,
                newProblems
        );
    }

    // =========================================================================
    // 2. 单轮 "还原检查" 调用、三类划分与引文机械唯一定位（获批方案 4.2 节）
    // =========================================================================

    public static boolean hasAnyPendingField(InstanceSnapshot inst) {
        Objects.requireNonNull(inst, "inst");
        for (FieldStateSnapshot f : inst.fields()) {
            if (f.status() == FieldStatus.PENDING) {
                return true;
            }
        }
        return false;
    }

    public SingleReconstructOutcome runSingleReconstructCall(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(typeDef, "typeDef");
        Objects.requireNonNull(typePlan, "typePlan");

        if (hasAnyPendingField(inst)) {
            throw new IllegalStateException("含待处理字段的实例不可发起还原检查 AI 调用: " + inst.instanceId());
        }

        String renderedSentence = InstanceSentenceRenderer.renderCompositeInstance(ctx, inst.instanceId());

        List<String> materialPositions = new ArrayList<>(inst.materials().size());
        ArrayNode materialsArr = NF.arrayNode(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            materialPositions.add(m.position());
            MaterialReadResult slice = unitService.srcService().readDocOnConnection(
                    ctx.connection(),
                    ctx.executionRowId(),
                    ctx.executionId(),
                    m.position()
            );
            materialsArr.add(slice.text());
        }

        Map<String, FieldDef> fDefMap = UnitRuntimeService.indexDeclaredFields(typeDef);
        ArrayNode fieldsArr = NF.arrayNode();
        Set<String> allowedFieldIdents = new HashSet<>();
        for (String fid : typePlan.fieldOrder()) {
            FieldStateSnapshot fState = Objects.requireNonNull(UnitValueCodec.findFieldState(inst, fid));
            if (fState.status() == FieldStatus.AWAITING_GUIDE
                    || fState.status() == FieldStatus.BLOCKED
                    || fState.status() == FieldStatus.MISSING_TEMP) {
                continue;
            }
            FieldDef fDef = Objects.requireNonNull(fDefMap.get(fid));
            ObjectNode fm = NF.objectNode();
            fm.put("identifier", fid);
            fm.put("name", fDef.name());
            if (fDef.description() != null) {
                fm.put("description", fDef.description());
            }
            fieldsArr.add(fm);
            allowedFieldIdents.add(fid);
        }

        // 按 VerifyReconstructionCallContract 规定的 ["rendered_sentence", "materials", "fields"] 固定三键顺序构造
        ObjectNode aiInput = NF.objectNode();
        aiInput.put("rendered_sentence", renderedSentence);
        aiInput.set("materials", materialsArr);
        aiInput.set("fields", fieldsArr);

        String logInstancePosition = UnitRuntimeService.requireValidLogInstanceLevelPosition(inst);

        List<String> coveredPositions = new ArrayList<>();
        List<String> omittedPositions = new ArrayList<>();
        List<String> unassignedPositions = new ArrayList<>();

        AiOutputPostValidator postValidator = canonOut -> {
            coveredPositions.clear();
            omittedPositions.clear();
            unassignedPositions.clear();
            Map<InstPositionKey, String> localReasonMemo = new LinkedHashMap<>();

            JsonNode covArr = canonOut.get("covered");
            if (covArr != null && covArr.isArray()) {
                for (int i = 0; i < covArr.size(); i++) {
                    JsonNode cItem = covArr.get(i);
                    String fid = cItem.get("field").textValue();
                    if (!allowedFieldIdents.contains(fid)) {
                        throw new AiException(
                                AiErrorCode.AI_OUTPUT_INVALID,
                                "covered[" + i + "].field 不在传入 fields 清单内: " + fid
                        );
                    }
                    if (cItem.has("quote")) {
                        String pos = unitService.locateUniqueQuoteOrThrowAiInvalid(
                                ctx,
                                materialPositions,
                                cItem.get("quote").textValue()
                        );
                        coveredPositions.add(pos);
                    } else {
                        coveredPositions.add(null);
                    }
                }
            }

            JsonNode omiArr = canonOut.get("omitted");
            if (omiArr != null && omiArr.isArray()) {
                for (int i = 0; i < omiArr.size(); i++) {
                    JsonNode oItem = omiArr.get(i);
                    String fid = oItem.get("field").textValue();
                    if (!allowedFieldIdents.contains(fid)) {
                        throw new AiException(
                                AiErrorCode.AI_OUTPUT_INVALID,
                                "omitted[" + i + "].field 不在传入 fields 清单内: " + fid
                        );
                    }
                    String pos = unitService.locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            materialPositions,
                            oItem.get("quote").textValue()
                    );
                    omittedPositions.add(pos);
                }
            }

            JsonNode unaArr = canonOut.get("unassigned");
            if (unaArr != null && unaArr.isArray()) {
                for (int i = 0; i < unaArr.size(); i++) {
                    JsonNode uItem = unaArr.get(i);
                    String pos = unitService.locateUniqueQuoteOrThrowAiInvalid(
                            ctx,
                            materialPositions,
                            uItem.get("quote").textValue()
                    );
                    unassignedPositions.add(pos);
                    localReasonMemo.putIfAbsent(
                            new InstPositionKey(inst.instanceId(), pos),
                            uItem.get("reason").textValue()
                    );
                }
            }

            for (Map.Entry<InstPositionKey, String> memoEntry : localReasonMemo.entrySet()) {
                unassignedReasonMemo.putIfAbsent(memoEntry.getKey(), memoEntry.getValue());
            }
        };

        AiCallResult callResult = unitService.invokeAiOnConnection(
                ctx,
                AiCallKind.VERIFY_RECONSTRUCTION.label(),
                logInstancePosition,
                aiInput,
                modelInstance,
                promptVersion,
                provider,
                backend,
                postValidator
        );
        JsonNode aiOut = callResult.output();

        JsonNode covArr = aiOut.get("covered");
        List<CoveredEntry> coveredOut = new ArrayList<>(covArr.size());
        Map<String, List<DocInterval>> covIntervalsByField = new LinkedHashMap<>();
        for (int i = 0; i < covArr.size(); i++) {
            JsonNode cItem = covArr.get(i);
            String fid = cItem.get("field").textValue();
            String locatedPos = coveredPositions.get(i);
            if (locatedPos != null) {
                String quote = cItem.get("quote").textValue();
                coveredOut.add(CoveredEntry.withLocatedQuote(fid, quote, locatedPos));
                MaterialPosition mp = MaterialPosition.parse(locatedPos);
                covIntervalsByField
                        .computeIfAbsent(fid, k -> new ArrayList<>())
                        .add(new DocInterval(mp.doc(), mp.start(), mp.end()));
            } else {
                coveredOut.add(CoveredEntry.emptyFieldCovered(fid));
            }
        }

        JsonNode omiArr = aiOut.get("omitted");
        List<OmittedEntry> omittedOut = new ArrayList<>(omiArr.size());
        for (int i = 0; i < omiArr.size(); i++) {
            JsonNode oItem = omiArr.get(i);
            omittedOut.add(new OmittedEntry(
                    oItem.get("field").textValue(),
                    oItem.get("quote").textValue(),
                    omittedPositions.get(i),
                    oItem.get("reason").textValue()
            ));
        }

        JsonNode unaArr = aiOut.get("unassigned");
        List<LocatedUnassignedItem> unassignedOut = new ArrayList<>(unaArr.size());
        for (int i = 0; i < unaArr.size(); i++) {
            JsonNode uItem = unaArr.get(i);
            unassignedOut.add(new LocatedUnassignedItem(
                    uItem.get("quote").textValue(),
                    unassignedPositions.get(i),
                    uItem.get("reason").textValue()
            ));
        }

        return new SingleReconstructOutcome(
                renderedSentence,
                coveredOut,
                omittedOut,
                unassignedOut,
                covIntervalsByField
        );
    }

    // =========================================================================
    // 3. 遗漏问题合并登记与重生成后子孙自底向上还原检查（获批方案 4.3 节）
    // =========================================================================

    public OmissionProblemRecord recordOmissionProblem(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            List<OmittedEntry> omittedEntries,
            String causeProblemId
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(typeDef, "typeDef");
        Objects.requireNonNull(typePlan, "typePlan");
        if (omittedEntries == null || omittedEntries.isEmpty()) {
            throw new IllegalArgumentException("omittedEntries 不能为空");
        }

        Map<String, FieldDef> fDefMap = UnitRuntimeService.indexDeclaredFields(typeDef);
        List<String> evidence = new ArrayList<>(omittedEntries.size());
        Set<String> rawFieldSet = new HashSet<>(omittedEntries.size());
        for (OmittedEntry o : omittedEntries) {
            evidence.add(o.position());
            rawFieldSet.add(o.field());
        }

        final String combinedReason;
        if (omittedEntries.size() == 1) {
            combinedReason = omittedEntries.get(0).reason();
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < omittedEntries.size(); i++) {
                if (i > 0) {
                    sb.append('；');
                }
                OmittedEntry o = omittedEntries.get(i);
                FieldDef fDef = Objects.requireNonNull(fDefMap.get(o.field()));
                sb.append(fDef.name()).append('：').append(o.reason());
            }
            combinedReason = sb.toString();
        }
        if (combinedReason.length() > ProbRuntimeService.MAX_REASON_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "遗漏问题合并原因超过 2000 字符列宽上限: length=" + combinedReason.length()
            );
        }

        List<String> involvedS4 = new ArrayList<>(rawFieldSet.size());
        for (String fid : typePlan.fieldOrder()) {
            if (rawFieldSet.contains(fid)) {
                involvedS4.add(fid);
            }
        }

        ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                ctx.executionId(),
                ProblemKind.OMISSION.label(),
                inst.position(),
                null,
                FoundAtInput.ofVerification("还原检查"),
                JudgmentInput.ofJudgment("存在遗漏", evidence, combinedReason),
                causeProblemId
        ));
        return new OmissionProblemRecord(prob, involvedS4);
    }

    private void reconstructDescendantsBottomUpAfterRegen(
            ExecutionScheduleContext ctx,
            InstanceSnapshot rootSubInst,
            Map<String, BoundParam> rootSubBoundParams,
            boolean bubbleUnassigned,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        walkChildrenBottomUpAfterRegen(
                ctx,
                rootSubInst,
                rootSubBoundParams,
                bubbleUnassigned,
                modelInstance,
                promptVersion,
                provider,
                backend
        );
    }

    private void walkChildrenBottomUpAfterRegen(
            ExecutionScheduleContext ctx,
            InstanceSnapshot parentInstInitial,
            Map<String, BoundParam> parentBoundParams,
            boolean bubbleUnassigned,
            String modelInstance,
            String promptVersion,
            ResolvedModelProvider provider,
            AiInvocationBackend backend
    ) throws SQLException {
        InstanceSnapshot pInst = ctx.findComposite(parentInstInitial.instanceId());
        if (pInst == null || pInst.voided()) {
            return;
        }
        CompositeTypeDef pDef = ctx.requireCompositeTypeDef(pInst.type());

        for (FieldDef fDef : pDef.fields()) {
            pInst = ctx.findComposite(pInst.instanceId());
            if (pInst == null || pInst.voided()) {
                return;
            }
            String fid = fDef.identifier().value();
            FieldStateSnapshot fRec = UnitValueCodec.findFieldState(pInst, fid);
            if (fRec == null) {
                continue;
            }
            List<String> childIds = new ArrayList<>();
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er != null && er.valueKind() == ValueKind.COMPOSITE) {
                    childIds.add(er.childInstanceId());
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        childIds.add(it.childInstanceId());
                    }
                }
            }

            for (String cid : childIds) {
                InstanceSnapshot cInst = ctx.findComposite(cid);
                if (cInst == null
                        || cInst.voided()
                        || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(cInst.type())) {
                    continue;
                }
                TypePlanEntry cTp = ctx.planIndex().typePlan(cInst.type());
                if (cTp == null) {
                    throw new StateRejectedException("执行计划缺少下层复合类型条目: " + cInst.type());
                }
                pInst = Objects.requireNonNull(ctx.findComposite(pInst.instanceId()));
                ComputedChildArguments cComputed = DependencyPredicates.computeChildArguments(
                        ctx,
                        pInst,
                        pDef,
                        parentBoundParams,
                        fDef,
                        cTp
                );
                Map<String, BoundParam> cBound = cComputed.boundParams();

                walkChildrenBottomUpAfterRegen(
                        ctx,
                        cInst,
                        cBound,
                        bubbleUnassigned,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );

                cInst = ctx.findComposite(cid);
                if (cInst == null
                        || cInst.voided()
                        || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(cInst.type())) {
                    continue;
                }
                if (hasAnyPendingField(cInst)) {
                    continue;
                }

                CompositeTypeDef cDef = ctx.requireCompositeTypeDef(cInst.type());
                SingleReconstructOutcome cOut = runSingleReconstructCall(
                        ctx,
                        cInst,
                        cDef,
                        cTp,
                        modelInstance,
                        promptVersion,
                        provider,
                        backend
                );
                if (cOut.omitted().isEmpty()) {
                    persistTerminalUnassignedRows(
                            ctx,
                            cInst,
                            cOut.unassigned(),
                            cOut.coveredIntervalsByField()
                    );
                    if (bubbleUnassigned) {
                        bubbleAndReportUnassigned(ctx, cInst);
                    }
                    cInst = Objects.requireNonNull(ctx.findComposite(cid));
                    tryCompleteInstance58(ctx, cInst, cDef, cTp, cBound, false);
                } else {
                    // 父重生成期间子实例出现遗漏：不嵌套二次重建，不落表当轮子孙 unassigned，直接转交用户引导
                    OmissionProblemRecord cOm = recordOmissionProblem(
                            ctx,
                            cInst,
                            cDef,
                            cTp,
                            cOut.omitted(),
                            null
                    );
                    List<String> cFieldPositions = UnitRuntimeService.toFieldInstancePositions(
                            cInst.position(),
                            cOm.involvedFieldsS4()
                    );
                    UnitRuntimeService.handProblemDirectlyToUser(
                            ctx,
                            cOm.problem().problemId(),
                            "子实例在父实例重生成期间出现遗漏，转交用户引导",
                            cFieldPositions
                    );
                }
            }
        }
    }

    // =========================================================================
    // 4. 终态 unassigned 去重持久化、双向覆盖消去与根终态守卫上报（获批方案 4.4 节）
    // =========================================================================

    public void persistTerminalUnassignedRows(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            List<LocatedUnassignedItem> unassignedItems,
            Map<String, List<DocInterval>> coveredIntervalsByField
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(unassignedItems, "unassignedItems");
        Objects.requireNonNull(coveredIntervalsByField, "coveredIntervalsByField");

        String iid = inst.instanceId();
        reconstructInvalidated.remove(iid);
        sessionReconstructed.add(iid);
        terminalCoveredCache.put(iid, copyCoveredMap(coveredIntervalsByField));

        if (unassignedItems.isEmpty()) {
            return;
        }

        Connection conn = ctx.connection();
        long execRowId = ctx.executionRowId();
        long instanceRowId = findCompositeRowIdOrThrow(conn, execRowId, iid);
        Map<Integer, ExecDocMeta> docsByNo = loadExecDocMetaByNo(conn, execRowId);

        InstanceRangeIndex rangeIndex = RunUnassignedRepository.queryInstanceRangeIndex(conn, instanceRowId);
        Set<MaterialRangeKey> seenRanges = new HashSet<>(rangeIndex.existingRanges());
        int nextSeq = rangeIndex.maxSeq() + 1;

        for (LocatedUnassignedItem uItem : unassignedItems) {
            unassignedReasonMemo.putIfAbsent(new InstPositionKey(iid, uItem.position()), uItem.reason());
            MaterialPosition mp = MaterialPosition.parse(uItem.position());
            ExecDocMeta docMeta = docsByNo.get(mp.doc());
            if (docMeta == null) {
                throw new IllegalStateException("未找到已定位未归属片段所属素材文档: " + uItem.position());
            }
            MaterialRangeKey rangeKey = new MaterialRangeKey(docMeta.rowId(), mp.start(), mp.end());
            if (!seenRanges.add(rangeKey)) {
                continue;
            }
            RunUnassignedRepository.insertPending(
                    conn,
                    execRowId,
                    instanceRowId,
                    nextSeq,
                    docMeta.rowId(),
                    mp.start(),
                    mp.end()
            );
            nextSeq++;
        }
    }

    /**
     * 判断活跃业务复合实例是否满足“已完成终态还原检查”（同时兼容会话内存标记、失效集合与预置 {@code ai_call_log} 日志扫描，
     * 对齐 {@code reference_unit.py#ReconRuntime.has_completed_terminal_reconstruct}）。
     */
    public boolean hasCompletedTerminalReconstruct(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        if (inst == null
                || inst.voided()
                || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return false;
        }
        if (hasAnyPendingField(inst)) {
            return false;
        }
        if (inst.status() == InstanceStatus.COMPLETED || sessionReconstructed.contains(inst.instanceId())) {
            return true;
        }
        if (reconstructInvalidated.contains(inst.instanceId())) {
            return false;
        }

        List<ExecLogSummaryRow> logs = queryExecLogsForTerminalCheck(ctx.connection(), ctx.executionRowId());
        String instPos = inst.position();
        String verifyKind = AiCallKind.VERIFY_RECONSTRUCTION.label();

        int lastIdx = -1;
        for (int i = logs.size() - 1; i >= 0; i--) {
            ExecLogSummaryRow lg = logs.get(i);
            if ("SUCCESS".equals(lg.status())
                    && verifyKind.equals(lg.callKind())
                    && instPos.equals(lg.instancePosition())) {
                lastIdx = i;
                break;
            }
        }
        if (lastIdx < 0) {
            return false;
        }

        List<InstanceSnapshot> descInsts = collectActiveStrictBusinessCompositeDescendants(ctx, inst.instanceId());
        Set<String> descPositions = new HashSet<>(descInsts.size());
        for (InstanceSnapshot d : descInsts) {
            descPositions.add(d.position());
        }

        for (int i = lastIdx + 1; i < logs.size(); i++) {
            ExecLogSummaryRow lg = logs.get(i);
            if (!"SUCCESS".equals(lg.status())) {
                continue;
            }
            String ck = lg.callKind();
            String lpos = lg.instancePosition();
            if (ck == null || lpos == null) {
                continue;
            }
            if (verifyKind.equals(ck)) {
                if (descPositions.contains(lpos)) {
                    return false;
                }
            } else if (GENERATION_CALL_KINDS.contains(ck)) {
                int lastSlash = lpos.lastIndexOf('/');
                if (lastSlash >= 0) {
                    String ownerPos = lpos.substring(0, lastSlash);
                    if (instPos.equals(ownerPos) || descPositions.contains(ownerPos)) {
                        return false;
                    }
                }
            }
        }

        for (InstanceSnapshot d : descInsts) {
            if (!hasCompletedTerminalReconstruct(ctx, d)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 对 {@code currentInst} 执行未归属片段双向覆盖消去（先向下消去严格活跃子树残留 {@code PENDING}，
     * 再沿活跃祖先链逐层向上消去）与根终态守卫上报（按 {@code run_unassigned.id ASC}）。
     */
    public void bubbleAndReportUnassigned(
            ExecutionScheduleContext ctx,
            InstanceSnapshot currentInstInitial
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(currentInstInitial, "currentInstInitial");

        InstanceSnapshot currentInst = ctx.findComposite(currentInstInitial.instanceId());
        if (currentInst == null
                || currentInst.voided()
                || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(currentInst.type())) {
            return;
        }

        Connection conn = ctx.connection();
        long execRowId = ctx.executionRowId();
        Map<String, Long> compositeRowIdsByIdent = loadCompositeRowIdsByIdent(conn, execRowId);
        Map<Integer, ExecDocMeta> docsByNo = loadExecDocMetaByNo(conn, execRowId);
        Set<String> subtreeIdents = collectActiveSubtreeCompositeIdents(ctx, currentInst.instanceId());
        TypePlanEntry currentTp = Objects.requireNonNull(ctx.planIndex().typePlan(currentInst.type()));

        // 第一步：向下消去 currentInst 严格活跃子树下尚处 PENDING 的记录
        List<StoredUnassignedRow> rowsStep1 = RunUnassignedRepository.queryStoredRowsOfExecutionOrdered(conn, execRowId);
        Set<Long> newlyEliminatedRowIds = new HashSet<>();
        for (StoredUnassignedRow row : rowsStep1) {
            UnassignedRowSnapshot u = row.snapshot();
            if (u.status() != UnassignedStatus.PENDING) {
                continue;
            }
            if (u.instanceId().equals(currentInst.instanceId()) || !subtreeIdents.contains(u.instanceId())) {
                continue;
            }
            InstanceSnapshot originInst = ctx.findComposite(u.instanceId());
            if (originInst == null || originInst.voided()) {
                continue;
            }
            if (tryEliminateRecordWithAncestor(
                    ctx,
                    row,
                    originInst,
                    currentInst,
                    currentTp,
                    compositeRowIdsByIdent,
                    docsByNo
            )) {
                newlyEliminatedRowIds.add(row.rowId());
            }
        }

        // 第二步：对 currentInst 活跃子树（含自身）仍处 PENDING 的记录沿活跃祖先链逐层向上尝试消去
        for (StoredUnassignedRow row : rowsStep1) {
            UnassignedRowSnapshot u = row.snapshot();
            if (u.status() != UnassignedStatus.PENDING || newlyEliminatedRowIds.contains(row.rowId())) {
                continue;
            }
            if (!subtreeIdents.contains(u.instanceId())) {
                continue;
            }
            InstanceSnapshot originInst = ctx.findComposite(u.instanceId());
            if (originInst == null || originInst.voided()) {
                continue;
            }
            String curAncId = originInst.parentInstanceId();
            while (curAncId != null) {
                InstanceSnapshot anc = ctx.findComposite(curAncId);
                if (anc == null
                        || anc.voided()
                        || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(anc.type())) {
                    break;
                }
                TypePlanEntry ancTp = ctx.planIndex().typePlan(anc.type());
                if (ancTp != null && tryEliminateRecordWithAncestor(
                        ctx,
                        row,
                        originInst,
                        anc,
                        ancTp,
                        compositeRowIdsByIdent,
                        docsByNo
                )) {
                    newlyEliminatedRowIds.add(row.rowId());
                    break;
                }
                curAncId = anc.parentInstanceId();
            }
        }

        // 第三步：根实例终态守卫上报（按 run_unassigned.id ASC）
        List<StoredUnassignedRow> rowsStep3 = RunUnassignedRepository.queryStoredRowsOfExecutionOrdered(conn, execRowId);
        for (StoredUnassignedRow row : rowsStep3) {
            UnassignedRowSnapshot u = row.snapshot();
            if (u.status() != UnassignedStatus.PENDING) {
                continue;
            }
            InstanceSnapshot originInst = ctx.findComposite(u.instanceId());
            if (originInst == null || originInst.voided()) {
                continue;
            }

            boolean chainAllReconstructed = true;
            boolean seenRoot = false;
            InstanceSnapshot cur = originInst;
            while (cur != null) {
                if (cur.voided() || !hasCompletedTerminalReconstruct(ctx, cur)) {
                    chainAllReconstructed = false;
                    break;
                }
                if (cur.parentInstanceId() == null) {
                    seenRoot = true;
                    break;
                }
                cur = ctx.findComposite(cur.parentInstanceId());
            }
            if (!chainAllReconstructed || !seenRoot) {
                continue;
            }

            String reason = lookupUnassignedReason(ctx, u, originInst);
            if (reason.length() > ProbRuntimeService.MAX_REASON_LENGTH) {
                throw UnitException.precheck(
                        UnitErrorCode.STORAGE_CONFLICT,
                        "未归属问题上报原因超过 2000 字符列宽上限: length=" + reason.length()
                );
            }

            ProblemSnapshot prob = ctx.recordProblemOnConnection(new RecordProblemInput(
                    ctx.executionId(),
                    ProblemKind.UNASSIGNED.label(),
                    originInst.position(),
                    null,
                    FoundAtInput.ofVerification("还原检查"),
                    JudgmentInput.ofJudgment(
                            "未归属信息",
                            List.of(u.position()),
                            reason
                    ),
                    null
            ));
            ctx.appendProblemStepOnConnection(
                    prob.problemId(),
                    "交给设计",
                    "汇总至根实例仍未归属，作为定义反馈交给设计"
            );
            ctx.resolveProblemOnConnection(new ResolveProblemInput(
                    ctx.executionId(),
                    prob.problemId(),
                    "交给设计",
                    null,
                    null,
                    null
            ));

            long probRowId = findProblemRowIdByNoOrThrow(conn, execRowId, prob.problemNo());
            RunUnassignedRepository.markReported(conn, row.rowId(), probRowId);
        }
    }

    private boolean tryEliminateRecordWithAncestor(
            ExecutionScheduleContext ctx,
            StoredUnassignedRow row,
            InstanceSnapshot originInst,
            InstanceSnapshot ancInst,
            TypePlanEntry ancTypePlan,
            Map<String, Long> compositeRowIdsByIdent,
            Map<Integer, ExecDocMeta> docsByNo
    ) throws SQLException {
        String dispatchFid = findStrictAncestorDispatchField(ctx, originInst, ancInst.instanceId());
        if (dispatchFid == null) {
            return false;
        }

        UnassignedRowSnapshot u = row.snapshot();
        int docNo = u.docNo();
        int targetStart = u.startPos();
        int targetEnd = u.endPos();

        Map<String, List<IntRange>> perFieldIntervals = new LinkedHashMap<>();
        List<IntRange> allIntervals = new ArrayList<>();
        Map<String, List<DocInterval>> ancCoveredMap = getTerminalCoveredIntervalsByField(ctx, ancInst);

        for (String fid : ancTypePlan.fieldOrder()) {
            if (fid.equals(dispatchFid)) {
                continue;
            }
            FieldStateSnapshot fState = UnitValueCodec.findFieldState(ancInst, fid);
            if (fState == null || fState.status() != FieldStatus.CONFIRMED) {
                continue;
            }
            List<IntRange> ivs = collectConfirmedFieldIntervalsOnDoc(
                    fState,
                    fid,
                    docNo,
                    docsByNo,
                    ancCoveredMap
            );
            if (!ivs.isEmpty()) {
                perFieldIntervals.put(fid, ivs);
                allIntervals.addAll(ivs);
            }
        }

        if (!intervalsCoverClosedRange(allIntervals, targetStart, targetEnd)) {
            return false;
        }

        // 按 S4 顺序优先选自身区间并集即可独立完整覆盖 [targetStart, targetEnd] 的首个字段，否则选首个与目标区间相交的字段
        String chosenFid = null;
        for (Map.Entry<String, List<IntRange>> entry : perFieldIntervals.entrySet()) {
            if (intervalsCoverClosedRange(entry.getValue(), targetStart, targetEnd)) {
                chosenFid = entry.getKey();
                break;
            }
        }
        if (chosenFid == null) {
            for (Map.Entry<String, List<IntRange>> entry : perFieldIntervals.entrySet()) {
                for (IntRange iv : entry.getValue()) {
                    if (!(iv.end() < targetStart || iv.start() > targetEnd)) {
                        chosenFid = entry.getKey();
                        break;
                    }
                }
                if (chosenFid != null) {
                    break;
                }
            }
        }

        if (chosenFid == null) {
            throw new IllegalStateException("区间并集已覆盖但未能定位消去归因字段: " + u.position());
        }

        Long ancRowId = compositeRowIdsByIdent.get(ancInst.instanceId());
        if (ancRowId == null) {
            ancRowId = findCompositeRowIdOrThrow(ctx.connection(), ctx.executionRowId(), ancInst.instanceId());
        }
        RunUnassignedRepository.markEliminated(
                ctx.connection(),
                row.rowId(),
                ancRowId,
                chosenFid
        );
        return true;
    }

    /**
     * 按整数码点闭区间合并规则（重叠或相邻 {@code nextStart <= curEnd + 1} 即合并相连）
     * 判断 {@code intervals} 的并集是否完整覆盖 {@code [targetStart, targetEnd]}。
     */
    public static boolean intervalsCoverClosedRange(
            List<IntRange> intervals,
            int targetStart,
            int targetEnd
    ) {
        if (intervals == null || intervals.isEmpty()) {
            return false;
        }
        List<IntRange> sorted = new ArrayList<>(intervals);
        sorted.sort(Comparator.comparingInt(IntRange::start).thenComparingInt(IntRange::end));

        int curStart = sorted.get(0).start();
        int curEnd = sorted.get(0).end();
        for (int i = 1; i < sorted.size(); i++) {
            IntRange nxt = sorted.get(i);
            if (nxt.start() <= curEnd + 1) {
                if (nxt.end() > curEnd) {
                    curEnd = nxt.end();
                }
            } else {
                if (curStart <= targetStart && curEnd >= targetEnd) {
                    return true;
                }
                curStart = nxt.start();
                curEnd = nxt.end();
            }
        }
        return curStart <= targetStart && curEnd >= targetEnd;
    }

    private static List<IntRange> collectConfirmedFieldIntervalsOnDoc(
            FieldStateSnapshot fState,
            String fid,
            int docNo,
            Map<Integer, ExecDocMeta> docsByNo,
            Map<String, List<DocInterval>> ancCoveredMap
    ) {
        if (fState.status() != FieldStatus.CONFIRMED) {
            return List.of();
        }
        List<IntRange> intervals = new ArrayList<>();
        if (fState.quantity() != Quantity.LIST) {
            ExtractionResultSnapshot er = fState.result();
            if (er != null && er.status() == FieldStatus.CONFIRMED) {
                for (String mpStr : er.source().materials()) {
                    addMaterialPositionIntervalIfMatchesDoc(mpStr, docNo, docsByNo, intervals);
                }
            }
        } else {
            for (ExtractionResultSnapshot it : fState.items()) {
                if (it.status() == FieldStatus.CONFIRMED) {
                    for (String mpStr : it.source().materials()) {
                        addMaterialPositionIntervalIfMatchesDoc(mpStr, docNo, docsByNo, intervals);
                    }
                }
            }
        }

        List<DocInterval> coveredList = ancCoveredMap.get(fid);
        if (coveredList != null) {
            for (DocInterval c : coveredList) {
                if (c.docNo() == docNo) {
                    intervals.add(new IntRange(c.startPos(), c.endPos()));
                }
            }
        }
        return intervals;
    }

    private static void addMaterialPositionIntervalIfMatchesDoc(
            String mpStr,
            int docNo,
            Map<Integer, ExecDocMeta> docsByNo,
            List<IntRange> out
    ) {
        MaterialPosition mp = MaterialPosition.parse(mpStr);
        if (mp.doc() != docNo) {
            return;
        }
        if (mp.hasRange()) {
            out.add(new IntRange(mp.start(), mp.end()));
            return;
        }
        ExecDocMeta docMeta = docsByNo.get(docNo);
        if (docMeta != null && docMeta.charCount() >= 1) {
            out.add(new IntRange(1, docMeta.charCount()));
        }
    }

    private Map<String, List<DocInterval>> getTerminalCoveredIntervalsByField(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst
    ) throws SQLException {
        String iid = inst.instanceId();
        if (!hasCompletedTerminalReconstruct(ctx, inst)) {
            terminalCoveredCache.remove(iid);
            return Map.of();
        }
        Map<String, List<DocInterval>> cached = terminalCoveredCache.get(iid);
        if (cached != null) {
            return cached;
        }

        List<String> scope = new ArrayList<>(inst.materials().size());
        for (InstanceMaterialEntry m : inst.materials()) {
            scope.add(m.position());
        }
        if (scope.isEmpty()) {
            return Map.of();
        }

        try (PreparedStatement ps = ctx.connection().prepareStatement(SELECT_RECONSTRUCT_SUCCESS_REPLIES_DESC_SQL)) {
            ps.setLong(1, ctx.executionRowId());
            ps.setString(2, inst.position());
            ps.setString(3, AiCallKind.VERIFY_RECONSTRUCTION.label());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String replyTxt = rs.getString(1);
                    if (replyTxt == null) {
                        continue;
                    }
                    final JsonNode rObj;
                    try {
                        rObj = StrictJsonParser.parse(replyTxt, AiErrorCode.AI_OUTPUT_INVALID);
                    } catch (AiException ignored) {
                        continue;
                    }
                    if (rObj == null || !rObj.isObject()) {
                        continue;
                    }
                    Map<String, List<DocInterval>> covMap = new LinkedHashMap<>();
                    JsonNode covArr = rObj.get("covered");
                    if (covArr != null && covArr.isArray()) {
                        for (JsonNode cIt : covArr) {
                            if (cIt != null
                                    && cIt.isObject()
                                    && cIt.has("field")
                                    && cIt.get("field").isTextual()
                                    && cIt.has("quote")
                                    && cIt.get("quote").isTextual()) {
                                String fid = cIt.get("field").textValue();
                                String qt = cIt.get("quote").textValue();
                                try {
                                    QuoteLocationResult loc = unitService.srcService().locateQuoteOnConnection(
                                            ctx.connection(),
                                            ctx.executionRowId(),
                                            ctx.executionId(),
                                            scope,
                                            qt
                                    );
                                    MaterialPosition mp = MaterialPosition.parse(loc.position());
                                    covMap.computeIfAbsent(fid, k -> new ArrayList<>())
                                            .add(new DocInterval(mp.doc(), loc.start(), loc.end()));
                                } catch (SrcException ignored) {
                                    // 预置日志引文定位失败时跳过该条
                                }
                            }
                        }
                    }
                    Map<String, List<DocInterval>> immutableMap = copyCoveredMap(covMap);
                    terminalCoveredCache.put(iid, immutableMap);
                    return immutableMap;
                }
            }
        }
        return Map.of();
    }

    private String lookupUnassignedReason(
            ExecutionScheduleContext ctx,
            UnassignedRowSnapshot u,
            InstanceSnapshot originInst
    ) throws SQLException {
        String memo = unassignedReasonMemo.get(new InstPositionKey(u.instanceId(), u.position()));
        if (memo != null && !memo.isBlank()) {
            return memo;
        }
        int seqIdx = u.seq() - 1;
        try (PreparedStatement ps = ctx.connection().prepareStatement(SELECT_RECONSTRUCT_SUCCESS_REPLIES_DESC_SQL)) {
            ps.setLong(1, ctx.executionRowId());
            ps.setString(2, originInst.position());
            ps.setString(3, AiCallKind.VERIFY_RECONSTRUCTION.label());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String replyTxt = rs.getString(1);
                    if (replyTxt == null) {
                        continue;
                    }
                    final JsonNode rObj;
                    try {
                        rObj = StrictJsonParser.parse(replyTxt, AiErrorCode.AI_OUTPUT_INVALID);
                    } catch (AiException ignored) {
                        continue;
                    }
                    if (rObj == null || !rObj.isObject()) {
                        continue;
                    }
                    JsonNode unaArr = rObj.get("unassigned");
                    if (unaArr != null && unaArr.isArray() && seqIdx >= 0 && seqIdx < unaArr.size()) {
                        JsonNode uNode = unaArr.get(seqIdx);
                        if (uNode != null && uNode.isObject() && uNode.has("reason") && uNode.get("reason").isTextual()) {
                            String rsn = uNode.get("reason").textValue();
                            if (!rsn.isBlank()) {
                                return rsn;
                            }
                        }
                    }
                }
            }
        }
        return DEFAULT_UNASSIGNED_FALLBACK_REASON;
    }

    // =========================================================================
    // 5. 四项充要条件置 "已完成"（tryCompleteInstance58，获批方案 4.5 节）
    // =========================================================================

    /**
     * 仅按字段子树与参数完结谓词检查全字段已确认的活跃业务复合实例上是否仍挂有任何因外部字段、
     * 复合子树或按引用列表参数未完结而暂缓的 {@code field_check} 或 {@code type_check}
     *（不额外要求历史自然语言校验日志存在，对齐 {@code reference_unit.py#ReconRuntime.has_any_deferred_checks_on_instance}）。
     */
    public static boolean hasAnyDeferredChecksOnInstance(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams
    ) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(typeDef, "typeDef");
        Objects.requireNonNull(typePlan, "typePlan");
        Objects.requireNonNull(boundParams, "boundParams");

        for (FieldDef fDef : typeDef.fields()) {
            String fid = fDef.identifier().value();
            Quantity fq = fDef.quantity();
            FieldStateSnapshot fRec = UnitValueCodec.findFieldState(inst, fid);
            if (fRec == null || fRec.status() != FieldStatus.CONFIRMED) {
                return true;
            }
            if (fq == Quantity.OPTIONAL && fRec.result() == null) {
                continue;
            }
            boolean selfReady = DependencyPredicates.isFieldValueReady(ctx, inst, fid);
            List<CheckDef> fCDefs = fDef.fieldChecks();
            List<CheckPlanEntry> fCPlans = typePlan.fieldChecks(fid);
            if (fCDefs.size() != fCPlans.size()) {
                throw new StateRejectedException(
                        "执行计划字段校验条数 (" + fCPlans.size() + ") 与类型定义 (" + fCDefs.size() + ") 不一致: "
                                + inst.type() + "#" + fid
                );
            }
            String fTypeStr = fDef.type() != null ? fDef.type().format() : null;
            boolean isSixValueBuiltin = fTypeStr != null && InstRuntimeService.SIX_VALUE_BUILTINS.contains(fTypeStr);
            boolean isCompField = fDef.refTarget() == null && !isSixValueBuiltin;

            for (int i = 0; i < fCDefs.size(); i++) {
                CheckDef cd = fCDefs.get(i);
                CheckPlanEntry cp = fCPlans.get(i);
                if (fq == Quantity.LIST && fRec.items().isEmpty() && "每项".equals(cp.scope())) {
                    continue;
                }
                if ("表达式".equals(cp.form())) {
                    ExprReferencedHeads refs = UnitValueCodec.extractExprReferencedHeads(cd.content());
                    if ((refs.fieldHeads().contains(fid) || !isSixValueBuiltin) && !selfReady) {
                        return true;
                    }
                    for (String uf : cp.usedFields()) {
                        if (!uf.equals(fid) && !DependencyPredicates.isFieldValueReady(ctx, inst, uf)) {
                            return true;
                        }
                    }
                    for (String pid : refs.paramHeads()) {
                        BoundParam bp = boundParams.get(pid);
                        if (bp == null || !DependencyPredicates.isParamValueReady(ctx, bp)) {
                            return true;
                        }
                    }
                } else {
                    List<BracePath> bps = UnitValueCodec.extractNlBracePaths(cd.content());
                    boolean usesSelfSub = false;
                    for (BracePath bp : bps) {
                        if (bp.segments().get(0).equals(fid) && bp.segments().size() >= 2) {
                            usesSelfSub = true;
                            break;
                        }
                    }
                    if ((!isCompField || usesSelfSub) && !selfReady) {
                        return true;
                    }
                    for (BracePath bp : bps) {
                        String head = bp.segments().get(0);
                        if (head.equals(fid)) {
                            continue;
                        }
                        if (head.startsWith("$")) {
                            BoundParam bound = boundParams.get(head.substring(1));
                            if (bound == null || !DependencyPredicates.isParamValueReady(ctx, bound)) {
                                return true;
                            }
                        } else if (!DependencyPredicates.isFieldValueReady(ctx, inst, head)) {
                            return true;
                        }
                    }
                }
            }
        }

        List<CheckDef> tcDefs = typeDef.typeChecks();
        List<CheckPlanEntry> tcPlans = typePlan.typeChecks();
        if (tcDefs.size() != tcPlans.size()) {
            throw new StateRejectedException(
                    "执行计划类型校验条数 (" + tcPlans.size() + ") 与类型定义 (" + tcDefs.size() + ") 不一致: "
                            + inst.type()
            );
        }
        for (int i = 0; i < tcDefs.size(); i++) {
            if (!UnitRuntimeService.isTypeCheckReady(ctx, inst, typePlan, boundParams, tcDefs.get(i), tcPlans.get(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按步骤 5.8 四项充要条件判定并将活跃业务复合实例流转至 {@code "已完成"}：
     * ① 自身全部声明字段均为 {@code "已确认"}；
     * ② 本实例无任何因字段子树或参数未完结而暂缓的 {@code field_check} 或 {@code type_check}；
     * ③ 已完成终态还原检查且无未决遗漏；
     * ④ 全部活跃直接 {@code COMPOSITE} 子实例均为 {@code "已完成"}。
     */
    public boolean tryCompleteInstance58(
            ExecutionScheduleContext ctx,
            InstanceSnapshot instInitial,
            CompositeTypeDef typeDef,
            TypePlanEntry typePlan,
            Map<String, BoundParam> boundParams,
            boolean hasUnsolvedOmission
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        if (instInitial == null) {
            return false;
        }
        InstanceSnapshot inst = ctx.findComposite(instInitial.instanceId());
        if (inst == null
                || inst.voided()
                || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return false;
        }
        if (inst.status() == InstanceStatus.COMPLETED) {
            return true;
        }

        // 条件 ①：全部声明字段均为 "已确认"
        for (FieldStateSnapshot f : inst.fields()) {
            if (f.status() != FieldStatus.CONFIRMED) {
                return false;
            }
        }

        // 条件 ②：无任何暂缓的字段校验或类型校验
        if (hasAnyDeferredChecksOnInstance(ctx, inst, typeDef, typePlan, boundParams)) {
            return false;
        }

        // 条件 ③：已完成终态还原检查且无未决遗漏
        if (hasUnsolvedOmission || !hasCompletedTerminalReconstruct(ctx, inst)) {
            return false;
        }

        // 条件 ④：全部活跃直接 COMPOSITE 子实例均为 "已完成"
        for (InstanceSnapshot child : ctx.findActiveChildrenOf(inst.instanceId())) {
            if (child.nodeKind() == InstanceNodeKind.COMPOSITE && child.status() != InstanceStatus.COMPLETED) {
                return false;
            }
        }

        ctx.completeInstanceOnConnection(inst.instanceId());
        return true;
    }

    // =========================================================================
    // 6. 活跃树遍历与同连接轻量元数据查询辅助方法
    // =========================================================================

    private static String findStrictAncestorDispatchField(
            ExecutionScheduleContext ctx,
            InstanceSnapshot childInst,
            String ancestorIdent
    ) {
        InstanceSnapshot cur = childInst;
        Set<String> visited = new HashSet<>();
        while (cur != null && cur.parentInstanceId() != null && visited.add(cur.instanceId())) {
            String pid = cur.parentInstanceId();
            String pf = cur.parentField();
            if (ancestorIdent.equals(pid)) {
                return pf;
            }
            cur = ctx.findComposite(pid);
        }
        return null;
    }

    private static List<InstanceSnapshot> collectActiveStrictBusinessCompositeDescendants(
            ExecutionScheduleContext ctx,
            String rootInstIdent
    ) {
        List<InstanceSnapshot> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(rootInstIdent);
        Deque<InstanceSnapshot> queue = new ArrayDeque<>(ctx.findActiveChildrenOf(rootInstIdent));
        while (!queue.isEmpty()) {
            InstanceSnapshot cur = queue.pollFirst();
            if (cur == null || cur.voided() || !seen.add(cur.instanceId())) {
                continue;
            }
            if (cur.nodeKind() == InstanceNodeKind.COMPOSITE
                    && !InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(cur.type())) {
                out.add(cur);
            }
            queue.addAll(ctx.findActiveChildrenOf(cur.instanceId()));
        }
        return out;
    }

    private static Set<String> collectActiveSubtreeCompositeIdents(
            ExecutionScheduleContext ctx,
            String rootInstIdent
    ) {
        Set<String> out = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(rootInstIdent);
        while (!queue.isEmpty()) {
            String curId = queue.pollFirst();
            InstanceSnapshot snap = ctx.findComposite(curId);
            if (snap == null || snap.voided() || !out.add(curId)) {
                continue;
            }
            for (InstanceSnapshot child : ctx.findActiveChildrenOf(curId)) {
                if (!child.voided()) {
                    queue.addLast(child.instanceId());
                }
            }
        }
        return out;
    }

    private static List<ProblemSnapshot> sliceNewProblems(List<ProblemSnapshot> allProblems, int prevCount) {
        if (prevCount >= allProblems.size()) {
            return List.of();
        }
        return List.copyOf(allProblems.subList(prevCount, allProblems.size()));
    }

    private static Map<String, List<DocInterval>> copyCoveredMap(Map<String, List<DocInterval>> raw) {
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, List<DocInterval>> copy = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, List<DocInterval>> entry : raw.entrySet()) {
            copy.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static List<ExecLogSummaryRow> queryExecLogsForTerminalCheck(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        List<ExecLogSummaryRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXEC_LOGS_FOR_TERMINAL_CHECK_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ExecLogSummaryRow(
                            rs.getLong(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4)
                    ));
                }
            }
        }
        return rows;
    }

    private static Map<String, Long> loadCompositeRowIdsByIdent(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Map<String, Long> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_COMPOSITE_ROW_IDS_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getString(2), rs.getLong(1));
                }
            }
        }
        return map;
    }

    private static long findCompositeRowIdOrThrow(
            Connection conn,
            long executionRowId,
            String instanceIdent
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_SINGLE_COMPOSITE_ROW_ID_SQL)) {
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

    private static Map<Integer, ExecDocMeta> loadExecDocMetaByNo(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Map<Integer, ExecDocMeta> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_MATERIAL_DOC_META_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long rowId = rs.getLong(1);
                    int docNo = rs.getInt(2);
                    int charCount = rs.getInt(3);
                    map.put(docNo, new ExecDocMeta(rowId, docNo, charCount));
                }
            }
        }
        return map;
    }

    private static long findProblemRowIdByNoOrThrow(
            Connection conn,
            long executionRowId,
            int problemNo
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_PROBLEM_ROW_ID_BY_NO_SQL)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, problemNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到刚记录的问题物理行: p" + problemNo);
                }
                return rs.getLong(1);
            }
        }
    }
}
