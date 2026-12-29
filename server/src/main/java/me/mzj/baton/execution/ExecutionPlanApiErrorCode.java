package me.mzj.baton.execution;

/**
 * 链接、执行计划与阶段 5 执行接口层专用业务冲突错误码（计划 3.4 & 5.9，见 {@code docs/design/execution-plan-api.md} 第二节）：
 * <ul>
 *   <li>{@link #PLAN_PREVIEW_STALE}：准备执行（{@code POST /api/executions/prepare}）时，锁与同一写事务内重算链接校验未通过
 *       或推导出的规范计划文本与请求携带的 {@code expected_preview.plan_json} 不一致；</li>
 *   <li>{@link #EXECUTION_STATE_CHANGED}：作废执行（{@code POST /api/executions/void}）、启动执行（{@code POST /api/executions/start}）
 *       或继续执行（{@code POST /api/executions/resume}）时，库中目标执行当前实际状态/元数据与请求携带的 {@code expected_current} 不一致；</li>
 *   <li>{@link #DYNAMIC_TYPE_NOT_SUPPORTED}：执行计划包含阶段 7 动态类型槽位（{@code dynamic_slots} 非空）或非阶段 5 静态字段种类；</li>
 *   <li>{@link #DEFAULT_MODEL_NOT_CONFIGURED}：启动或继续执行省略 {@code model_instance} 时，库中尚未配置 {@code is_default = 1} 的默认模型实例。</li>
 * </ul>
 */
public enum ExecutionPlanApiErrorCode {
    PLAN_PREVIEW_STALE,
    EXECUTION_STATE_CHANGED,
    DYNAMIC_TYPE_NOT_SUPPORTED,
    DEFAULT_MODEL_NOT_CONFIGURED
}
