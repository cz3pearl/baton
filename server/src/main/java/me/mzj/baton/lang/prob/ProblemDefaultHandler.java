package me.mzj.baton.lang.prob;

/**
 * 供阶段 5–7 按问题种类（{@link ProblemKind}）逐个注册的默认自动处理器函数式接口（规范五、11，计划 4.4）。
 *
 * @param <C> 执行器传入的运行上下文类型
 * @param <R> 默认处理器的返回结果类型
 */
@FunctionalInterface
public interface ProblemDefaultHandler<C, R> {

    R handle(ProblemSnapshot problem, C context);
}
