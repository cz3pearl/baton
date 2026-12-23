package me.mzj.baton.lang.prob;

import java.util.List;
import java.util.Objects;

/**
 * 单条问题记录完整运行态快照（规范五、11，{@code docs/tests/README.md} 三、8）。
 */
public record ProblemSnapshot(
        String problemId,
        int problemNo,
        String executionId,
        ProblemKind kind,
        ProblemPositionKind positionKind,
        String position,
        List<String> candidateSources,
        FoundAtSnapshot foundAt,
        JudgmentSnapshot judgment,
        String causeProblemId,
        List<ProblemStepEntry> steps,
        ProblemHandTo handTo,
        ProblemOutcome outcome
) {

    public ProblemSnapshot {
        Objects.requireNonNull(problemId, "problemId");
        if (problemNo < 1) {
            throw new IllegalArgumentException("problemNo 必须 >= 1: " + problemNo);
        }
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(positionKind, "positionKind");
        Objects.requireNonNull(position, "position");
        candidateSources = candidateSources == null ? List.of() : List.copyOf(candidateSources);
        Objects.requireNonNull(foundAt, "foundAt");
        Objects.requireNonNull(judgment, "judgment");
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /**
     * 问题“发现于”快照（校验定义位置分支或核验名称分支）。
     */
    public record FoundAtSnapshot(
            ProblemFoundAtKind kind,
            String position,
            String checkText,
            String name
    ) {

        public FoundAtSnapshot {
            Objects.requireNonNull(kind, "kind");
            if (kind == ProblemFoundAtKind.CHECK) {
                Objects.requireNonNull(position, "position");
                if (name != null) {
                    throw new IllegalArgumentException("校验分支不能包含 name");
                }
            } else {
                Objects.requireNonNull(name, "name");
                if (position != null || checkText != null) {
                    throw new IllegalArgumentException("核验分支不能包含 position 或 checkText");
                }
            }
        }

        public static FoundAtSnapshot check(String position, String checkText) {
            return new FoundAtSnapshot(ProblemFoundAtKind.CHECK, position, checkText, null);
        }

        public static FoundAtSnapshot verification(String name) {
            return new FoundAtSnapshot(ProblemFoundAtKind.VERIFICATION, null, null, name);
        }
    }

    /**
     * 问题“判断”快照（系统表达式计算分支或 AI/机械判断分支）。
     */
    public record JudgmentSnapshot(
            ProblemJudgmentKind kind,
            String expression,
            ProblemExprResult result,
            String conclusion,
            List<String> evidence,
            String reason
    ) {

        public JudgmentSnapshot {
            Objects.requireNonNull(kind, "kind");
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
            if (kind == ProblemJudgmentKind.SYSTEM_EXPR) {
                Objects.requireNonNull(expression, "expression");
                Objects.requireNonNull(result, "result");
                if (conclusion != null || !evidence.isEmpty() || reason != null) {
                    throw new IllegalArgumentException("系统计算分支不能包含 conclusion、evidence 或 reason");
                }
            } else {
                Objects.requireNonNull(conclusion, "conclusion");
                Objects.requireNonNull(reason, "reason");
                if (expression != null || result != null) {
                    throw new IllegalArgumentException("判断分支不能包含 expression 或 result");
                }
            }
        }

        public static JudgmentSnapshot systemExpr(String expression, ProblemExprResult result) {
            return new JudgmentSnapshot(ProblemJudgmentKind.SYSTEM_EXPR, expression, result, null, List.of(), null);
        }

        public static JudgmentSnapshot aiOrMechanical(String conclusion, List<String> evidence, String reason) {
            return new JudgmentSnapshot(ProblemJudgmentKind.AI_OR_MECHANICAL, null, null, conclusion, evidence, reason);
        }
    }

    /**
     * 问题处理经过单步记录快照。
     */
    public record ProblemStepEntry(
            int stepNo,
            String action,
            String result
    ) {

        public ProblemStepEntry {
            if (stepNo < 1) {
                throw new IllegalArgumentException("stepNo 必须 >= 1: " + stepNo);
            }
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(result, "result");
        }
    }
}
