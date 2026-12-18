package me.mzj.baton.execution;

/**
 * 链接与执行计划接口层专用确认依据冲突错误码（计划 3.4，见 {@code docs/design/execution-plan-api.md} 第二节）：
 * <ul>
 *   <li>{@link #PLAN_PREVIEW_STALE}：准备执行（{@code POST /api/executions/prepare}）时，锁与同一写事务内重算链接校验未通过
 *       或推导出的规范计划文本与请求携带的 {@code expected_preview.plan_json} 不一致；</li>
 *   <li>{@link #EXECUTION_STATE_CHANGED}：作废执行（{@code POST /api/executions/void}）时，库中目标执行当前实际状态/元数据
 *       与请求携带的 {@code expected_current} 不一致。</li>
 * </ul>
 */
public enum ExecutionPlanApiErrorCode {
    PLAN_PREVIEW_STALE,
    EXECUTION_STATE_CHANGED
}
