package me.mzj.baton.lang.prob;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@code prob.record} 结构化入参承载记录及其嵌套 {@code found_at}、{@code judgment} 输入。
 */
public record RecordProblemInput(
        String executionId,
        String kind,
        String position,
        boolean hasCandidateSources,
        List<String> candidateSources,
        FoundAtInput foundAt,
        JudgmentInput judgment,
        boolean hasCauseProblemId,
        String causeProblemId
) {

    public RecordProblemInput {
        candidateSources = candidateSources == null
                ? null
                : Collections.unmodifiableList(new ArrayList<>(candidateSources));
    }

    public RecordProblemInput(
            String executionId,
            String kind,
            String position,
            List<String> candidateSources,
            FoundAtInput foundAt,
            JudgmentInput judgment,
            String causeProblemId
    ) {
        this(
                executionId,
                kind,
                position,
                candidateSources != null,
                candidateSources,
                foundAt,
                judgment,
                causeProblemId != null,
                causeProblemId
        );
    }

    public record FoundAtInput(
            String kind,
            boolean hasPosition,
            String position,
            boolean hasCheckText,
            String checkText,
            boolean hasName,
            String name
    ) {

        public static FoundAtInput ofCheck(String position, String checkText) {
            return new FoundAtInput(
                    ProblemFoundAtKind.CHECK.label(),
                    true,
                    position,
                    checkText != null,
                    checkText,
                    false,
                    null
            );
        }

        public static FoundAtInput ofVerification(String name) {
            return new FoundAtInput(
                    ProblemFoundAtKind.VERIFICATION.label(),
                    false,
                    null,
                    false,
                    null,
                    true,
                    name
            );
        }
    }

    public record JudgmentInput(
            String kind,
            boolean hasExpression,
            String expression,
            boolean hasResult,
            String result,
            boolean hasConclusion,
            String conclusion,
            boolean hasEvidence,
            List<String> evidence,
            boolean hasReason,
            String reason
    ) {

        public JudgmentInput {
            evidence = evidence == null
                    ? null
                    : Collections.unmodifiableList(new ArrayList<>(evidence));
        }

        public static JudgmentInput ofSystemExpr(String expression, String result) {
            return new JudgmentInput(
                    ProblemJudgmentKind.SYSTEM_EXPR.label(),
                    true,
                    expression,
                    true,
                    result,
                    false,
                    null,
                    false,
                    null,
                    false,
                    null
            );
        }

        public static JudgmentInput ofJudgment(String conclusion, List<String> evidence, String reason) {
            return new JudgmentInput(
                    ProblemJudgmentKind.AI_OR_MECHANICAL.label(),
                    false,
                    null,
                    false,
                    null,
                    true,
                    conclusion,
                    evidence != null,
                    evidence,
                    true,
                    reason
            );
        }
    }
}
