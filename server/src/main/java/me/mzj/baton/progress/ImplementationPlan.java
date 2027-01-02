package me.mzj.baton.progress;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 实施计划第四节的只读结构化数据模型（不含进度状态推导）。
 */
public record ImplementationPlan(
        String planFile,
        List<PlanStage> stages,
        List<PlanStep> stepsInOrder,
        Map<String, PlanStep> stepsById
) {
    public ImplementationPlan {
        Objects.requireNonNull(planFile, "planFile");
        Objects.requireNonNull(stages, "stages");
        Objects.requireNonNull(stepsInOrder, "stepsInOrder");
        Objects.requireNonNull(stepsById, "stepsById");
        stages = List.copyOf(stages);
        stepsInOrder = List.copyOf(stepsInOrder);
        LinkedHashMap<String, PlanStep> copiedMap = new LinkedHashMap<>();
        for (Map.Entry<String, PlanStep> entry : stepsById.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "step key");
            Objects.requireNonNull(entry.getValue(), "step value");
            copiedMap.put(entry.getKey(), entry.getValue());
        }
        stepsById = Collections.unmodifiableMap(copiedMap);
    }

    public record PlanStage(
            String key,
            String name,
            String rawHeadingTitle,
            String stageScope,
            String milestoneTarget,
            List<PlanStep> steps
    ) {
        public PlanStage {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(rawHeadingTitle, "rawHeadingTitle");
            Objects.requireNonNull(stageScope, "stageScope");
            Objects.requireNonNull(milestoneTarget, "milestoneTarget");
            Objects.requireNonNull(steps, "steps");
            steps = List.copyOf(steps);
        }

        public PlanStage(String key, String name, String rawHeadingTitle, List<PlanStep> steps) {
            this(key, name, rawHeadingTitle, "", "", steps);
        }
    }

    public record PlanStep(
            String step,
            String stageKey,
            int orderIndex,
            String shortTitle,
            String whatToDo,
            String acceptance,
            String spec
    ) {
        public PlanStep {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(stageKey, "stageKey");
            if (orderIndex < 0) {
                throw new IllegalArgumentException("orderIndex 不能为负数: " + orderIndex);
            }
            Objects.requireNonNull(shortTitle, "shortTitle");
            Objects.requireNonNull(whatToDo, "whatToDo");
            Objects.requireNonNull(acceptance, "acceptance");
            Objects.requireNonNull(spec, "spec");
        }
    }
}
