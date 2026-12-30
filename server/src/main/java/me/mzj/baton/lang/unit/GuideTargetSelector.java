package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.ExtractionResultSnapshot;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProblemHandTo;
import me.mzj.baton.lang.prob.ProblemKind;
import me.mzj.baton.lang.prob.ProblemPositionKind;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.DependencyPredicates;
import me.mzj.baton.lang.run.ExecutionScheduleContext;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 活跃树字段交错先序待引导问题队列与 {@code cause_problem_id} 谱系轮询选择器
 * （规范 {@code 五、13}，严格对齐 {@code reference_unit.py#GuideRuntime}）：
 * <ul>
 *   <li>供 {@code unit.guide_question}、{@code run.answer_local}、{@code run.mark_missing_temp} 与业务 HTTP 服务共用；</li>
 *   <li>{@link #iterActiveFieldInterleavedPreorder}：按实例 {@code S4} {@code field_order} 逐个产出 {@code (inst, fid)}，
 *       每产出一个字段后立即按 {@code 1..k} 递归深入该字段绑定的未作废业务 {@code COMPOSITE} 子实例；</li>
 *   <li>{@link #selectNextAwaitingGuideTarget}：定位首个存在活跃未结交用户问题的锚点，同锚点按 {@code (tier ASC, problemNo ASC)}
 *       选出唯一目标问题（字段级 {@code tier = 0} 优先于实例级 {@code tier = 1}）；</li>
 *   <li>{@link #selectFieldAndHistoryForProblem}：沿 {@code cause_problem_id} 谱系仅从已落库 {@code run_annotation}
 *       收集 {@code asked_questions} 并对多字段问题按集合满轮清零轮询选取当次提问字段。</li>
 * </ul>
 */
public final class GuideTargetSelector {

    private GuideTargetSelector() {
    }

    /**
     * 活跃树字段交错先序遍历中的单个 {@code (instance, field)} 锚点。
     */
    public record ActiveFieldSlot(InstanceSnapshot instance, String field) {
        public ActiveFieldSlot {
            Objects.requireNonNull(instance, "instance");
            Objects.requireNonNull(field, "field");
        }
    }

    /**
     * 活跃树上单条未结且未被接替的 {@code "待引导"} 交用户问题元数据。
     */
    public record AwaitingGuideProblemInfo(
            ProblemSnapshot problem,
            InstanceSnapshot hostInstance,
            boolean isFieldLevel,
            int tier,
            String anchorField,
            List<String> fields
    ) {
        public AwaitingGuideProblemInfo {
            Objects.requireNonNull(problem, "problem");
            Objects.requireNonNull(hostInstance, "hostInstance");
            Objects.requireNonNull(anchorField, "anchorField");
            fields = List.copyOf(Objects.requireNonNull(fields, "fields"));
        }
    }

    /**
     * 单个待引导问题沿 {@code cause_problem_id} 谱系轮询选出的当次提问字段与历史已问问题列表。
     */
    public record FieldAndHistorySelection(
            String askingField,
            List<String> askedQuestions
    ) {
        public FieldAndHistorySelection {
            Objects.requireNonNull(askingField, "askingField");
            askedQuestions = List.copyOf(Objects.requireNonNull(askedQuestions, "askedQuestions"));
        }
    }

    /**
     * {@link #selectNextAwaitingGuideTarget(ExecutionScheduleContext)} 选出的队首待引导项完整视图。
     */
    public record SelectedGuideTarget(
            AwaitingGuideProblemInfo info,
            ProblemSnapshot problem,
            InstanceSnapshot hostInstance,
            List<String> fields,
            String askingField,
            List<String> askedQuestions
    ) {
        public SelectedGuideTarget {
            Objects.requireNonNull(info, "info");
            Objects.requireNonNull(problem, "problem");
            Objects.requireNonNull(hostInstance, "hostInstance");
            fields = List.copyOf(Objects.requireNonNull(fields, "fields"));
            Objects.requireNonNull(askingField, "askingField");
            askedQuestions = List.copyOf(Objects.requireNonNull(askedQuestions, "askedQuestions"));
        }
    }

    /**
     * 按实例 {@code S4} 字段交错深入子实例的前序遍历返回活跃树全部 {@code (inst, fid)} 列表。
     */
    public static List<ActiveFieldSlot> iterActiveFieldInterleavedPreorder(ExecutionScheduleContext ctx) {
        Objects.requireNonNull(ctx, "ctx");
        InstanceSnapshot activeRoot = ctx.findActiveRootInstance();
        if (activeRoot == null) {
            return List.of();
        }
        List<ActiveFieldSlot> slots = new ArrayList<>();
        walkFieldInterleavedPreorder(ctx, activeRoot, slots);
        return List.copyOf(slots);
    }

    private static void walkFieldInterleavedPreorder(
            ExecutionScheduleContext ctx,
            InstanceSnapshot inst,
            List<ActiveFieldSlot> out
    ) {
        if (inst == null || inst.voided() || InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(inst.type())) {
            return;
        }
        TypePlanEntry tPlan = ctx.planIndex().typePlan(inst.type());
        if (tPlan == null) {
            throw new StateRejectedException("执行计划中未包含实例类型条目: " + inst.type());
        }
        for (String fid : tPlan.fieldOrder()) {
            out.add(new ActiveFieldSlot(inst, fid));
            FieldStateSnapshot fRec = DependencyPredicates.findFieldState(inst, fid);
            if (fRec == null) {
                continue;
            }
            if (fRec.quantity() != Quantity.LIST) {
                ExtractionResultSnapshot er = fRec.result();
                if (er != null && er.valueKind() == ValueKind.COMPOSITE) {
                    InstanceSnapshot child = ctx.findComposite(er.childInstanceId());
                    if (child != null && !child.voided()) {
                        walkFieldInterleavedPreorder(ctx, child, out);
                    }
                }
            } else {
                for (ExtractionResultSnapshot it : fRec.items()) {
                    if (it.valueKind() == ValueKind.COMPOSITE) {
                        InstanceSnapshot child = ctx.findComposite(it.childInstanceId());
                        if (child != null && !child.voided()) {
                            walkFieldInterleavedPreorder(ctx, child, out);
                        }
                    }
                }
            }
        }
    }

    /**
     * 列出当前执行活跃树上全部活跃未结的 {@code "待引导"} 交用户问题列表。
     */
    public static List<AwaitingGuideProblemInfo> listActiveAwaitingGuideProblems(
            ExecutionScheduleContext ctx
    ) throws SQLException {
        Objects.requireNonNull(ctx, "ctx");
        List<ActiveFieldSlot> activeSlots = iterActiveFieldInterleavedPreorder(ctx);
        if (activeSlots.isEmpty()) {
            return List.of();
        }
        Set<String> activeTreeIds = new HashSet<>();
        for (ActiveFieldSlot slot : activeSlots) {
            activeTreeIds.add(slot.instance().instanceId());
        }

        List<ProblemSnapshot> allProbs = ctx.queryProblems();
        Set<String> supersededIds = new HashSet<>();
        for (ProblemSnapshot p : allProbs) {
            if (p.causeProblemId() != null) {
                supersededIds.add(p.causeProblemId());
            }
        }

        record RawCandidate(ProblemSnapshot problem, InstanceSnapshot hostInst, String probFid) {
        }

        List<RawCandidate> rawCandidates = new ArrayList<>();
        Map<String, Set<String>> fieldClaimedByInst = new HashMap<>();

        for (ProblemSnapshot p : allProbs) {
            if (p.outcome() != null || p.handTo() != ProblemHandTo.USER) {
                continue;
            }
            if (supersededIds.contains(p.problemId()) || p.positionKind() != ProblemPositionKind.INSTANCE) {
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
                        // LIST_ITEM_LEAF 列表项级问题归属父复合实例与父列表字段
                        hostInst = ctx.findComposite(parentIdent);
                        probFid = last.field();
                    }
                }
            }

            if (hostInst == null
                    || hostInst.voided()
                    || hostInst.status() != InstanceStatus.PROCESSING
                    || !activeTreeIds.contains(hostInst.instanceId())) {
                continue;
            }

            rawCandidates.add(new RawCandidate(p, hostInst, probFid));
            if (probFid != null) {
                FieldStateSnapshot fs = DependencyPredicates.findFieldState(hostInst, probFid);
                if (fs != null && fs.status() == FieldStatus.AWAITING_GUIDE) {
                    fieldClaimedByInst
                            .computeIfAbsent(hostInst.instanceId(), k -> new HashSet<>())
                            .add(probFid);
                }
            }
        }

        List<AwaitingGuideProblemInfo> results = new ArrayList<>();
        for (RawCandidate cand : rawCandidates) {
            ProblemSnapshot p = cand.problem();
            InstanceSnapshot hostInst = cand.hostInst();
            String probFid = cand.probFid();

            CompositeTypeDef tDef = ctx.requireCompositeTypeDef(hostInst.type());
            TypePlanEntry tPlan = ctx.planIndex().typePlan(hostInst.type());
            if (tPlan == null) {
                throw new StateRejectedException("执行计划中未包含实例类型条目: " + hostInst.type());
            }

            if (probFid != null) {
                FieldStateSnapshot fs = DependencyPredicates.findFieldState(hostInst, probFid);
                if (fs == null || fs.status() != FieldStatus.AWAITING_GUIDE) {
                    continue;
                }
                results.add(new AwaitingGuideProblemInfo(
                        p,
                        hostInst,
                        true,
                        0,
                        probFid,
                        List.of(probFid)
                ));
            } else {
                List<String> fList = resolveInstanceLevelProblemFields(
                        ctx,
                        hostInst,
                        tDef,
                        tPlan,
                        p,
                        fieldClaimedByInst.getOrDefault(hostInst.instanceId(), Set.of())
                );
                if (fList.isEmpty()) {
                    continue;
                }
                results.add(new AwaitingGuideProblemInfo(
                        p,
                        hostInst,
                        false,
                        1,
                        fList.get(0),
                        fList
                ));
            }
        }
        return List.copyOf(results);
    }

    /**
     * 按 {@code problemId} 在当前活跃待引导问题列表中查找目标问题元数据；非活跃待引导时返回 {@code null}。
     */
    public static AwaitingGuideProblemInfo resolveAwaitingGuideProblemInfo(
            ExecutionScheduleContext ctx,
            String problemId
    ) throws SQLException {
        for (AwaitingGuideProblemInfo info : listActiveAwaitingGuideProblems(ctx)) {
            if (info.problem().problemId().equals(problemId)) {
                return info;
            }
        }
        return null;
    }

    /**
     * 按实例 {@code S4} 字段交错先序遍历及同锚点 {@code (tier ASC, problemNo ASC)} 选取首个未结待引导问题与本轮提问字段。
     */
    public static SelectedGuideTarget selectNextAwaitingGuideTarget(
            ExecutionScheduleContext ctx
    ) throws SQLException {
        List<AwaitingGuideProblemInfo> candidates = listActiveAwaitingGuideProblems(ctx);
        if (candidates.isEmpty()) {
            return null;
        }

        record AnchorKey(String instanceId, String anchorField) {
        }

        Map<AnchorKey, List<AwaitingGuideProblemInfo>> byAnchor = new HashMap<>();
        for (AwaitingGuideProblemInfo info : candidates) {
            byAnchor.computeIfAbsent(
                            new AnchorKey(info.hostInstance().instanceId(), info.anchorField()),
                            k -> new ArrayList<>()
                    )
                    .add(info);
        }

        AwaitingGuideProblemInfo chosen = null;
        for (ActiveFieldSlot slot : iterActiveFieldInterleavedPreorder(ctx)) {
            List<AwaitingGuideProblemInfo> ancList = byAnchor.get(
                    new AnchorKey(slot.instance().instanceId(), slot.field())
            );
            if (ancList != null && !ancList.isEmpty()) {
                chosen = ancList.stream()
                        .min(Comparator
                                .comparingInt(AwaitingGuideProblemInfo::tier)
                                .thenComparingInt(it -> it.problem().problemNo()))
                        .orElseThrow();
                break;
            }
        }
        if (chosen == null) {
            return null;
        }

        List<AnnotationRowSnapshot> execAnnotations = RunAnnotationRepository.querySnapshotsOfExecutionOrdered(
                ctx.connection(),
                ctx.executionRowId()
        );
        FieldAndHistorySelection sel = selectFieldAndHistoryForProblem(
                ctx.queryProblems(),
                execAnnotations,
                chosen.problem(),
                chosen.fields()
        );
        return new SelectedGuideTarget(
                chosen,
                chosen.problem(),
                chosen.hostInstance(),
                chosen.fields(),
                sel.askingField(),
                sel.askedQuestions()
        );
    }

    /**
     * 沿 {@code cause_problem_id} 反向追溯完整谱系，从已落库 {@code run_annotation}（{@code annotation_no ASC}）收集
     * {@code asked_questions} 并对 {@code fList} 执行集合满轮清零轮询选取当次提问字段。
     */
    public static FieldAndHistorySelection selectFieldAndHistoryForProblem(
            List<ProblemSnapshot> execProblems,
            List<AnnotationRowSnapshot> execAnnotations,
            ProblemSnapshot targetProblem,
            List<String> fList
    ) {
        Objects.requireNonNull(execProblems, "execProblems");
        Objects.requireNonNull(execAnnotations, "execAnnotations");
        Objects.requireNonNull(targetProblem, "targetProblem");
        Objects.requireNonNull(fList, "fList");
        if (fList.isEmpty()) {
            throw new IllegalArgumentException("fList 不能为空");
        }

        Map<String, ProblemSnapshot> probById = new LinkedHashMap<>(execProblems.size());
        for (ProblemSnapshot p : execProblems) {
            probById.put(p.problemId(), p);
        }

        Set<String> lineagePids = new HashSet<>();
        ProblemSnapshot cur = targetProblem;
        while (cur != null && lineagePids.add(cur.problemId())) {
            String cpid = cur.causeProblemId();
            cur = cpid != null ? probById.get(cpid) : null;
        }

        List<AnnotationRowSnapshot> lineageAnns = new ArrayList<>();
        List<String> askedQuestions = new ArrayList<>();
        for (AnnotationRowSnapshot ann : execAnnotations) {
            if (lineagePids.contains(ann.problemId())) {
                lineageAnns.add(ann);
                askedQuestions.add(ann.questionText());
            }
        }

        Set<String> fSet = new HashSet<>(fList);
        Set<String> askedInRound = new HashSet<>();
        for (AnnotationRowSnapshot ann : lineageAnns) {
            String af = ann.askingField();
            if (fSet.contains(af)) {
                askedInRound.add(af);
                if (askedInRound.size() == fList.size()) {
                    askedInRound.clear();
                }
            }
        }

        String chosenField = null;
        for (String f : fList) {
            if (!askedInRound.contains(f)) {
                chosenField = f;
                break;
            }
        }
        return new FieldAndHistorySelection(Objects.requireNonNull(chosenField), askedQuestions);
    }

    private static List<String> resolveInstanceLevelProblemFields(
            ExecutionScheduleContext ctx,
            InstanceSnapshot hostInst,
            CompositeTypeDef tDef,
            TypePlanEntry tPlan,
            ProblemSnapshot probSnap,
            Set<String> fieldLevelClaimedFids
    ) throws SQLException {
        List<String> rawFids = null;
        if (probSnap.kind() == ProblemKind.CONTRADICTION) {
            List<String> inv = UnitRuntimeService.tryLookupContradictionInvolvedFields(
                    ctx.connection(),
                    ctx.executionRowId(),
                    hostInst.position(),
                    tDef,
                    tPlan,
                    probSnap
            );
            if (inv != null) {
                rawFids = inv.isEmpty() ? tPlan.fieldOrder() : inv;
            }
        } else if (probSnap.kind() == ProblemKind.OMISSION) {
            rawFids = UnitRuntimeService.tryLookupOmissionInvolvedFields(
                    ctx.connection(),
                    ctx.executionRowId(),
                    hostInst.position(),
                    tPlan
            );
        }

        if (rawFids != null) {
            Set<String> rawSet = new HashSet<>(rawFids);
            List<String> filtered = new ArrayList<>();
            for (String fid : tPlan.fieldOrder()) {
                if (rawSet.contains(fid)) {
                    FieldStateSnapshot fs = DependencyPredicates.findFieldState(hostInst, fid);
                    if (fs != null && fs.status() == FieldStatus.AWAITING_GUIDE) {
                        filtered.add(fid);
                    }
                }
            }
            return List.copyOf(filtered);
        }

        List<String> allGuide = new ArrayList<>();
        List<String> unclaimed = new ArrayList<>();
        for (String fid : tPlan.fieldOrder()) {
            FieldStateSnapshot fs = DependencyPredicates.findFieldState(hostInst, fid);
            if (fs != null && fs.status() == FieldStatus.AWAITING_GUIDE) {
                allGuide.add(fid);
                if (!fieldLevelClaimedFids.contains(fid)) {
                    unclaimed.add(fid);
                }
            }
        }
        return !unclaimed.isEmpty() ? List.copyOf(unclaimed) : List.copyOf(allGuide);
    }
}
