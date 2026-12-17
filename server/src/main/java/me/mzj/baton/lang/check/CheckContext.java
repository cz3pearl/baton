package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.TypeCatalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 单次静态检查会话上下文：内置类型分类表、草稿身份跟踪、统一的类型名解析（V3）与报错收集。
 */
final class CheckContext {

    static final Set<String> BUILTIN_VALUE_TYPES = Set.of(
            "def/core/text",
            "def/core/number",
            "def/core/time_point",
            "def/core/time_span",
            "def/core/relative_time",
            "def/core/boolean"
    );

    static final String TYPE_REF_BUILTIN = "def/core/type_ref";

    static final Set<String> DEF_DATA_TYPES = Set.of(
            "def/core/value_type_def",
            "def/core/composite_type_def"
    );

    static final Set<String> COMPONENT_TYPES = Set.of(
            "def/core/field",
            "def/core/list_spec",
            "def/core/param",
            "def/core/argument",
            "def/core/check"
    );

    static final Set<String> ORDERED_VALUE_TYPES = Set.of(
            "def/core/number",
            "def/core/time_point",
            "def/core/relative_time"
    );

    private final TypeCatalog catalog;
    private final String designName;
    private final boolean finalizedMode;
    private final Map<String, CompositeTypeDef> packageDraftsByName = new LinkedHashMap<>();
    private final IdentityHashMap<CompositeTypeDef, Boolean> draftIdentities = new IdentityHashMap<>();
    private final List<CheckError> errors = new ArrayList<>();

    CheckContext(TypeCatalog catalog, String designName, List<CompositeTypeDef> packageDrafts) {
        this(catalog, designName, packageDrafts, false);
    }

    CheckContext(TypeCatalog catalog, String designName, List<CompositeTypeDef> packageDrafts, boolean finalizedMode) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.designName = designName;
        this.finalizedMode = finalizedMode;
        if (!finalizedMode) {
            for (CompositeTypeDef draft : packageDrafts) {
                draftIdentities.put(draft, Boolean.TRUE);
                if (draft.identifier() != null) {
                    packageDraftsByName.put(draft.identifier().format(), draft);
                }
            }
        }
    }

    TypeCatalog catalog() {
        return catalog;
    }

    String designName() {
        return designName;
    }

    boolean isFinalizedMode() {
        return finalizedMode;
    }

    boolean isDraftInstance(CompositeTypeDef def) {
        if (finalizedMode) {
            return false;
        }
        if (draftIdentities.containsKey(def)) {
            return true;
        }
        if (designName != null && def.identifier() instanceof StaticTypeRef s && s.version() == null) {
            return catalog.findDraft(s.name(), designName)
                    .map(d -> d.definition() == def)
                    .orElse(false);
        }
        return false;
    }

    boolean isBuiltinComposite(CompositeTypeDef def) {
        return def.identifier() instanceof BuiltinTypeRef;
    }

    static boolean isParamForbiddenBuiltin(String fullName) {
        return TYPE_REF_BUILTIN.equals(fullName)
                || COMPONENT_TYPES.contains(fullName)
                || DEF_DATA_TYPES.contains(fullName);
    }

    static boolean isFieldForbiddenBuiltin(String fullName) {
        return TYPE_REF_BUILTIN.equals(fullName) || COMPONENT_TYPES.contains(fullName);
    }

    static boolean isDefDataType(String fullName) {
        return DEF_DATA_TYPES.contains(fullName);
    }

    static boolean isBuiltinValueOrTypeRef(String fullName) {
        return BUILTIN_VALUE_TYPES.contains(fullName) || TYPE_REF_BUILTIN.equals(fullName);
    }

    /**
     * 解析非动态类型引用（内置类型或静态类型）。
     * 无法解析或草稿引用了非最新定稿版本 / 本设计已有草稿却写了版本号时，统一返回 {@link ResolvedType.Indeterminate#INSTANCE}。
     */
    ResolvedType resolveTypeRef(TypeRef ref, boolean fromDraft) {
        boolean effectiveFromDraft = !finalizedMode && fromDraft;
        if (ref instanceof BuiltinTypeRef b) {
            Optional<CatalogEntry.BuiltinEntry> found = catalog.findBuiltin(b);
            if (found.isEmpty()) {
                return ResolvedType.Indeterminate.INSTANCE;
            }
            String name = b.name();
            if (BUILTIN_VALUE_TYPES.contains(name)) {
                return new ResolvedType.BuiltinValue(b);
            }
            if (TYPE_REF_BUILTIN.equals(name)) {
                return ResolvedType.TypeMeta.INSTANCE;
            }
            CatalogEntry.BuiltinComposite bc = (CatalogEntry.BuiltinComposite) found.get();
            if (DEF_DATA_TYPES.contains(name)) {
                return new ResolvedType.DefDataComposite(b, bc.definition());
            }
            return new ResolvedType.StaticComposite(
                    new ResolvedType.TypeKey("builtin", name, null),
                    bc.definition(),
                    false
            );
        }

        if (ref instanceof StaticTypeRef s) {
            String fullName = s.name();
            if (s.version() != null) {
                int ver = s.version();
                if (effectiveFromDraft) {
                    if (hasDraftInCurrentDesign(fullName)) {
                        return ResolvedType.Indeterminate.INSTANCE;
                    }
                    Optional<CatalogEntry.FinalizedEntry> latest = catalog.findLatestFinalized(fullName);
                    if (latest.isEmpty() || latest.get().version() != ver) {
                        return ResolvedType.Indeterminate.INSTANCE;
                    }
                    return new ResolvedType.StaticComposite(
                            new ResolvedType.TypeKey("final", fullName, ver),
                            latest.get().definition(),
                            false
                    );
                }
                return catalog.findFinalized(fullName, ver)
                        .<ResolvedType>map(fin -> new ResolvedType.StaticComposite(
                                new ResolvedType.TypeKey("final", fullName, ver),
                                fin.definition(),
                                false
                        ))
                        .orElse(ResolvedType.Indeterminate.INSTANCE);
            }

            if (!effectiveFromDraft) {
                return ResolvedType.Indeterminate.INSTANCE;
            }
            Optional<CompositeTypeDef> draft = findDraftInCurrentDesign(fullName);
            if (draft.isEmpty()) {
                return ResolvedType.Indeterminate.INSTANCE;
            }
            return new ResolvedType.StaticComposite(
                    new ResolvedType.TypeKey("draft", fullName, null),
                    draft.get(),
                    true
            );
        }

        return ResolvedType.Indeterminate.INSTANCE;
    }

    boolean hasDraftInCurrentDesign(String fullName) {
        return findDraftInCurrentDesign(fullName).isPresent();
    }

    Optional<CompositeTypeDef> findDraftInCurrentDesign(String fullName) {
        CompositeTypeDef local = packageDraftsByName.get(fullName);
        if (local != null) {
            return Optional.of(local);
        }
        if (designName != null) {
            return catalog.findDraft(fullName, designName).map(CatalogEntry.DraftEntry::definition);
        }
        return Optional.empty();
    }

    static String joinPath(String prefix, String sub) {
        if (prefix == null || prefix.isEmpty()) {
            return sub == null ? "" : sub;
        }
        if (sub == null || sub.isEmpty()) {
            return prefix;
        }
        return prefix + "." + sub;
    }

    void report(String rule, DefTargetType targetType, DefMember member, String sourcePath) {
        errors.add(new CheckError(rule, new DefPosition(targetType, member), sourcePath));
    }

    CheckResult buildSortedResult() {
        List<CheckError> sorted = new ArrayList<>(errors);
        sorted.sort(Comparator.comparing(CheckError::rule).thenComparing(CheckError::atText));
        return new CheckResult(sorted);
    }
}
