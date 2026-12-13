package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.TypeDependencies;
import me.mzj.baton.lang.check.TypeDependencies.TypeUsage;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 自下而上拓扑排序与级联范围计算（计划 2.4、2.5 共用）：
 * 依赖提取统一使用 {@link TypeDependencies#extractReferencedTypes}，不另写依赖扫描。
 */
public final class CascadeScopeCalculator {

    private CascadeScopeCalculator() {
    }

    /**
     * 自下而上拓扑排序；每一步从当前依赖已全部就绪的结点中取全名字典序最小者出队（与参考实现 {@code _topo_sort} 一致）。
     * {@code depMap} 中指向 {@code nodes} 之外的依赖自动忽略；遇到环时抛 {@link IllegalStateException}（定稿前已由 S3 拦截）。
     */
    public static List<String> topoSort(Collection<String> nodes, Map<String, Set<String>> depMap) {
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(depMap, "depMap");
        Set<String> nodeSet = new LinkedHashSet<>(nodes);
        Map<String, Set<String>> scopedDeps = new HashMap<>(nodeSet.size());
        for (String u : nodeSet) {
            Set<String> raw = depMap.getOrDefault(u, Set.of());
            Set<String> filtered = new HashSet<>();
            for (String v : raw) {
                if (nodeSet.contains(v)) {
                    filtered.add(v);
                }
            }
            scopedDeps.put(u, filtered);
        }

        Set<String> done = new HashSet<>(nodeSet.size());
        List<String> order = new ArrayList<>(nodeSet.size());
        while (order.size() < nodeSet.size()) {
            String next = null;
            for (String u : nodeSet) {
                if (done.contains(u)) {
                    continue;
                }
                if (done.containsAll(scopedDeps.get(u))) {
                    if (next == null || u.compareTo(next) < 0) {
                        next = u;
                    }
                }
            }
            if (next == null) {
                Set<String> remaining = new TreeSet<>(nodeSet);
                remaining.removeAll(done);
                throw new IllegalStateException("拓扑排序遇到环（应由 S3 拒绝）: " + remaining);
            }
            order.add(next);
            done.add(next);
        }
        return List.copyOf(order);
    }

    /**
     * 计算级联范围（规范二、5 级联第 1 步，2.5 原样沿用）：
     * 每个已定稿类型按它最新定稿版本中 V2 记下的下层类型确定直接依赖（不回追历史版本）；
     * 凡直接或间接用到 {@code newlyFinalizedIds} 中任一类型的已定稿类型（包括本设计刚定稿的类型自身），均收入范围。
     */
    public static Set<String> computeScope(
            Map<String, CompositeTypeDef> latestFinalizedDefs,
            Set<String> newlyFinalizedIds
    ) {
        Objects.requireNonNull(latestFinalizedDefs, "latestFinalizedDefs");
        Objects.requireNonNull(newlyFinalizedIds, "newlyFinalizedIds");
        if (latestFinalizedDefs.isEmpty() || newlyFinalizedIds.isEmpty()) {
            return Set.of();
        }

        Map<String, Set<String>> directDeps = new HashMap<>(latestFinalizedDefs.size());
        for (Map.Entry<String, CompositeTypeDef> e : latestFinalizedDefs.entrySet()) {
            Set<String> deps = new HashSet<>();
            for (TypeUsage usage : TypeDependencies.extractReferencedTypes(e.getValue(), "")) {
                if (usage.typeRef() instanceof StaticTypeRef s) {
                    deps.add(s.name());
                }
            }
            directDeps.put(e.getKey(), deps);
        }

        Set<String> scope = new TreeSet<>();
        for (String ident : latestFinalizedDefs.keySet()) {
            if (usesNewlyFinalized(ident, directDeps, latestFinalizedDefs.keySet(), newlyFinalizedIds, new HashSet<>())) {
                scope.add(ident);
            }
        }
        return Set.copyOf(scope);
    }

    /**
     * 判断某已定稿定义中是否存在版本号低于 {@code latestVersions} 最新版本号的下层引用。
     */
    public static boolean hasOutdatedReferences(CompositeTypeDef def, Map<String, Integer> latestVersions) {
        Objects.requireNonNull(def, "def");
        Objects.requireNonNull(latestVersions, "latestVersions");
        for (TypeUsage usage : TypeDependencies.extractReferencedTypes(def, "")) {
            if (usage.typeRef() instanceof StaticTypeRef s && s.version() != null) {
                Integer latest = latestVersions.get(s.name());
                if (latest != null && s.version() < latest) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean usesNewlyFinalized(
            String current,
            Map<String, Set<String>> directDeps,
            Set<String> knownFinalized,
            Set<String> newlyFinalizedIds,
            Set<String> visiting
    ) {
        if (!visiting.add(current)) {
            return false;
        }
        for (String dep : directDeps.getOrDefault(current, Set.of())) {
            if (newlyFinalizedIds.contains(dep)) {
                return true;
            }
            if (knownFinalized.contains(dep)
                    && usesNewlyFinalized(dep, directDeps, knownFinalized, newlyFinalizedIds, visiting)) {
                return true;
            }
        }
        return false;
    }
}
