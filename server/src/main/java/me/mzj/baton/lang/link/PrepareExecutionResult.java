package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Objects;

/**
 * {@code link.prepare_execution} 返回值模型（规范 {@code 五、3}、{@code 五、11}，计划 3.3）：
 * <ul>
 *   <li>通过态（{@code linked == true}）：携带已落库（{@code status == PLANNED}）的执行记录与 {@code baton-plan/1} 计划快照；</li>
 *   <li>不通过态（{@code linked == false}）：携带含 {@code L1}/{@code L2} 链接问题的 {@link LinkCheckResult}（不写库、零标识消耗）。</li>
 * </ul>
 */
public record PrepareExecutionResult(
        boolean linked,
        ExecutionRecord execution,
        ObjectNode plan,
        LinkCheckResult failedLinkResult
) {

    public PrepareExecutionResult {
        if (linked) {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(plan, "plan");
            if (execution.status() != ExecutionStatus.PLANNED) {
                throw new IllegalArgumentException("prepareExecution 通过态执行状态必须为 PLANNED: " + execution.status());
            }
            if (failedLinkResult != null) {
                throw new IllegalArgumentException("prepareExecution 通过态不能携带 failedLinkResult");
            }
            plan = plan.deepCopy();
        } else {
            Objects.requireNonNull(failedLinkResult, "failedLinkResult");
            if (failedLinkResult.linked()) {
                throw new IllegalArgumentException("failedLinkResult 必须是未通过的链接校验结果");
            }
            if (execution != null || plan != null) {
                throw new IllegalArgumentException("prepareExecution 未通过态不能携带 execution 或 plan");
            }
        }
    }

    @Override
    public ObjectNode plan() {
        return plan == null ? null : plan.deepCopy();
    }

    public static PrepareExecutionResult planned(ExecutionRecord execution, ObjectNode plan) {
        return new PrepareExecutionResult(true, execution, plan, null);
    }

    public static PrepareExecutionResult notStarted(LinkCheckResult failedLinkResult) {
        return new PrepareExecutionResult(false, null, null, failedLinkResult);
    }
}
