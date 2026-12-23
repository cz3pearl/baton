package me.mzj.baton.lang.prob;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@code prob.resolve} 结构化入参承载记录。
 */
public record ResolveProblemInput(
        String executionId,
        String problemId,
        String action,
        boolean hasInvolvedFields,
        List<String> involvedFields,
        boolean hasProvidedBy,
        String providedBy,
        boolean hasProvideWhen,
        String provideWhen
) {

    public ResolveProblemInput {
        involvedFields = involvedFields == null
                ? null
                : Collections.unmodifiableList(new ArrayList<>(involvedFields));
    }

    public ResolveProblemInput(
            String executionId,
            String problemId,
            String action,
            List<String> involvedFields,
            String providedBy,
            String provideWhen
    ) {
        this(
                executionId,
                problemId,
                action,
                involvedFields != null,
                involvedFields,
                providedBy != null,
                providedBy,
                provideWhen != null,
                provideWhen
        );
    }
}
