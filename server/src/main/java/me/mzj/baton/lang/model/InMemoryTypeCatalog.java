package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * {@link TypeCatalog} 的内存实现（计划 1.3、1.5）：
 * 支持按包加载内置类型与设计草稿，以及按条目装入已定稿版本。
 * 同一静态类型允许在存在已定稿版本的同时拥有一份设计草稿，但拒绝同名内置/草稿覆盖或同一版本号重复装入。
 */
public final class InMemoryTypeCatalog implements TypeCatalog {

    private final Map<String, CatalogEntry.BuiltinEntry> builtins = new LinkedHashMap<>();
    private final Map<String, CatalogEntry.DraftEntry> drafts = new LinkedHashMap<>();
    private final Map<String, NavigableMap<Integer, CatalogEntry.FinalizedEntry>> finalizedByType = new LinkedHashMap<>();
    private final List<CatalogEntry.FinalizedEntry> finalizedEntries = new ArrayList<>();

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
                requireBuiltinOrDraftAbsent(key);
                if (finalizedByType.containsKey(key)) {
                    throw new DuplicateTypeException("内存类型目录中已存在同名已定稿类型: " + key);
                }
                builtins.put(key, new CatalogEntry.BuiltinValue(vt));
            }
            for (CompositeTypeDef ct : pkg.types()) {
                String key = ct.identifier().format();
                requireBuiltinOrDraftAbsent(key);
                if (finalizedByType.containsKey(key)) {
                    throw new DuplicateTypeException("内存类型目录中已存在同名已定稿类型: " + key);
                }
                builtins.put(key, new CatalogEntry.BuiltinComposite(ct));
            }
        } else {
            String designName = pkg.design().name();
            for (CompositeTypeDef ct : pkg.types()) {
                String key = ct.identifier().format();
                requireBuiltinOrDraftAbsent(key);
                drafts.put(key, new CatalogEntry.DraftEntry(designName, ct));
            }
        }
    }

    public void addFinalized(CatalogEntry.FinalizedEntry entry) {
        Objects.requireNonNull(entry, "entry");
        String fullName = entry.fullName();
        if (builtins.containsKey(fullName)) {
            throw new DuplicateTypeException("内存类型目录中已存在同名内置类型: " + fullName);
        }
        NavigableMap<Integer, CatalogEntry.FinalizedEntry> versions =
                finalizedByType.computeIfAbsent(fullName, k -> new TreeMap<>());
        if (versions.containsKey(entry.version())) {
            throw new DuplicateTypeException(
                    "内存类型目录中已存在相同版本的已定稿类型: " + fullName + "@" + entry.version()
            );
        }
        versions.put(entry.version(), entry);
        finalizedEntries.add(entry);
    }

    private void requireBuiltinOrDraftAbsent(String fullName) {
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
        if (fullName == null || version < 1) {
            return Optional.empty();
        }
        NavigableMap<Integer, CatalogEntry.FinalizedEntry> versions = finalizedByType.get(fullName);
        if (versions == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(versions.get(version));
    }

    @Override
    public Optional<CatalogEntry.FinalizedEntry> findLatestFinalized(String fullName) {
        if (fullName == null) {
            return Optional.empty();
        }
        NavigableMap<Integer, CatalogEntry.FinalizedEntry> versions = finalizedByType.get(fullName);
        if (versions == null || versions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(versions.lastEntry().getValue());
    }

    @Override
    public List<CatalogEntry.FinalizedEntry> listFinalizedEntries() {
        return Collections.unmodifiableList(finalizedEntries);
    }
}
