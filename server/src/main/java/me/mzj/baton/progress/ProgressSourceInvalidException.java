package me.mzj.baton.progress;

import java.util.List;
import java.util.Objects;

/**
 * 构建进度读取时 R1–R8 核对未通过异常（对应 HTTP 500 + PROGRESS_SOURCE_INVALID）。
 */
public final class ProgressSourceInvalidException extends RuntimeException {

    public static final String ERROR_CODE = "PROGRESS_SOURCE_INVALID";

    private final List<ProgressIssue> issues;

    public ProgressSourceInvalidException(List<ProgressIssue> issues) {
        super(buildMessage(issues));
        this.issues = issues.stream()
                .map(issue -> Objects.requireNonNull(issue, "issue"))
                .sorted(ProgressIssue.COMPARATOR)
                .toList();
    }

    private static String buildMessage(List<ProgressIssue> issues) {
        Objects.requireNonNull(issues, "issues");
        if (issues.isEmpty()) {
            throw new IllegalArgumentException("核对失败异常的问题列表不能为空");
        }
        return "构建进度与交付说明核对未通过（共 " + issues.size() + " 处问题）";
    }

    public List<ProgressIssue> issues() {
        return issues;
    }
}
