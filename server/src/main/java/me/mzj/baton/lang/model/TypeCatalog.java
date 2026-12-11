package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.BuiltinTypeRef;

import java.util.List;
import java.util.Optional;

/**
 * 类型目录接口：按类型全名（及版本、可选设计上下文）查找内置类型、草稿或已定稿版本。
 * 本步提供内存实现；第 2 阶段由数据库类型目录实现同一接口。
 */
public interface TypeCatalog {

    /**
     * 按类型全名字符串查找。
     * 若写法不是合法的内置或静态类型全名（如含动态类型 {@code {X}}、{@code dyn/...}、{@code def/core/...@1}），
     * 抛出 {@link ModelFormatException}（错误码 {@link ModelErrorCode#TYPE_INVALID}）。
     */
    default Optional<CatalogEntry> findByName(String typeName) {
        return findByName(typeName, null);
    }

    /**
     * 在可选的设计上下文中按类型全名字符串查找（供限定草稿仅在本设计内可见）。
     */
    Optional<CatalogEntry> findByName(String typeName, String designName);

    Optional<CatalogEntry.BuiltinEntry> findBuiltin(BuiltinTypeRef ref);

    Optional<CatalogEntry.DraftEntry> findDraft(String fullName, String designName);

    /**
     * 查找带版本号的已定稿静态类型。
     */
    Optional<CatalogEntry.FinalizedEntry> findFinalized(String fullName, int version);

    /**
     * 查找某静态类型当前的最新已定稿版本；无已定稿版本时返回 {@link Optional#empty()}。
     */
    Optional<CatalogEntry.FinalizedEntry> findLatestFinalized(String fullName);

    /**
     * 按装入顺序列出目录中的全部已定稿版本条目（只读视图）。
     */
    List<CatalogEntry.FinalizedEntry> listFinalizedEntries();
}
