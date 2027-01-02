package me.mzj.baton.progress;

import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.progress.ProgressDtos.ApiFeatureDetail;
import me.mzj.baton.progress.ProgressDtos.ApiTryoutDetail;
import me.mzj.baton.progress.ProgressDtos.CapabilitiesIndexResponse;
import me.mzj.baton.progress.ProgressDtos.CapabilityFeatureDetail;
import me.mzj.baton.progress.ProgressDtos.CapabilityOriginEntry;
import me.mzj.baton.progress.ProgressDtos.CapabilityOriginRef;
import me.mzj.baton.progress.ProgressDtos.CapabilityTryoutDetail;
import me.mzj.baton.progress.ProgressDtos.CaseCounts;
import me.mzj.baton.progress.ProgressDtos.DocumentFeatureDetail;
import me.mzj.baton.progress.ProgressDtos.FeatureCapabilityRef;
import me.mzj.baton.progress.ProgressDtos.FeatureDetail;
import me.mzj.baton.progress.ProgressDtos.LayerRef;
import me.mzj.baton.progress.ProgressDtos.LayerSummary;
import me.mzj.baton.progress.ProgressDtos.MilestoneDetailResponse;
import me.mzj.baton.progress.ProgressDtos.MilestoneReportDetail;
import me.mzj.baton.progress.ProgressDtos.NextStepSummary;
import me.mzj.baton.progress.ProgressDtos.PageFeatureDetail;
import me.mzj.baton.progress.ProgressDtos.PageLocationDetail;
import me.mzj.baton.progress.ProgressDtos.PageTryoutDetail;
import me.mzj.baton.progress.ProgressDtos.ProgressOverviewResponse;
import me.mzj.baton.progress.ProgressDtos.StageOverview;
import me.mzj.baton.progress.ProgressDtos.StepAchievementSummary;
import me.mzj.baton.progress.ProgressDtos.StepCaseGroupDetail;
import me.mzj.baton.progress.ProgressDtos.StepDetailResponse;
import me.mzj.baton.progress.ProgressDtos.StepSummary;
import me.mzj.baton.progress.ProgressDtos.TryoutLastRun;
import me.mzj.baton.workbench.WorkbenchCaseRepository;
import me.mzj.baton.workbench.WorkbenchService;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 构建进度只读核心服务：
 * - 零数据库依赖（仅注入配置项、能力注册表与验证台服务）；
 * - 每次请求实时从仓库磁盘读取计划、交付说明与用例目录并执行 R1–R8 全量核对（不做跨请求缓存）；
 * - 单次请求内复用同一次核对快照与验证台内存运行结果快照，核对未通过时整体抛出 {@link ProgressSourceInvalidException}。
 */
@Service
public class ProgressService {

    public static final String STEP_STATUS_COMPLETED = "已完成";
    public static final String STEP_STATUS_MERGED = "已并入";
    public static final String STEP_STATUS_NOT_STARTED = "未开始";

    public static final String STAGE_STATUS_COMPLETED = "已完成";
    public static final String STAGE_STATUS_IN_PROGRESS = "进行中";
    public static final String STAGE_STATUS_NOT_STARTED = "未开始";

    public static final String RUN_STATUS_UNRUN = "未运行";
    public static final String RUN_STATUS_PASSED = "通过";
    public static final String RUN_STATUS_FAILED = "失败";

    public static final String MILESTONE_STATUS_PASSED = "已过里程碑";
    public static final String MILESTONE_STATUS_NO_GATE = "不设独立门禁";
    public static final String MILESTONE_STATUS_HISTORICAL_SEALED = "阶段已完成（对话评审封板）";
    public static final String MILESTONE_STATUS_PENDING_VERIFY = "待里程碑验证";
    public static final String MILESTONE_STATUS_UPCOMING = "待推进";

    private final BatonProgressProperties properties;
    private final CapabilityRegistry capabilityRegistry;
    private final WorkbenchService workbenchService;

    public ProgressService(
            BatonProgressProperties properties,
            CapabilityRegistry capabilityRegistry,
            WorkbenchService workbenchService
    ) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.capabilityRegistry = Objects.requireNonNull(capabilityRegistry, "capabilityRegistry");
        this.workbenchService = Objects.requireNonNull(workbenchService, "workbenchService");
    }

    public Path resolveRepoRoot() {
        String configured = properties.getRepoRoot();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim()).toAbsolutePath().normalize();
        }

        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isRegularFile(cwd.resolve("server/pom.xml"))) {
            return cwd;
        }
        if (cwd.getParent() != null && Files.isRegularFile(cwd.getParent().resolve("server/pom.xml"))) {
            return cwd.getParent();
        }
        Path cur = cwd.getParent();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("server/pom.xml"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return cwd;
    }

    public ProgressOverviewResponse getOverview() {
        VerifiedSnapshot snapshot = loadVerifiedSnapshot();
        ImplementationPlan plan = snapshot.plan();

        int totalSteps = plan.stepsInOrder().size();
        int totalCompletedSteps = 0;
        NextStepSummary nextStep = null;
        List<StageOverview> stageOverviews = new ArrayList<>(plan.stages().size());

        for (ImplementationPlan.PlanStage stage : plan.stages()) {
            int stageTotal = stage.steps().size();
            int stageCompleted = 0;
            int stageFeatureCount = 0;
            Set<String> stageCaseGroups = new LinkedHashSet<>();
            List<StepSummary> stepSummaries = new ArrayList<>(stageTotal);

            for (ImplementationPlan.PlanStep planStep : stage.steps()) {
                DeliveryNote note = snapshot.notesByStep().get(planStep.step());
                StepSummary stepSummary = buildStepSummary(planStep, note, snapshot);
                stepSummaries.add(stepSummary);

                if (note != null) {
                    stageCompleted++;
                    totalCompletedSteps++;
                    if (note.mergedInto() == null) {
                        stageFeatureCount += note.features().size();
                        stageCaseGroups.addAll(note.caseGroups());
                    }
                } else if (nextStep == null) {
                    nextStep = new NextStepSummary(
                            planStep.step(),
                            stage.key(),
                            stage.name(),
                            planStep.shortTitle(),
                            planStep.whatToDo()
                    );
                }
            }

            String stageStatus = deriveStageStatus(stageCompleted, stageTotal);
            boolean milestonePassed = isMilestoneRegularFile(snapshot.repoRoot(), stage.key());
            String milestoneFile = milestonePassed
                    ? ("docs/milestones/stage-" + stage.key() + ".md")
                    : null;
            String milestoneStatus = deriveMilestoneStatus(
                    stage.key(),
                    stageCompleted,
                    stageTotal,
                    stage.milestoneTarget(),
                    milestonePassed
            );
            CaseCounts stageCaseCounts = summarizeNoteCaseGroups(List.copyOf(stageCaseGroups), snapshot);

            stageOverviews.add(new StageOverview(
                    stage.key(),
                    stage.name(),
                    stageStatus,
                    stageCompleted,
                    stageTotal,
                    stage.stageScope(),
                    stage.milestoneTarget(),
                    milestoneStatus,
                    milestonePassed,
                    milestoneFile,
                    stageFeatureCount,
                    stageCaseCounts,
                    stepSummaries
            ));
        }

        List<LayerSummary> layerSummaries = buildLayerSummaries(snapshot);

        return new ProgressOverviewResponse(
                plan.planFile(),
                totalSteps,
                totalCompletedSteps,
                nextStep,
                stageOverviews,
                layerSummaries
        );
    }

    public StepDetailResponse getStepDetail(String stepId) {
        VerifiedSnapshot snapshot = loadVerifiedSnapshot();
        ImplementationPlan plan = snapshot.plan();

        ImplementationPlan.PlanStep planStep = stepId == null ? null : plan.stepsById().get(stepId);
        if (planStep == null) {
            throw new ProgressStepNotFoundException(stepId == null ? "" : stepId);
        }

        String stageName = findStageName(plan, planStep.stageKey());
        DeliveryNote note = snapshot.notesByStep().get(planStep.step());

        if (note == null) {
            return new StepDetailResponse(
                    planStep.step(),
                    planStep.stageKey(),
                    stageName,
                    planStep.shortTitle(),
                    planStep.whatToDo(),
                    planStep.acceptance(),
                    planStep.spec(),
                    STEP_STATUS_NOT_STARTED,
                    null,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    CaseCounts.ZERO,
                    List.of()
            );
        }

        if (note.mergedInto() != null) {
            return new StepDetailResponse(
                    planStep.step(),
                    planStep.stageKey(),
                    stageName,
                    planStep.shortTitle(),
                    planStep.whatToDo(),
                    planStep.acceptance(),
                    planStep.spec(),
                    STEP_STATUS_MERGED,
                    note.mergedInto(),
                    note.summary(),
                    List.of(),
                    List.of(),
                    note.notIncluded(),
                    CaseCounts.ZERO,
                    List.of()
            );
        }

        List<LayerRef> layers = deriveStepLayers(note);
        List<FeatureDetail> featureDetails = new ArrayList<>(note.features().size());
        for (DeliveryNote.Feature feature : note.features()) {
            featureDetails.add(toFeatureDetail(feature, snapshot));
        }

        int totalCases = 0;
        int executedCases = 0;
        int passedCases = 0;
        int failedCases = 0;
        List<StepCaseGroupDetail> caseGroupDetails = new ArrayList<>(note.caseGroups().size());
        for (String group : note.caseGroups()) {
            CaseGroupFile groupFile = Objects.requireNonNull(
                    snapshot.caseGroupsByName().get(group),
                    () -> "已通过核对的用例组不应缺失: " + group
            );
            String rawTitle = groupFile.title();
            String groupTitle = (rawTitle == null || rawTitle.isBlank()) ? group : rawTitle;
            CaseCounts groupCounts = summarizeCaseItems(groupFile.cases(), snapshot.runResults());
            totalCases += groupCounts.total();
            executedCases += groupCounts.executed();
            passedCases += groupCounts.passed();
            failedCases += groupCounts.failed();
            caseGroupDetails.add(new StepCaseGroupDetail(
                    group,
                    groupTitle,
                    WorkbenchCaseRepository.GROUP_PREFIX + group,
                    groupCounts
            ));
        }

        CaseCounts stepCounts = new CaseCounts(totalCases, executedCases, passedCases, failedCases);

        return new StepDetailResponse(
                planStep.step(),
                planStep.stageKey(),
                stageName,
                planStep.shortTitle(),
                planStep.whatToDo(),
                planStep.acceptance(),
                planStep.spec(),
                STEP_STATUS_COMPLETED,
                null,
                note.summary(),
                layers,
                featureDetails,
                note.notIncluded(),
                stepCounts,
                caseGroupDetails
        );
    }

    public CapabilitiesIndexResponse getCapabilitiesIndex() {
        VerifiedSnapshot snapshot = loadVerifiedSnapshot();
        ImplementationPlan plan = snapshot.plan();

        Map<String, List<CapabilityOriginRef>> originsByCap = new LinkedHashMap<>();
        for (ImplementationPlan.PlanStep planStep : plan.stepsInOrder()) {
            DeliveryNote note = snapshot.notesByStep().get(planStep.step());
            if (note == null || note.mergedInto() != null) {
                continue;
            }
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() != DeliveryNote.FeatureKind.CAPABILITY) {
                    continue;
                }
                CapabilityOriginRef originRef = new CapabilityOriginRef(
                        planStep.step(),
                        planStep.shortTitle(),
                        feature.id(),
                        feature.title()
                );
                for (String capName : feature.capabilities()) {
                    originsByCap.computeIfAbsent(capName, k -> new ArrayList<>()).add(originRef);
                }
            }
        }

        List<RegisteredCapability> allCaps = capabilityRegistry.all();
        List<CapabilityOriginEntry> entries = new ArrayList<>(allCaps.size());
        for (RegisteredCapability cap : allCaps) {
            entries.add(new CapabilityOriginEntry(
                    cap.name(),
                    cap.title(),
                    toLayerRef(cap.layer()),
                    originsByCap.getOrDefault(cap.name(), List.of())
            ));
        }

        return new CapabilitiesIndexResponse(entries);
    }

    public MilestoneDetailResponse getMilestoneDetail(String stageKey) {
        VerifiedSnapshot snapshot = loadVerifiedSnapshot();
        ImplementationPlan plan = snapshot.plan();

        List<ImplementationPlan.PlanStage> stages = plan.stages();
        int stageIdx = -1;
        if (stageKey != null) {
            for (int i = 0; i < stages.size(); i++) {
                if (stages.get(i).key().equals(stageKey)) {
                    stageIdx = i;
                    break;
                }
            }
        }
        if (stageIdx < 0) {
            throw new ProgressMilestoneNotFoundException(stageKey == null ? "" : stageKey);
        }

        ImplementationPlan.PlanStage stage = stages.get(stageIdx);
        String prevStageKey = stageIdx > 0 ? stages.get(stageIdx - 1).key() : null;
        String nextStageKey = (stageIdx + 1) < stages.size() ? stages.get(stageIdx + 1).key() : null;

        int stageTotal = stage.steps().size();
        int stageCompleted = 0;
        int stageFeatureCount = 0;
        Set<String> stageCaseGroups = new LinkedHashSet<>();
        EnumSet<CapabilityLayer> stageLayerSet = EnumSet.noneOf(CapabilityLayer.class);
        List<StepAchievementSummary> achievements = new ArrayList<>(stageTotal);

        for (ImplementationPlan.PlanStep planStep : stage.steps()) {
            DeliveryNote note = snapshot.notesByStep().get(planStep.step());
            if (note == null) {
                achievements.add(new StepAchievementSummary(
                        planStep.step(),
                        planStep.shortTitle(),
                        planStep.whatToDo(),
                        planStep.acceptance(),
                        planStep.spec(),
                        STEP_STATUS_NOT_STARTED,
                        null,
                        null,
                        0,
                        List.of(),
                        List.of(),
                        CaseCounts.ZERO
                ));
                continue;
            }

            stageCompleted++;
            if (note.mergedInto() != null) {
                achievements.add(new StepAchievementSummary(
                        planStep.step(),
                        planStep.shortTitle(),
                        planStep.whatToDo(),
                        planStep.acceptance(),
                        planStep.spec(),
                        STEP_STATUS_MERGED,
                        note.mergedInto(),
                        note.summary(),
                        0,
                        List.of(),
                        List.of(),
                        CaseCounts.ZERO
                ));
                continue;
            }

            stageFeatureCount += note.features().size();
            stageCaseGroups.addAll(note.caseGroups());
            List<String> featureTitles = new ArrayList<>(note.features().size());
            for (DeliveryNote.Feature feature : note.features()) {
                featureTitles.add(feature.id() + " " + feature.title());
                if (feature.kind() == DeliveryNote.FeatureKind.CAPABILITY) {
                    for (String capName : feature.capabilities()) {
                        RegisteredCapability regCap = capabilityRegistry.getRequired(capName);
                        stageLayerSet.add(regCap.layer());
                    }
                }
            }
            CaseCounts stepCounts = summarizeNoteCaseGroups(note.caseGroups(), snapshot);
            achievements.add(new StepAchievementSummary(
                    planStep.step(),
                    planStep.shortTitle(),
                    planStep.whatToDo(),
                    planStep.acceptance(),
                    planStep.spec(),
                    STEP_STATUS_COMPLETED,
                    null,
                    note.summary(),
                    note.features().size(),
                    featureTitles,
                    note.caseGroups(),
                    stepCounts
            ));
        }

        String stageStatus = deriveStageStatus(stageCompleted, stageTotal);
        boolean milestonePassed = isMilestoneRegularFile(snapshot.repoRoot(), stage.key());
        String milestoneFile = milestonePassed
                ? ("docs/milestones/stage-" + stage.key() + ".md")
                : null;
        String milestoneStatus = deriveMilestoneStatus(
                stage.key(),
                stageCompleted,
                stageTotal,
                stage.milestoneTarget(),
                milestonePassed
        );
        CaseCounts stageCaseCounts = summarizeNoteCaseGroups(List.copyOf(stageCaseGroups), snapshot);
        List<LayerRef> stageLayers = stageLayerSet.stream()
                .sorted(Comparator.comparingInt(CapabilityLayer::number))
                .map(ProgressService::toLayerRef)
                .toList();

        MilestoneReportDetail reportDetail = null;
        if (milestonePassed) {
            Path milestonePath = snapshot.repoRoot().resolve(milestoneFile);
            MilestoneReader.MilestoneReadResult readRes = MilestoneReader.read(milestonePath, milestoneFile);
            if (readRes instanceof MilestoneReader.MilestoneReadResult.Failed failed) {
                throw new ProgressSourceInvalidException(List.of(failed.issue()));
            }
            reportDetail = ((MilestoneReader.MilestoneReadResult.Ok) readRes).report();
        }

        return new MilestoneDetailResponse(
                stage.key(),
                stage.name(),
                stage.rawHeadingTitle(),
                stageStatus,
                stageCompleted,
                stageTotal,
                prevStageKey,
                nextStageKey,
                stage.stageScope(),
                stage.milestoneTarget(),
                milestoneStatus,
                milestonePassed,
                milestoneFile,
                stageFeatureCount,
                stageCaseCounts,
                stageLayers,
                achievements,
                reportDetail
        );
    }

    public static String deriveStageStatus(int completedSteps, int totalSteps) {
        if (completedSteps == 0) {
            return STAGE_STATUS_NOT_STARTED;
        }
        if (completedSteps == totalSteps) {
            return STAGE_STATUS_COMPLETED;
        }
        return STAGE_STATUS_IN_PROGRESS;
    }

    public static String deriveMilestoneStatus(
            String stageKey,
            int completedSteps,
            int totalSteps,
            String milestoneTarget,
            boolean milestonePassed
    ) {
        if (milestonePassed) {
            return MILESTONE_STATUS_PASSED;
        }
        if (milestoneTarget != null && milestoneTarget.startsWith("不设里程碑门禁")) {
            return MILESTONE_STATUS_NO_GATE;
        }
        if (completedSteps == totalSteps && ("0".equals(stageKey) || "1".equals(stageKey))) {
            return MILESTONE_STATUS_HISTORICAL_SEALED;
        }
        if (completedSteps == totalSteps) {
            return MILESTONE_STATUS_PENDING_VERIFY;
        }
        return MILESTONE_STATUS_UPCOMING;
    }

    private VerifiedSnapshot loadVerifiedSnapshot() {
        Path repoRoot = resolveRepoRoot();
        Set<String> registeredCapabilityNames = DeliveryChecker.capabilityNamesOf(capabilityRegistry);
        DeliveryChecker.DetailedCheckReport report =
                DeliveryChecker.checkDetailed(repoRoot, registeredCapabilityNames);
        if (!report.isValid()) {
            throw new ProgressSourceInvalidException(report.issues());
        }
        ImplementationPlan plan = Objects.requireNonNull(report.plan(), "plan");
        Map<String, CaseRunner.CaseRunResult> runResults = workbenchService.latestResultsSnapshot();
        return new VerifiedSnapshot(
                repoRoot,
                plan,
                report.validNotesByStep(),
                report.validCaseGroupsByName(),
                report.unambiguousCasesById(),
                runResults
        );
    }

    private StepSummary buildStepSummary(
            ImplementationPlan.PlanStep planStep,
            DeliveryNote note,
            VerifiedSnapshot snapshot
    ) {
        if (note == null) {
            return new StepSummary(
                    planStep.step(),
                    planStep.shortTitle(),
                    STEP_STATUS_NOT_STARTED,
                    null,
                    null,
                    List.of(),
                    0,
                    CaseCounts.ZERO
            );
        }
        if (note.mergedInto() != null) {
            return new StepSummary(
                    planStep.step(),
                    planStep.shortTitle(),
                    STEP_STATUS_MERGED,
                    note.mergedInto(),
                    note.summary(),
                    List.of(),
                    0,
                    CaseCounts.ZERO
            );
        }

        List<LayerRef> layers = deriveStepLayers(note);
        CaseCounts stepCounts = summarizeNoteCaseGroups(note.caseGroups(), snapshot);
        return new StepSummary(
                planStep.step(),
                planStep.shortTitle(),
                STEP_STATUS_COMPLETED,
                null,
                note.summary(),
                layers,
                note.features().size(),
                stepCounts
        );
    }

    private List<LayerRef> deriveStepLayers(DeliveryNote note) {
        if (note == null || note.mergedInto() != null) {
            return List.of();
        }
        EnumSet<CapabilityLayer> layers = EnumSet.noneOf(CapabilityLayer.class);
        for (DeliveryNote.Feature feature : note.features()) {
            if (feature.kind() == DeliveryNote.FeatureKind.CAPABILITY) {
                for (String capName : feature.capabilities()) {
                    RegisteredCapability regCap = capabilityRegistry.getRequired(capName);
                    layers.add(regCap.layer());
                }
            }
        }
        if (layers.isEmpty()) {
            return List.of();
        }
        return layers.stream()
                .sorted(Comparator.comparingInt(CapabilityLayer::number))
                .map(ProgressService::toLayerRef)
                .toList();
    }

    private List<LayerSummary> buildLayerSummaries(VerifiedSnapshot snapshot) {
        CapabilityLayer[] allLayers = CapabilityLayer.values();
        List<LayerSummary> result = new ArrayList<>(allLayers.length);

        for (CapabilityLayer layer : allLayers) {
            List<RegisteredCapability> layerCaps = capabilityRegistry.byLayer(layer);
            int capabilityCount = layerCaps.size();
            if (capabilityCount == 0) {
                result.add(new LayerSummary(
                        layer.number(),
                        layer.key(),
                        layer.title(),
                        layer.displayLabel(),
                        0,
                        CaseCounts.ZERO,
                        List.of()
                ));
                continue;
            }

            Set<String> layerCapNames = new LinkedHashSet<>(capabilityCount);
            for (RegisteredCapability cap : layerCaps) {
                layerCapNames.add(cap.name());
            }

            int total = 0;
            int executed = 0;
            int passed = 0;
            int failed = 0;
            for (String groupName : capabilityRegistry.registeredCaseGroups()) {
                CaseGroupFile groupFile = snapshot.caseGroupsByName().get(groupName);
                if (groupFile == null) {
                    continue;
                }
                for (CaseGroupFile.CaseItem item : groupFile.cases()) {
                    if (layerCapNames.contains(item.capability())) {
                        total++;
                        CaseRunner.CaseRunResult run = snapshot.runResults().get(item.id());
                        if (run != null) {
                            executed++;
                            if (run.passed()) {
                                passed++;
                            } else {
                                failed++;
                            }
                        }
                    }
                }
            }

            List<String> sourceSteps = new ArrayList<>();
            for (ImplementationPlan.PlanStep planStep : snapshot.plan().stepsInOrder()) {
                DeliveryNote note = snapshot.notesByStep().get(planStep.step());
                if (note == null || note.mergedInto() != null) {
                    continue;
                }
                if (noteReferencesAnyCapability(note, layerCapNames)) {
                    sourceSteps.add(planStep.step());
                }
            }

            result.add(new LayerSummary(
                    layer.number(),
                    layer.key(),
                    layer.title(),
                    layer.displayLabel(),
                    capabilityCount,
                    new CaseCounts(total, executed, passed, failed),
                    sourceSteps
            ));
        }

        return result;
    }

    private FeatureDetail toFeatureDetail(DeliveryNote.Feature feature, VerifiedSnapshot snapshot) {
        return switch (feature.kind()) {
            case CAPABILITY -> {
                List<FeatureCapabilityRef> capRefs = new ArrayList<>(feature.capabilities().size());
                for (String capName : feature.capabilities()) {
                    RegisteredCapability regCap = capabilityRegistry.getRequired(capName);
                    capRefs.add(new FeatureCapabilityRef(
                            regCap.name(),
                            regCap.title(),
                            toLayerRef(regCap.layer())
                    ));
                }

                List<CapabilityTryoutDetail> tryouts = new ArrayList<>(feature.tryouts().size());
                for (DeliveryNote.Tryout rawTryout : feature.tryouts()) {
                    DeliveryNote.CapabilityTryout ct = (DeliveryNote.CapabilityTryout) rawTryout;
                    DeliveryChecker.VerifiedCaseRef caseRef = Objects.requireNonNull(
                            snapshot.casesById().get(ct.caseId()),
                            () -> "已通过核对的试验用例不应缺失: " + ct.caseId()
                    );
                    CaseGroupFile.CaseItem caseItem = caseRef.item();
                    String caseTitle = caseItem.title() == null ? "" : caseItem.title();
                    TryoutLastRun lastRun = toTryoutLastRun(snapshot.runResults().get(caseItem.id()));
                    tryouts.add(new CapabilityTryoutDetail(
                            caseItem.id(),
                            caseTitle,
                            caseItem.capability(),
                            ct.lookFor(),
                            lastRun
                    ));
                }

                yield new CapabilityFeatureDetail(
                        feature.id(),
                        "capability",
                        feature.title(),
                        feature.description(),
                        capRefs,
                        tryouts
                );
            }
            case PAGE -> {
                DeliveryNote.PageLocation page = Objects.requireNonNull(feature.page(), "page");
                List<PageTryoutDetail> tryouts = new ArrayList<>(feature.tryouts().size());
                for (DeliveryNote.Tryout rawTryout : feature.tryouts()) {
                    DeliveryNote.PageTryout pt = (DeliveryNote.PageTryout) rawTryout;
                    tryouts.add(new PageTryoutDetail(pt.steps(), pt.lookFor(), pt.test()));
                }
                yield new PageFeatureDetail(
                        feature.id(),
                        "page",
                        feature.title(),
                        feature.description(),
                        new PageLocationDetail(page.tab(), page.location()),
                        tryouts
                );
            }
            case API -> {
                List<ApiTryoutDetail> tryouts = new ArrayList<>(feature.tryouts().size());
                for (DeliveryNote.Tryout rawTryout : feature.tryouts()) {
                    DeliveryNote.ApiTryout at = (DeliveryNote.ApiTryout) rawTryout;
                    tryouts.add(new ApiTryoutDetail(at.test(), at.lookFor()));
                }
                yield new ApiFeatureDetail(
                        feature.id(),
                        "api",
                        feature.title(),
                        feature.description(),
                        feature.endpoints(),
                        tryouts
                );
            }
            case DOCUMENT -> new DocumentFeatureDetail(
                    feature.id(),
                    "document",
                    feature.title(),
                    feature.description(),
                    feature.files()
            );
        };
    }

    private static TryoutLastRun toTryoutLastRun(CaseRunner.CaseRunResult run) {
        if (run == null) {
            return new TryoutLastRun(RUN_STATUS_UNRUN, null);
        }
        if (run.passed()) {
            return new TryoutLastRun(RUN_STATUS_PASSED, null);
        }
        String reason = (run.failureReason() == null || run.failureReason().isBlank())
                ? "运行未通过"
                : run.failureReason();
        return new TryoutLastRun(RUN_STATUS_FAILED, reason);
    }

    private static CaseCounts summarizeNoteCaseGroups(List<String> caseGroups, VerifiedSnapshot snapshot) {
        if (caseGroups.isEmpty()) {
            return CaseCounts.ZERO;
        }
        int total = 0;
        int executed = 0;
        int passed = 0;
        int failed = 0;
        for (String group : caseGroups) {
            CaseGroupFile groupFile = Objects.requireNonNull(
                    snapshot.caseGroupsByName().get(group),
                    () -> "已通过核对的用例组不应缺失: " + group
            );
            CaseCounts counts = summarizeCaseItems(groupFile.cases(), snapshot.runResults());
            total += counts.total();
            executed += counts.executed();
            passed += counts.passed();
            failed += counts.failed();
        }
        return new CaseCounts(total, executed, passed, failed);
    }

    private static CaseCounts summarizeCaseItems(
            List<CaseGroupFile.CaseItem> items,
            Map<String, CaseRunner.CaseRunResult> runResults
    ) {
        if (items.isEmpty()) {
            return CaseCounts.ZERO;
        }
        int executed = 0;
        int passed = 0;
        int failed = 0;
        for (CaseGroupFile.CaseItem item : items) {
            CaseRunner.CaseRunResult run = runResults.get(item.id());
            if (run != null) {
                executed++;
                if (run.passed()) {
                    passed++;
                } else {
                    failed++;
                }
            }
        }
        return new CaseCounts(items.size(), executed, passed, failed);
    }

    private static boolean noteReferencesAnyCapability(DeliveryNote note, Set<String> capNames) {
        for (DeliveryNote.Feature feature : note.features()) {
            if (feature.kind() == DeliveryNote.FeatureKind.CAPABILITY) {
                for (String cap : feature.capabilities()) {
                    if (capNames.contains(cap)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isMilestoneRegularFile(Path repoRoot, String stageKey) {
        if (!isRealDirectory(repoRoot)) {
            return false;
        }
        Path docsDir = repoRoot.resolve("docs");
        if (!isRealDirectory(docsDir)) {
            return false;
        }
        Path milestonesDir = docsDir.resolve("milestones");
        if (!isRealDirectory(milestonesDir)) {
            return false;
        }
        Path milestoneFile = milestonesDir.resolve("stage-" + stageKey + ".md");
        return Files.exists(milestoneFile, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(milestoneFile)
                && Files.isRegularFile(milestoneFile, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean isRealDirectory(Path dir) {
        return dir != null
                && Files.exists(dir, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(dir)
                && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
    }

    private static String findStageName(ImplementationPlan plan, String stageKey) {
        for (ImplementationPlan.PlanStage stage : plan.stages()) {
            if (stage.key().equals(stageKey)) {
                return stage.name();
            }
        }
        return stageKey;
    }

    private static LayerRef toLayerRef(CapabilityLayer layer) {
        return new LayerRef(
                layer.number(),
                layer.key(),
                layer.title(),
                layer.displayLabel()
        );
    }

    private record VerifiedSnapshot(
            Path repoRoot,
            ImplementationPlan plan,
            Map<String, DeliveryNote> notesByStep,
            Map<String, CaseGroupFile> caseGroupsByName,
            Map<String, DeliveryChecker.VerifiedCaseRef> casesById,
            Map<String, CaseRunner.CaseRunResult> runResults
    ) {
    }
}
