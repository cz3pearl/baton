package me.mzj.baton.lang.link;

import me.mzj.baton.lang.check.TypeDependencies;
import me.mzj.baton.lang.check.TypeDependencies.TypeUsage;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.TypeCatalog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 单环节已定稿入口版本的 {@code V2} 静态依赖树解析与 {@code L1}、{@code L2} 链接校验器（规范 {@code 五、3}，计划 3.2）：
 * <ul>
 *   <li>仅面向 {@link TypeCatalog} 的 {@code findFinalized} 与 {@code findBuiltin} 只读接口，绝不调用 {@code findDraft}、绝不向草稿递归；</li>
 *   <li>同源复用 {@link TypeDependencies#extractReferencedTypes} 提取 {@code V2} 类型引用范围；</li>
 *   <li>不在第一处报错停下，完整遍历所有可达已定稿分支，按 {@code (at, target)} 去重 {@code L1}，在全部已达 {@code FINAL} 静态类型节点上汇总
 *       {@code L2}，最终按 {@code (rule, at, target/conflict_type)} 严格升序输出。</li>
 * </ul>
 */
public final class DependencyTreeResolver {

    private DependencyTreeResolver() {
    }

    public static LinkCheckResult resolveAndCheck(TypeCatalog catalog, StaticTypeRef entryRef) {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(entryRef, "entryRef");
        if (entryRef.version() == null) {
            throw new IllegalArgumentException("链接解析入口类型必须携带定稿版本号: " + entryRef.format());
        }

        DefPosition entryAt = new DefPosition(entryRef, null);
        Optional<CatalogEntry.FinalizedEntry> rootOpt = catalog.findFinalized(entryRef.name(), entryRef.version());
        if (rootOpt.isEmpty()) {
            return LinkCheckResult.failed(
                    entryRef,
                    List.of(new LinkProblem.L1Unavailable(entryAt, entryRef.format()))
            );
        }

        Map<VersionedNodeKey, CatalogEntry.FinalizedEntry> visited = new LinkedHashMap<>();
        Deque<CatalogEntry.FinalizedEntry> stack = new ArrayDeque<>();
        Map<String, Boolean> builtinExistsCache = new HashMap<>();
        Set<LinkProblem.L1Unavailable> l1Problems = new LinkedHashSet<>();

        CatalogEntry.FinalizedEntry rootEntry = rootOpt.get();
        visited.put(new VersionedNodeKey(rootEntry.fullName(), rootEntry.version()), rootEntry);
        stack.push(rootEntry);

        while (!stack.isEmpty()) {
            CatalogEntry.FinalizedEntry current = stack.pop();
            StaticTypeRef ownerRef = new StaticTypeRef(current.fullName(), current.version());
            for (TypeUsage usage : TypeDependencies.extractReferencedTypes(current.definition(), "")) {
                DefPosition atPos = new DefPosition(ownerRef, usage.member());
                TypeRef ref = usage.typeRef();
                switch (ref) {
                    case BuiltinTypeRef b -> {
                        boolean exists = builtinExistsCache.computeIfAbsent(
                                b.name(),
                                ignored -> catalog.findBuiltin(b).isPresent()
                        );
                        if (!exists) {
                            l1Problems.add(new LinkProblem.L1Unavailable(atPos, b.format()));
                        }
                    }
                    case StaticTypeRef s -> {
                        if (s.version() == null) {
                            l1Problems.add(new LinkProblem.L1Unavailable(atPos, s.format()));
                        } else {
                            VersionedNodeKey depKey = new VersionedNodeKey(s.name(), s.version());
                            if (!visited.containsKey(depKey)) {
                                Optional<CatalogEntry.FinalizedEntry> depOpt =
                                        catalog.findFinalized(s.name(), s.version());
                                if (depOpt.isEmpty()) {
                                    l1Problems.add(new LinkProblem.L1Unavailable(atPos, s.format()));
                                } else {
                                    visited.put(depKey, depOpt.get());
                                    stack.push(depOpt.get());
                                }
                            }
                        }
                    }
                    default -> l1Problems.add(new LinkProblem.L1Unavailable(atPos, ref.format()));
                }
            }
        }

        Map<String, NavigableSet<Integer>> versionsByIdent = new TreeMap<>();
        for (VersionedNodeKey key : visited.keySet()) {
            versionsByIdent.computeIfAbsent(key.fullName(), k -> new TreeSet<>()).add(key.version());
        }

        List<LinkProblem.L2Conflict> l2Problems = new ArrayList<>();
        for (Map.Entry<String, NavigableSet<Integer>> e : versionsByIdent.entrySet()) {
            if (e.getValue().size() >= 2) {
                l2Problems.add(new LinkProblem.L2Conflict(entryAt, e.getKey(), List.copyOf(e.getValue())));
            }
        }

        if (!l1Problems.isEmpty() || !l2Problems.isEmpty()) {
            List<LinkProblem> allProblems = new ArrayList<>(l1Problems.size() + l2Problems.size());
            allProblems.addAll(l1Problems);
            allProblems.addAll(l2Problems);
            allProblems.sort(LinkProblem.COMPARATOR);
            return LinkCheckResult.failed(entryRef, allProblems);
        }

        List<CatalogEntry.FinalizedEntry> resolvedEntries = new ArrayList<>(visited.values());
        resolvedEntries.sort(Comparator.comparing(CatalogEntry.FinalizedEntry::fullName));
        return LinkCheckResult.passed(entryRef, resolvedEntries);
    }

    private record VersionedNodeKey(String fullName, int version) {
    }
}
