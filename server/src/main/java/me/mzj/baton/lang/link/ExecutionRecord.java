package me.mzj.baton.lang.link;

import java.util.Objects;

/**
 * 单环节执行记录领域模型（规范五、2，五、16，七 V9）。
 * {@code rootInstanceId} 恒等于 {@code executionId}。
 */
public record ExecutionRecord(
        String executionId,
        String rootInstanceId,
        String stage,
        String entryType,
        ExecutionStatus status,
        ExecutionOutcome outcome,
        String supersededBy
) {
    public ExecutionRecord {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(rootInstanceId, "rootInstanceId");
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(entryType, "entryType");
        Objects.requireNonNull(status, "status");
        if (!executionId.equals(rootInstanceId)) {
            throw new IllegalArgumentException("rootInstanceId 必须与 executionId 相等: "
                    + rootInstanceId + " != " + executionId);
        }
        if (status == ExecutionStatus.ENDED) {
            if (outcome == null) {
                throw new IllegalArgumentException("ENDED 状态必须包含非空 outcome");
            }
        } else if (outcome != null) {
            throw new IllegalArgumentException("非 ENDED 状态不能包含 outcome: " + status);
        }
        if (supersededBy != null) {
            if (status != ExecutionStatus.ENDED || outcome != ExecutionOutcome.VOIDED) {
                throw new IllegalArgumentException("仅 ENDED + VOIDED 状态允许记录 supersededBy");
            }
            if (supersededBy.equals(executionId)) {
                throw new IllegalArgumentException("supersededBy 不能指向自身: " + executionId);
            }
        }
    }
}
