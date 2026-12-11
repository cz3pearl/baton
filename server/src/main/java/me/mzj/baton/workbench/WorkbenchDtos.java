package me.mzj.baton.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.capability.CallTraceNode;

import java.util.List;

/**
 * 验证台接口请求与响应 DTO 定义。
 */
public final class WorkbenchDtos {

    private WorkbenchDtos() {
    }

    public record TreeResponse(
            String casesDirectory,
            RootNodeView root
    ) {
    }

    public record RootNodeView(
            String nodeId,
            String kind,
            String title,
            int totalCases,
            int executedCases,
            int passedCases,
            int failedCases,
            List<LayerNodeView> layers
    ) {
    }

    public record LayerNodeView(
            String nodeId,
            String kind,
            int layerNumber,
            String layerKey,
            String title,
            int totalCases,
            int executedCases,
            int passedCases,
            int failedCases,
            List<CapabilityNodeView> capabilities
    ) {
    }

    public record CapabilityNodeView(
            String nodeId,
            String kind,
            String name,
            String title,
            String inputFormat,
            String outputDescription,
            List<String> caseGroups,
            boolean hasRoundtrip,
            String sampleInput,
            int totalCases,
            int executedCases,
            int passedCases,
            int failedCases
    ) {
    }

    public record CasesPageResponse(
            String nodeId,
            String nodeTitle,
            int totalCases,
            int filteredCases,
            int offset,
            int limit,
            List<CaseItemView> cases
    ) {
    }

    public record CaseItemView(
            String id,
            String group,
            String capability,
            List<String> covers,
            String title,
            JsonNode input,
            String inputDisplay,
            String expectDisplay,
            CaseLastRunView lastRun
    ) {
    }

    public record CaseLastRunView(
            boolean passed,
            String failureReason,
            String expectedDisplay,
            String actualDisplay,
            String regeneratedText,
            Boolean roundtripMatched,
            CallTraceNode trace
    ) {
    }

    public record TryRequest(
            String capability,
            String rawInput
    ) {
    }

    public record RoundtripView(
            String sourceText,
            String regeneratedText,
            boolean matched
    ) {
    }

    public record DiagnosticItemView(
            String rule,
            String at,
            String targetPath
    ) {
    }

    public record TrialDiagnosticsView(
            JsonNode inputTree,
            List<DiagnosticItemView> errors
    ) {
    }

    public record TryResponse(
            String capability,
            String outcome,
            String inputError,
            String runtimeError,
            JsonNode output,
            String outputDisplay,
            String errorCode,
            RoundtripView roundtrip,
            TrialDiagnosticsView diagnostics,
            CallTraceNode trace
    ) {
    }

    public record RunSingleCaseResponse(
            CaseItemView caseResult,
            RootNodeView tree
    ) {
    }

    public record RunNodeRequest(
            String nodeId
    ) {
    }

    public record RunNodeResponse(
            String nodeId,
            String title,
            int totalCases,
            int passedCases,
            int failedCases,
            List<String> caseIds,
            List<CaseItemView> failures,
            RootNodeView tree
    ) {
    }
}
