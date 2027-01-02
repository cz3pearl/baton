package me.mzj.baton.progress;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.List;
import java.util.Objects;

/**
 * 构建进度四个只读 HTTP 接口的响应 DTO 定义（局部 snake_case 序列化，不改动全局 ObjectMapper）。
 */
public final class ProgressDtos {

    private ProgressDtos() {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record LayerRef(
            int number,
            String key,
            String title,
            String displayLabel
    ) {
        public LayerRef {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(displayLabel, "displayLabel");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CaseCounts(
            int total,
            int executed,
            int passed,
            int failed
    ) {
        public static final CaseCounts ZERO = new CaseCounts(0, 0, 0, 0);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ProgressOverviewResponse(
            String planFile,
            int totalSteps,
            int completedSteps,
            NextStepSummary nextStep,
            List<StageOverview> stages,
            List<LayerSummary> layers
    ) {
        public ProgressOverviewResponse {
            Objects.requireNonNull(planFile, "planFile");
            Objects.requireNonNull(stages, "stages");
            Objects.requireNonNull(layers, "layers");
            stages = List.copyOf(stages);
            layers = List.copyOf(layers);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record NextStepSummary(
            String step,
            String stageKey,
            String stageName,
            String shortTitle,
            String whatToDo
    ) {
        public NextStepSummary {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(stageKey, "stageKey");
            Objects.requireNonNull(stageName, "stageName");
            Objects.requireNonNull(shortTitle, "shortTitle");
            Objects.requireNonNull(whatToDo, "whatToDo");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record StageOverview(
            String key,
            String name,
            String status,
            int completedSteps,
            int totalSteps,
            String stageScope,
            String milestoneTarget,
            String milestoneStatus,
            boolean milestonePassed,
            String milestoneFile,
            int featureCount,
            CaseCounts caseCounts,
            List<StepSummary> steps
    ) {
        public StageOverview {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(stageScope, "stageScope");
            Objects.requireNonNull(milestoneTarget, "milestoneTarget");
            Objects.requireNonNull(milestoneStatus, "milestoneStatus");
            Objects.requireNonNull(caseCounts, "caseCounts");
            Objects.requireNonNull(steps, "steps");
            steps = List.copyOf(steps);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record StepSummary(
            String step,
            String shortTitle,
            String status,
            String mergedInto,
            String summary,
            List<LayerRef> layers,
            int featureCount,
            CaseCounts caseCounts
    ) {
        public StepSummary {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(shortTitle, "shortTitle");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(layers, "layers");
            Objects.requireNonNull(caseCounts, "caseCounts");
            layers = List.copyOf(layers);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record LayerSummary(
            int number,
            String key,
            String title,
            String displayLabel,
            int capabilityCount,
            CaseCounts caseCounts,
            List<String> steps
    ) {
        public LayerSummary {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(displayLabel, "displayLabel");
            Objects.requireNonNull(caseCounts, "caseCounts");
            Objects.requireNonNull(steps, "steps");
            steps = List.copyOf(steps);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record StepDetailResponse(
            String step,
            String stageKey,
            String stageName,
            String shortTitle,
            String whatToDo,
            String acceptance,
            String spec,
            String status,
            String mergedInto,
            String summary,
            List<LayerRef> layers,
            List<FeatureDetail> features,
            List<String> notIncluded,
            CaseCounts caseCounts,
            List<StepCaseGroupDetail> caseGroups
    ) {
        public StepDetailResponse {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(stageKey, "stageKey");
            Objects.requireNonNull(stageName, "stageName");
            Objects.requireNonNull(shortTitle, "shortTitle");
            Objects.requireNonNull(whatToDo, "whatToDo");
            Objects.requireNonNull(acceptance, "acceptance");
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(layers, "layers");
            Objects.requireNonNull(features, "features");
            Objects.requireNonNull(notIncluded, "notIncluded");
            Objects.requireNonNull(caseCounts, "caseCounts");
            Objects.requireNonNull(caseGroups, "caseGroups");
            layers = List.copyOf(layers);
            features = List.copyOf(features);
            notIncluded = List.copyOf(notIncluded);
            caseGroups = List.copyOf(caseGroups);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record StepCaseGroupDetail(
            String group,
            String title,
            String nodeId,
            CaseCounts caseCounts
    ) {
        public StepCaseGroupDetail {
            Objects.requireNonNull(group, "group");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(nodeId, "nodeId");
            Objects.requireNonNull(caseCounts, "caseCounts");
        }
    }

    public sealed interface FeatureDetail
            permits CapabilityFeatureDetail, PageFeatureDetail, ApiFeatureDetail, DocumentFeatureDetail {
        String id();

        String kind();

        String title();

        String description();
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CapabilityFeatureDetail(
            String id,
            String kind,
            String title,
            String description,
            List<FeatureCapabilityRef> capabilities,
            List<CapabilityTryoutDetail> tryouts
    ) implements FeatureDetail {
        public CapabilityFeatureDetail {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(capabilities, "capabilities");
            Objects.requireNonNull(tryouts, "tryouts");
            capabilities = List.copyOf(capabilities);
            tryouts = List.copyOf(tryouts);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record FeatureCapabilityRef(
            String name,
            String title,
            LayerRef layer
    ) {
        public FeatureCapabilityRef {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(layer, "layer");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CapabilityTryoutDetail(
            @JsonProperty("case") String caseId,
            String title,
            String capability,
            String lookFor,
            TryoutLastRun lastRun
    ) {
        public CapabilityTryoutDetail {
            Objects.requireNonNull(caseId, "caseId");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(capability, "capability");
            Objects.requireNonNull(lookFor, "lookFor");
            Objects.requireNonNull(lastRun, "lastRun");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record TryoutLastRun(
            String status,
            String failureReason
    ) {
        public TryoutLastRun {
            Objects.requireNonNull(status, "status");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PageFeatureDetail(
            String id,
            String kind,
            String title,
            String description,
            PageLocationDetail page,
            List<PageTryoutDetail> tryouts
    ) implements FeatureDetail {
        public PageFeatureDetail {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(page, "page");
            Objects.requireNonNull(tryouts, "tryouts");
            tryouts = List.copyOf(tryouts);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PageLocationDetail(
            String tab,
            String location
    ) {
        public PageLocationDetail {
            Objects.requireNonNull(tab, "tab");
            Objects.requireNonNull(location, "location");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PageTryoutDetail(
            List<String> steps,
            String lookFor,
            String test
    ) {
        public PageTryoutDetail {
            Objects.requireNonNull(steps, "steps");
            Objects.requireNonNull(lookFor, "lookFor");
            Objects.requireNonNull(test, "test");
            steps = List.copyOf(steps);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ApiFeatureDetail(
            String id,
            String kind,
            String title,
            String description,
            List<String> endpoints,
            List<ApiTryoutDetail> tryouts
    ) implements FeatureDetail {
        public ApiFeatureDetail {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(endpoints, "endpoints");
            Objects.requireNonNull(tryouts, "tryouts");
            endpoints = List.copyOf(endpoints);
            tryouts = List.copyOf(tryouts);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ApiTryoutDetail(
            String test,
            String lookFor
    ) {
        public ApiTryoutDetail {
            Objects.requireNonNull(test, "test");
            Objects.requireNonNull(lookFor, "lookFor");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record DocumentFeatureDetail(
            String id,
            String kind,
            String title,
            String description,
            List<String> files
    ) implements FeatureDetail {
        public DocumentFeatureDetail {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(files, "files");
            files = List.copyOf(files);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CapabilitiesIndexResponse(
            List<CapabilityOriginEntry> capabilities
    ) {
        public CapabilitiesIndexResponse {
            Objects.requireNonNull(capabilities, "capabilities");
            capabilities = List.copyOf(capabilities);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CapabilityOriginEntry(
            String name,
            String title,
            LayerRef layer,
            List<CapabilityOriginRef> origins
    ) {
        public CapabilityOriginEntry {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(layer, "layer");
            Objects.requireNonNull(origins, "origins");
            origins = List.copyOf(origins);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CapabilityOriginRef(
            String step,
            String shortTitle,
            String featureId,
            String featureTitle
    ) {
        public CapabilityOriginRef {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(shortTitle, "shortTitle");
            Objects.requireNonNull(featureId, "featureId");
            Objects.requireNonNull(featureTitle, "featureTitle");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record MilestoneDetailResponse(
            String stageKey,
            String stageName,
            String rawHeadingTitle,
            String status,
            int completedSteps,
            int totalSteps,
            String prevStageKey,
            String nextStageKey,
            String stageScope,
            String milestoneTarget,
            String milestoneStatus,
            boolean milestonePassed,
            String milestoneFile,
            int featureCount,
            CaseCounts caseCounts,
            List<LayerRef> layers,
            List<StepAchievementSummary> achievements,
            MilestoneReportDetail report
    ) {
        public MilestoneDetailResponse {
            Objects.requireNonNull(stageKey, "stageKey");
            Objects.requireNonNull(stageName, "stageName");
            Objects.requireNonNull(rawHeadingTitle, "rawHeadingTitle");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(stageScope, "stageScope");
            Objects.requireNonNull(milestoneTarget, "milestoneTarget");
            Objects.requireNonNull(milestoneStatus, "milestoneStatus");
            Objects.requireNonNull(caseCounts, "caseCounts");
            Objects.requireNonNull(layers, "layers");
            Objects.requireNonNull(achievements, "achievements");
            layers = List.copyOf(layers);
            achievements = List.copyOf(achievements);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record StepAchievementSummary(
            String step,
            String shortTitle,
            String whatToDo,
            String acceptance,
            String spec,
            String status,
            String mergedInto,
            String summary,
            int featureCount,
            List<String> featureTitles,
            List<String> caseGroups,
            CaseCounts caseCounts
    ) {
        public StepAchievementSummary {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(shortTitle, "shortTitle");
            Objects.requireNonNull(whatToDo, "whatToDo");
            Objects.requireNonNull(acceptance, "acceptance");
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(featureTitles, "featureTitles");
            Objects.requireNonNull(caseGroups, "caseGroups");
            Objects.requireNonNull(caseCounts, "caseCounts");
            featureTitles = List.copyOf(featureTitles);
            caseGroups = List.copyOf(caseGroups);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record MilestoneReportDetail(
            String documentTitle,
            List<MilestoneMetaEntry> metadata,
            List<MilestoneSectionDetail> sections,
            String rawMarkdown
    ) {
        public MilestoneReportDetail {
            Objects.requireNonNull(documentTitle, "documentTitle");
            Objects.requireNonNull(metadata, "metadata");
            Objects.requireNonNull(sections, "sections");
            Objects.requireNonNull(rawMarkdown, "rawMarkdown");
            metadata = List.copyOf(metadata);
            sections = List.copyOf(sections);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record MilestoneMetaEntry(
            String label,
            String value
    ) {
        public MilestoneMetaEntry {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(value, "value");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record MilestoneSectionDetail(
            String heading,
            List<String> summary,
            String contentMarkdown
    ) {
        public MilestoneSectionDetail {
            Objects.requireNonNull(heading, "heading");
            Objects.requireNonNull(summary, "summary");
            Objects.requireNonNull(contentMarkdown, "contentMarkdown");
            summary = List.copyOf(summary);
        }
    }
}
