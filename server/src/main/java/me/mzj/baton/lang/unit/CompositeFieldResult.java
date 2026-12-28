package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.run.DependencyPredicates;

import java.util.List;
import java.util.Objects;

/**
 * {@code unit.composite_field} 运行单元返回结果：
 * <ul>
 *   <li>未创建子实例时：{@code childInstance == null && childArgs == null}，导出固定 3 键顺序
 *       {@code ["instance", "deferred_checks", "problems"]}；</li>
 *   <li>已创建子实例时：{@code childInstance != null && childArgs != null}，导出固定 5 键顺序
 *       {@code ["instance", "child_instance", "child_args", "deferred_checks", "problems"]}。</li>
 * </ul>
 */
public record CompositeFieldResult(
        InstanceSnapshot instance,
        InstanceSnapshot childInstance,
        List<DependencyPredicates.ChildArgumentBinding> childArgs,
        List<DeferredCheckEntry> deferredChecks,
        List<ProblemSnapshot> problems
) {

    public CompositeFieldResult {
        Objects.requireNonNull(instance, "instance");
        deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
        if ((childInstance == null) != (childArgs == null)) {
            throw new IllegalArgumentException(
                    "CompositeFieldResult 中 childInstance 与 childArgs 必须同时出现或同时为 null"
            );
        }
        if (childArgs != null) {
            childArgs = List.copyOf(childArgs);
        }
    }
}
