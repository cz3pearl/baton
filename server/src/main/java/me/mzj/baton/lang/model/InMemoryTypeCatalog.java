package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link TypeCatalog} 的内存实现（计划 1.3）：
 * 支持按包加载内置类型与设计草稿，拒绝同名覆盖；本步不含已定稿版本，带版本的全名一律返回 {@link Optional#empty()}。
 */
public final class InMemoryTypeCatalog implements TypeCatalog {

    private final Map<String, CatalogEntry.BuiltinEntry> builtins = new LinkedHashMap<>();
    private final Map<String, CatalogEntry.DraftEntry> drafts = new LinkedHashMap<>();

    private InMemoryTypeCatalog() {
    }

    public static InMemoryTypeCatalog empty() {
        return new InMemoryTypeCatalog();
    }

    public static InMemoryTypeCatalog withBuiltins() {
        InMemoryTypeCatalog catalog = new InMemoryTypeCatalog();
        catalog.loadPackage(BuiltinTypes.packageDef());
        return catalog;
    }

    public void loadPackage(TypePackage pkg) {
        Objects.requireNonNull(pkg, "pkg");
        if (pkg.packageKind() == PackageKind.BUILTIN) {
            for (ValueTypeEntry vt : pkg.valueTypes()) {
                String key = vt.identifier().name();
                requireAbsent(key);
                builtins.put(key, new CatalogEntry.BuiltinValue(vt));
            }
            for (CompositeTypeDef ct : pkg.types()) {
                String key = ct.identifier().format();
                requireAbsent(key);
                builtins.put(key, new CatalogEntry.BuiltinComposite(ct));
            }
        } else {
            String designName = pkg.design().name();
            for (CompositeTypeDef ct : pkg.types()) {
                String key = ct.identifier().format();
                requireAbsent(key);
                drafts.put(key, new CatalogEntry.DraftEntry(designName, ct));
            }
        }
    }

    private void requireAbsent(String fullName) {
        if (builtins.containsKey(fullName) || drafts.containsKey(fullName)) {
            throw new DuplicateTypeException("内存类型目录中已存在同名类型: " + fullName);
        }
    }

    @Override
    public Optional<CatalogEntry> findByName(String typeName, String designName) {
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(typeName);
        } catch (LexException ex) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "非法的类型全名: " + typeName, ex);
        }
        if (parsed instanceof DynamicFieldTypeRef) {
            throw new ModelFormatException(ModelErrorCode.TYPE_INVALID, "按全名查找不接受动态类型写法: " + typeName);
        }
        if (parsed instanceof BuiltinTypeRef b) {
            return findBuiltin(b).map(e -> e);
        }
        StaticTypeRef s = (StaticTypeRef) parsed;
        if (s.version() != null) {
            return findFinalized(s.name(), s.version()).map(e -> e);
        }
        return findDraft(s.name(), designName).map(e -> e);
    }

    @Override
    public Optional<CatalogEntry.BuiltinEntry> findBuiltin(BuiltinTypeRef ref) {
        if (ref == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(builtins.get(ref.name()));
    }

    @Override
    public Optional<CatalogEntry.DraftEntry> findDraft(String fullName, String designName) {
        if (fullName == null) {
            return Optional.empty();
        }
        CatalogEntry.DraftEntry draft = drafts.get(fullName);
        if (draft == null) {
            return Optional.empty();
        }
        if (designName != null && !designName.equals(draft.designName())) {
            return Optional.empty();
        }
        return Optional.of(draft);
    }

    @Override
    public Optional<CatalogEntry.FinalizedEntry> findFinalized(String fullName, int version) {
        return Optional.empty();
    }
}
