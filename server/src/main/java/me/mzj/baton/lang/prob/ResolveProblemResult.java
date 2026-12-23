package me.mzj.baton.lang.prob;

import java.util.List;
import java.util.Objects;

/**
 * {@code prob.resolve} 执行返回结果：更新后的问题快照与按 {@code (hostInst.rowId ASC, fieldSeq ASC)} 去重排列的受联动字段状态摘要。
 */
public record ResolveProblemResult(
        ProblemSnapshot problem,
        List<FieldStateSummary> updatedFields
) {

    public ResolveProblemResult {
        Objects.requireNonNull(problem, "problem");
        updatedFields = updatedFields == null ? List.of() : List.copyOf(updatedFields);
    }
}
