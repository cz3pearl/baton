package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * 步骤 5.5 {@code unit.type_check} 运行单元不可变返回结果模型。
 */
public record TypeCheckResult(
        InstanceSnapshot instance,
        List<CheckItemResult> checkResults,
        List<ProblemSnapshot> problems
) {
    public TypeCheckResult {
        Objects.requireNonNull(instance, "instance");
        checkResults = List.copyOf(Objects.requireNonNull(checkResults, "checkResults"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }

    public record CheckItemResult(
            int checkIndex,
            String at,
            String form,
            String status,
            String evalResult,
            String problemId,
            List<String> retriedFields,
            Boolean retryResolved
    ) {
        public CheckItemResult {
            if (checkIndex < 1) {
                throw new IllegalArgumentException("checkIndex 必须 >= 1: " + checkIndex);
            }
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(form, "form");
            Objects.requireNonNull(status, "status");
            retriedFields = retriedFields == null ? null : List.copyOf(retriedFields);
            if ((retriedFields == null) != (retryResolved == null)) {
                throw new IllegalArgumentException("retriedFields 与 retryResolved 必须同现或同省");
            }
        }
    }
}
