package me.mzj.baton.workbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.capability.RoundtripCheck;
import me.mzj.baton.lang.capability.TrialDiagnosticsProvider;
import me.mzj.baton.lang.capability.TrialDiagnosticsProvider.TrialDiagnostics;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.workbench.WorkbenchCaseRepository.LoadedCaseSnapshot;
import me.mzj.baton.workbench.WorkbenchCaseRepository.LocatedCase;
import me.mzj.baton.workbench.WorkbenchDtos.CapabilityNodeView;
import me.mzj.baton.workbench.WorkbenchDtos.CaseItemView;
import me.mzj.baton.workbench.WorkbenchDtos.CaseLastRunView;
import me.mzj.baton.workbench.WorkbenchDtos.CasesPageResponse;
import me.mzj.baton.workbench.WorkbenchDtos.DiagnosticItemView;
import me.mzj.baton.workbench.WorkbenchDtos.LayerNodeView;
import me.mzj.baton.workbench.WorkbenchDtos.RootNodeView;
import me.mzj.baton.workbench.WorkbenchDtos.RoundtripView;
import me.mzj.baton.workbench.WorkbenchDtos.RunNodeResponse;
import me.mzj.baton.workbench.WorkbenchDtos.RunSingleCaseResponse;
import me.mzj.baton.workbench.WorkbenchDtos.TreeResponse;
import me.mzj.baton.workbench.WorkbenchDtos.TrialDiagnosticsView;
import me.mzj.baton.workbench.WorkbenchDtos.TryRequest;
import me.mzj.baton.workbench.WorkbenchDtos.TryResponse;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验证台核心服务：
 * - 每次请求直接读取用例文件快照（不跨请求缓存）；
 * - 内存中并发安全地保存各用例最近一次运行结果（服务重启清空，统计严格以当前文件中的用例为准）；
 * - 执行手动试验、单用例运行及任意树节点层级回归。
 */
@Service
public class WorkbenchService {

    public static final String OUTCOME_OK = "OK";
    public static final String OUTCOME_CAPABILITY_ERROR = "CAPABILITY_ERROR";
    public static final String OUTCOME_INVALID_INPUT = "INVALID_INPUT";
    public static final String OUTCOME_RUNTIME_ERROR = "RUNTIME_ERROR";

    private static final ObjectMapper STRICT_JSON_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private final CapabilityRegistry registry;
    private final WorkbenchCaseRepository caseRepository;
    private final CaseRunner caseRunner;
    private final ConcurrentHashMap<String, CaseRunner.CaseRunResult> latestResults = new ConcurrentHashMap<>();

    public WorkbenchService(
            CapabilityRegistry registry,
            WorkbenchCaseRepository caseRepository,
            CaseRunner caseRunner
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.caseRepository = Objects.requireNonNull(caseRepository, "caseRepository");
        this.caseRunner = Objects.requireNonNull(caseRunner, "caseRunner");
    }

    public TreeResponse getTree() {
        LoadedCaseSnapshot snapshot = caseRepository.loadSnapshot();
        return new TreeResponse(snapshot.directory().toString(), buildRootNode(snapshot));
    }

    public CasesPageResponse listCases(String nodeId, String statusFilter, int offset, int limit) {
        String effectiveNodeId = (nodeId == null || nodeId.isBlank())
                ? WorkbenchCaseRepository.ROOT_NODE_ID
                : nodeId.trim();
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? 25 : Math.min(limit, 1000);
        String normFilter = statusFilter == null ? "ALL" : statusFilter.trim().toUpperCase(Locale.ROOT);

        LoadedCaseSnapshot snapshot = caseRepository.loadSnapshot();
        List<LocatedCase> nodeCases = snapshot.casesForNode(effectiveNodeId);
        String nodeTitle = snapshot.titleForNode(effectiveNodeId);

        List<LocatedCase> filtered = new ArrayList<>();
        for (LocatedCase lc : nodeCases) {
            CaseRunner.CaseRunResult run = latestResults.get(lc.item().id());
            if (matchesFilter(run, normFilter)) {
                filtered.add(lc);
            }
        }

        int from = Math.min(safeOffset, filtered.size());
        int to = Math.min(from + safeLimit, filtered.size());
        List<CaseItemView> pageItems = new ArrayList<>(to - from);
        for (int i = from; i < to; i++) {
            LocatedCase lc = filtered.get(i);
            pageItems.add(toCaseItemView(lc, latestResults.get(lc.item().id())));
        }

        return new CasesPageResponse(
                effectiveNodeId,
                nodeTitle,
                nodeCases.size(),
                filtered.size(),
                from,
                safeLimit,
                pageItems
        );
    }

    public TryResponse tryCapability(TryRequest request) {
        if (request == null || request.capability() == null || request.capability().isBlank()) {
            throw new IllegalArgumentException("缺少必填字段: capability");
        }
        String capName = request.capability().trim();
        RegisteredCapability cap = registry.getRequired(capName);
        String raw = request.rawInput() == null ? "" : request.rawInput();

        JsonNode parsedInput;
        if (cap.inputFormat() == InputFormat.TEXT) {
            parsedInput = JsonNodeFactory.instance.textNode(raw);
        } else {
            if (raw.isBlank()) {
                return invalidInputResponse(capName, "JSON 输入不能为空");
            }
            try {
                parsedInput = STRICT_JSON_MAPPER.readTree(raw);
            } catch (JsonProcessingException ex) {
                return invalidInputResponse(capName, "JSON 解析失败: " + ex.getOriginalMessage());
            }
        }

        CallContext ctx = registry.newCallContext();
        JsonNode output;
        try {
            output = ctx.call(capName, parsedInput);
        } catch (CapabilityInputException ex) {
            return invalidInputResponse(capName, ex.getMessage());
        } catch (RuntimeException ex) {
            String reason = "运行异常：" + ex.getClass().getSimpleName() + ": " + ex.getMessage();
            return new TryResponse(
                    capName,
                    OUTCOME_RUNTIME_ERROR,
                    null,
                    reason,
                    null,
                    null,
                    null,
                    null,
                    null,
                    ctx.rootTrace()
            );
        }

        String outputDisplay = JsonResultComparator.formatJson(output);
        if (output != null && output.has("error")) {
            String errCode = output.get("error").asText();
            return new TryResponse(
                    capName,
                    OUTCOME_CAPABILITY_ERROR,
                    null,
                    null,
                    output,
                    outputDisplay,
                    errCode,
                    null,
                    null,
                    ctx.rootTrace()
            );
        }

        RoundtripView roundtripView = null;
        TrialDiagnosticsView diagnosticsView = null;
        if (output != null && output.has("ok")) {
            JsonNode okPayload = output.get("ok");
            RoundtripCheck rt = cap.roundtrip();
            TrialDiagnosticsProvider diagProvider = cap.diagnosticsProvider();
            try {
                if (rt != null) {
                    String sourceText = rt.sourceExtractor().apply(parsedInput);
                    String regeneratedText = rt.regenerator().apply(parsedInput, okPayload);
                    roundtripView = new RoundtripView(
                            sourceText,
                            regeneratedText,
                            Objects.equals(sourceText, regeneratedText)
                    );
                }
                if (diagProvider != null) {
                    TrialDiagnostics diag = diagProvider.inspect(parsedInput, okPayload);
                    if (diag != null) {
                        List<DiagnosticItemView> errViews = diag.errors().stream()
                                .map(e -> new DiagnosticItemView(e.rule(), e.at(), e.targetPath()))
                                .toList();
                        diagnosticsView = new TrialDiagnosticsView(diag.inputTree(), errViews);
                    }
                }
            } catch (RuntimeException ex) {
                String reason = "运行异常：" + ex.getClass().getSimpleName() + ": " + ex.getMessage();
                return new TryResponse(
                        capName,
                        OUTCOME_RUNTIME_ERROR,
                        null,
                        reason,
                        output,
                        outputDisplay,
                        null,
                        null,
                        null,
                        ctx.rootTrace()
                );
            }
        }

        return new TryResponse(
                capName,
                OUTCOME_OK,
                null,
                null,
                output,
                outputDisplay,
                null,
                roundtripView,
                diagnosticsView,
                ctx.rootTrace()
        );
    }

    public RunSingleCaseResponse runSingleCase(String caseId) {
        if (caseId == null || caseId.isBlank()) {
            throw new IllegalArgumentException("缺少用例编号 caseId");
        }
        LoadedCaseSnapshot snapshot = caseRepository.loadSnapshot();
        LocatedCase lc = snapshot.findCase(caseId.trim())
                .orElseThrow(() -> new NoSuchElementException("找不到用例: " + caseId));

        CaseRunner.CaseRunResult result = caseRunner.runCase(lc.item(), snapshot.groupCasesById(lc.group()));
        latestResults.put(lc.item().id(), result);

        return new RunSingleCaseResponse(toCaseItemView(lc, result), buildRootNode(snapshot));
    }

    public RunNodeResponse runNode(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("缺少必填字段: nodeId");
        }
        String trimmedNodeId = nodeId.trim();
        LoadedCaseSnapshot snapshot = caseRepository.loadSnapshot();
        List<LocatedCase> targetCases = snapshot.casesForNode(trimmedNodeId);
        String title = snapshot.titleForNode(trimmedNodeId);

        int passed = 0;
        int failed = 0;
        List<String> caseIds = new ArrayList<>(targetCases.size());
        List<CaseItemView> failures = new ArrayList<>();

        for (LocatedCase lc : targetCases) {
            CaseRunner.CaseRunResult res = caseRunner.runCase(lc.item(), snapshot.groupCasesById(lc.group()));
            latestResults.put(lc.item().id(), res);
            caseIds.add(lc.item().id());
            if (res.passed()) {
                passed++;
            } else {
                failed++;
                failures.add(toCaseItemView(lc, res));
            }
        }

        return new RunNodeResponse(
                trimmedNodeId,
                title,
                targetCases.size(),
                passed,
                failed,
                caseIds,
                failures,
                buildRootNode(snapshot)
        );
    }

    /**
     * 供测试注入或清空内存运行状态使用。
     */
    void putResultForTest(String caseId, CaseRunner.CaseRunResult result) {
        latestResults.put(caseId, result);
    }

    public void clearRunResults() {
        latestResults.clear();
    }

    public Map<String, CaseRunner.CaseRunResult> latestResultsSnapshot() {
        return Map.copyOf(latestResults);
    }

    private static TryResponse invalidInputResponse(String capability, String inputError) {
        return new TryResponse(
                capability,
                OUTCOME_INVALID_INPUT,
                inputError,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    private static boolean matchesFilter(CaseRunner.CaseRunResult run, String normFilter) {
        return switch (normFilter) {
            case "FAILED" -> run != null && !run.passed();
            case "PASSED" -> run != null && run.passed();
            case "UNRUN" -> run == null;
            default -> true;
        };
    }

    private RootNodeView buildRootNode(LoadedCaseSnapshot snapshot) {
        List<LayerNodeView> layerViews = new ArrayList<>();
        for (CapabilityLayer layer : registry.activeLayers()) {
            List<CapabilityNodeView> capViews = new ArrayList<>();
            for (RegisteredCapability cap : registry.byLayer(layer)) {
                List<LocatedCase> capCases = snapshot.casesForCapability(cap);
                Counts capCounts = summarizeCounts(capCases);
                String sampleInput = extractSampleInput(cap, capCases);
                capViews.add(new CapabilityNodeView(
                        WorkbenchCaseRepository.CAP_PREFIX + cap.name(),
                        "CAPABILITY",
                        cap.name(),
                        cap.title(),
                        cap.inputFormat().label(),
                        cap.outputDescription(),
                        cap.caseGroups(),
                        cap.roundtrip() != null,
                        sampleInput,
                        capCounts.total,
                        capCounts.executed,
                        capCounts.passed,
                        capCounts.failed
                ));
            }
            List<LocatedCase> layerCases = snapshot.casesForLayer(layer);
            Counts layerCounts = summarizeCounts(layerCases);
            layerViews.add(new LayerNodeView(
                    WorkbenchCaseRepository.LAYER_PREFIX + layer.key(),
                    "LAYER",
                    layer.number(),
                    layer.key(),
                    layer.displayLabel(),
                    layerCounts.total,
                    layerCounts.executed,
                    layerCounts.passed,
                    layerCounts.failed,
                    capViews
            ));
        }

        // 根节点按当前已注册用例组文件中的全部用例统计（含能力尚未注册的用例；已删除的旧编号不计入）
        Counts rootCounts = summarizeCounts(snapshot.allCases());
        return new RootNodeView(
                WorkbenchCaseRepository.ROOT_NODE_ID,
                "ROOT",
                "全部已注册能力",
                rootCounts.total,
                rootCounts.executed,
                rootCounts.passed,
                rootCounts.failed,
                layerViews
        );
    }

    private Counts summarizeCounts(List<LocatedCase> cases) {
        int executed = 0;
        int passed = 0;
        int failed = 0;
        for (LocatedCase lc : cases) {
            CaseRunner.CaseRunResult res = latestResults.get(lc.item().id());
            if (res != null) {
                executed++;
                if (res.passed()) {
                    passed++;
                } else {
                    failed++;
                }
            }
        }
        return new Counts(cases.size(), executed, passed, failed);
    }

    private static String extractSampleInput(RegisteredCapability cap, List<LocatedCase> capCases) {
        if (capCases.isEmpty()) {
            return "";
        }
        JsonNode firstInput = capCases.get(0).item().input();
        if (cap.inputFormat() == InputFormat.TEXT) {
            return firstInput != null && firstInput.isTextual() ? firstInput.textValue() : "";
        }
        return JsonResultComparator.formatJson(firstInput);
    }

    private static CaseItemView toCaseItemView(LocatedCase lc, CaseRunner.CaseRunResult run) {
        JsonNode inp = lc.item().input();
        String inputDisplay = inp != null && inp.isTextual()
                ? inp.textValue()
                : JsonResultComparator.formatJson(inp);
        String expectDisplay = JsonResultComparator.formatJson(lc.item().expect());

        CaseLastRunView lastRunView = null;
        if (run != null) {
            String expDisp = run.passed() ? expectDisplay : run.expectedDisplay();
            String actDisp = run.passed()
                    ? JsonResultComparator.formatJson(run.actualResponse())
                    : run.actualDisplay();
            lastRunView = new CaseLastRunView(
                    run.passed(),
                    run.failureReason(),
                    expDisp,
                    actDisp,
                    run.regeneratedText(),
                    run.roundtripMatched(),
                    run.trace()
            );
        }
        return new CaseItemView(
                lc.item().id(),
                lc.group(),
                lc.item().capability(),
                lc.item().covers(),
                lc.item().title(),
                inp,
                inputDisplay,
                expectDisplay,
                lastRunView
        );
    }

    private record Counts(int total, int executed, int passed, int failed) {
    }
}
