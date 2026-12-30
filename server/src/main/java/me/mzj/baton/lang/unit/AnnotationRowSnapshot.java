package me.mzj.baton.lang.unit;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@code run_annotation} 与 {@code run_annotation_evidence} 人工引导回答注解单行确定性运行态值对象
 * （规范 {@code 五、13}，原则 {@code R1}、{@code R3}、{@code R7}）。
 */
public record AnnotationRowSnapshot(
        String annotationId,
        int annotationNo,
        String executionId,
        String askingInstanceId,
        String askingPosition,
        String askingField,
        String problemId,
        String materialDoc,
        String questionText,
        AnnotationImpactStatus impactStatus,
        String targetInstanceId,
        String targetPosition,
        List<String> evidencePositions,
        String impactReason,
        String regenStartInstanceId,
        String newStartInstanceId
) {

    public AnnotationRowSnapshot {
        Objects.requireNonNull(annotationId, "annotationId");
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(askingInstanceId, "askingInstanceId");
        Objects.requireNonNull(askingPosition, "askingPosition");
        Objects.requireNonNull(askingField, "askingField");
        Objects.requireNonNull(problemId, "problemId");
        Objects.requireNonNull(materialDoc, "materialDoc");
        Objects.requireNonNull(questionText, "questionText");
        Objects.requireNonNull(impactStatus, "impactStatus");
        if (annotationNo < 1) {
            throw new IllegalArgumentException("annotationNo 必须 >= 1: " + annotationNo);
        }
        String expectedId = "a" + annotationNo;
        if (!expectedId.equals(annotationId)) {
            throw new IllegalArgumentException(
                    "annotationId (" + annotationId + ") 必须等于 " + expectedId
            );
        }
        switch (impactStatus) {
            case DEFAULT_LOCAL -> {
                if (targetInstanceId != null
                        || targetPosition != null
                        || evidencePositions != null
                        || impactReason != null) {
                    throw new IllegalArgumentException(
                            "DEFAULT_LOCAL 状态不得携带 target_*、evidencePositions 或 impactReason"
                    );
                }
            }
            case NO_PROPAGATE -> {
                if (targetInstanceId != null
                        || targetPosition != null
                        || evidencePositions != null
                        || impactReason == null
                        || impactReason.isBlank()) {
                    throw new IllegalArgumentException(
                            "NO_PROPAGATE 状态必须携带非空 impactReason 且不得携带 target_* 或 evidencePositions"
                    );
                }
            }
            case PROPAGATED -> {
                if (targetInstanceId == null
                        || targetInstanceId.isBlank()
                        || targetInstanceId.equals(askingInstanceId)
                        || targetPosition == null
                        || targetPosition.isBlank()
                        || evidencePositions == null
                        || evidencePositions.isEmpty()
                        || impactReason == null
                        || impactReason.isBlank()) {
                    throw new IllegalArgumentException(
                            "PROPAGATED 状态必须携带不同于 askingInstanceId 的 targetInstanceId、"
                                    + "targetPosition、非空 evidencePositions 与非空 impactReason"
                    );
                }
                evidencePositions = List.copyOf(evidencePositions);
            }
        }
        boolean hasRegenStart = regenStartInstanceId != null;
        boolean hasNewStart = newStartInstanceId != null;
        if (hasRegenStart != hasNewStart) {
            throw new IllegalArgumentException("regenStartInstanceId 与 newStartInstanceId 必须同时出现或同时省略");
        }
        if (hasRegenStart && regenStartInstanceId.equals(newStartInstanceId)) {
            throw new IllegalArgumentException("regenStartInstanceId 与 newStartInstanceId 不能相同");
        }
    }

    /**
     * {@code run_annotation.impact_status} 三态枚举（步骤 6.2 使用 {@link #DEFAULT_LOCAL}，步骤 6.3 扩展其余两态）。
     */
    public enum AnnotationImpactStatus {
        DEFAULT_LOCAL("DEFAULT_LOCAL"),
        NO_PROPAGATE("NO_PROPAGATE"),
        PROPAGATED("PROPAGATED");

        private final String code;

        AnnotationImpactStatus(String code) {
            this.code = Objects.requireNonNull(code, "code");
        }

        public String code() {
            return code;
        }

        public static AnnotationImpactStatus fromCode(String code) {
            return tryFromCode(code)
                    .orElseThrow(() -> new IllegalArgumentException("未知的注解影响范围状态码: " + code));
        }

        public static Optional<AnnotationImpactStatus> tryFromCode(String code) {
            if (code == null) {
                return Optional.empty();
            }
            for (AnnotationImpactStatus item : values()) {
                if (item.code.equals(code)) {
                    return Optional.of(item);
                }
            }
            return Optional.empty();
        }
    }
}
