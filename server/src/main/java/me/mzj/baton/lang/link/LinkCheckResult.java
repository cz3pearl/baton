package me.mzj.baton.lang.link;

import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CatalogEntry;

import java.util.List;
import java.util.Objects;

/**
 * 单环节已定稿入口版本的依赖树解析与 {@code L1}/{@code L2} 校验结果（计划 3.2，供 {@code link.check} 与 3.3 同源复用）：
 * <ul>
 *   <li>通过态（{@code linked == true}）：{@code resolvedEntries} 为按不带版本 {@code identifier} 字典序严格升序排列的已定稿条目列表，
 *       {@code problems} 为空；</li>
 *   <li>不通过态（{@code linked == false}）：{@code resolvedEntries} 为空，{@code problems} 为非空、已去重且按
 *       {@code (rule, at, target/conflict_type)} 严格升序排列的链接问题列表。</li>
 * </ul>
 */
public record LinkCheckResult(
        boolean linked,
        StaticTypeRef entryType,
        List<CatalogEntry.FinalizedEntry> resolvedEntries,
        List<LinkProblem> problems
) {

    public LinkCheckResult {
        Objects.requireNonNull(entryType, "entryType");
        if (entryType.version() == null) {
            throw new IllegalArgumentException("entryType 必须携带定稿版本号: " + entryType.format());
        }
        resolvedEntries = resolvedEntries == null ? List.of() : List.copyOf(resolvedEntries);
        problems = problems == null ? List.of() : List.copyOf(problems);

        if (linked) {
            if (!problems.isEmpty()) {
                throw new IllegalArgumentException("链接通过时 problems 必须为空: " + problems);
            }
            if (resolvedEntries.isEmpty()) {
                throw new IllegalArgumentException("链接通过时 resolvedEntries 不能为空");
            }
            String prev = null;
            for (CatalogEntry.FinalizedEntry entry : resolvedEntries) {
                Objects.requireNonNull(entry, "resolvedEntry");
                if (prev != null && entry.fullName().compareTo(prev) <= 0) {
                    throw new IllegalArgumentException(
                            "resolvedEntries 必须按 identifier 严格升序排列且去重: " + prev + " vs " + entry.fullName()
                    );
                }
                prev = entry.fullName();
            }
        } else {
            if (!resolvedEntries.isEmpty()) {
                throw new IllegalArgumentException("链接未通过时 resolvedEntries 必须为空");
            }
            if (problems.isEmpty()) {
                throw new IllegalArgumentException("链接未通过时 problems 不能为空");
            }
        }
    }

    public static LinkCheckResult passed(
            StaticTypeRef entryType,
            List<CatalogEntry.FinalizedEntry> resolvedEntries
    ) {
        return new LinkCheckResult(true, entryType, resolvedEntries, List.of());
    }

    public static LinkCheckResult failed(
            StaticTypeRef entryType,
            List<LinkProblem> problems
    ) {
        return new LinkCheckResult(false, entryType, List.of(), problems);
    }
}
