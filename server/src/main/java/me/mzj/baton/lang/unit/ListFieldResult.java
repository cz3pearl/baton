package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot;

import java.util.List;
import java.util.Objects;

/**
 * {@code unit.list_field} 运行单元返回结果：
 * <ul>
 *   <li>内置值列表、引用列表或静态复合列表落地前失败未创建子实例时：{@code childInstances == null}，导出固定 3 键顺序
 *       {@code ["instance", "deferred_checks", "problems"]}；</li>
 *   <li>静态复合列表成功落地（含 {@code 0} 项静态复合列表落地为 {@code List.of()} 及子实例落地后字段校验未通过）时：
 *       {@code childInstances != null}，导出固定 4 键顺序
 *       {@code ["instance", "child_instances", "deferred_checks", "problems"]}。</li>
 * </ul>
 */
public record ListFieldResult(
        InstanceSnapshot instance,
        List<InstanceSnapshot> childInstances,
        List<DeferredCheckEntry> deferredChecks,
        List<ProblemSnapshot> problems
) {

    public ListFieldResult {
        Objects.requireNonNull(instance, "instance");
        if (childInstances != null) {
            childInstances = List.copyOf(childInstances);
        }
        deferredChecks = List.copyOf(Objects.requireNonNull(deferredChecks, "deferredChecks"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }
}
