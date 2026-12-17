package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryKeys.DbTypeRef;
import me.mzj.baton.lang.db.TypeLibraryKeys.DesignKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldArgKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldCheckKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.LiteralOwner;
import me.mzj.baton.lang.db.TypeLibraryKeys.ParamKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeCheckKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeDefKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeVersionKey;
import me.mzj.baton.lang.db.TypeLibraryRows.DeferredFieldRefUpdate;
import me.mzj.baton.lang.db.TypeLibraryRows.DesignRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldArgRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldCheckRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldRow;
import me.mzj.baton.lang.db.TypeLibraryRows.LiteralRefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.db.TypeLibraryRows.ParamRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeCheckRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeDefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeVersionRow;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionCauseRow;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionChildrenRows;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.DesignInfo;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * “领域定义模型 → 类型库 10 张表行记录”的唯一可复用映射层（只依赖语言内核 {@code lang.lex}、{@code lang.syntax}、{@code lang.model}，不依赖 Spring 或 JDBC）。
 * <ul>
 *   <li>计划 2.1：{@link BuiltinSeedSqlGenerator} 将 {@link #mapBuiltinPackage(TypePackage)} 生成的批次渲染为种子迁移 SQL；</li>
 *   <li>计划 2.2：数据库存取层直接消费同一映射层产出的 {@link MappedRowBatch} 用 JDBC 参数绑定落库。</li>
 * </ul>
 */
public final class TypeLibraryRowMapper {

    private TypeLibraryRowMapper() {
    }

    /**
     * 将内置包（{@code package = "内置"}）映射为固定顺序的表行批次。
     * 先收集全部值类型与复合类型的 {@code type_def} 与 {@code type_version}（{@code package_seq} 连续递增），
     * 再按复合类型顺序收集各自的下属表行。
     */
    public static MappedRowBatch mapBuiltinPackage(TypePackage pkg) {
        Objects.requireNonNull(pkg, "pkg");
        if (pkg.packageKind() != PackageKind.BUILTIN) {
            throw new IllegalArgumentException("mapBuiltinPackage 仅接受内置包，实际为: " + pkg.packageKind());
        }
        String langVer = pkg.languageVersion().format();
        List<TypeDefRow> typeDefs = new ArrayList<>();
        List<TypeVersionRow> typeVersions = new ArrayList<>();
        List<VersionChildrenRows> childrenByVersion = new ArrayList<>();

        int seq = 0;
        for (ValueTypeEntry vt : pkg.valueTypes()) {
            seq++;
            String fullName = vt.identifier().name();
            TypeDefKey defKey = new TypeDefKey(fullName);
            typeDefs.add(new TypeDefRow(fullName, DbCodes.KIND_BUILTIN));
            typeVersions.add(new TypeVersionRow(
                    defKey,
                    DbCodes.STATUS_BUILTIN,
                    null,
                    1,
                    DbCodes.CATEGORY_VALUE,
                    null,
                    seq,
                    vt.name(),
                    vt.description(),
                    null,
                    langVer,
                    null,
                    null,
                    0,
                    false
            ));
        }

        for (CompositeTypeDef ct : pkg.types()) {
            seq++;
            String fullName = ct.identifier().format();
            TypeDefKey defKey = new TypeDefKey(fullName);
            typeDefs.add(new TypeDefRow(fullName, DbCodes.KIND_BUILTIN));
            TypeVersionRow vRow = new TypeVersionRow(
                    defKey,
                    DbCodes.STATUS_BUILTIN,
                    null,
                    1,
                    DbCodes.CATEGORY_COMPOSITE,
                    null,
                    seq,
                    ct.name(),
                    ct.description(),
                    ct.sentence(),
                    langVer,
                    null,
                    null,
                    0,
                    false
            );
            typeVersions.add(vRow);
            childrenByVersion.add(mapCompositeChildren(vRow.key(), defKey, ct, ignored -> {}));
        }

        return new MappedRowBatch(
                List.of(),
                typeDefs,
                typeVersions,
                List.of(),
                childrenByVersion
        );
    }

    /**
     * 将设计包（{@code package = "设计"}）映射为表行批次（供 2.2 存储层与单元测试复用）。
     * {@code knownTypeDefNames} 为库中已存在的 {@code type_def.full_name} 集合；本设计中尚未登记的类型以及草稿中不带版本引用的未登记静态类型，
     * 会按出现顺序自动在 {@link MappedRowBatch#typeDefs()} 中补齐 {@code STATIC} 行。
     */
    public static MappedRowBatch mapDesignPackage(TypePackage pkg, Set<String> knownTypeDefNames) {
        Objects.requireNonNull(pkg, "pkg");
        if (pkg.packageKind() != PackageKind.DESIGN) {
            throw new IllegalArgumentException("mapDesignPackage 仅接受设计包，实际为: " + pkg.packageKind());
        }
        DesignInfo d = pkg.design();
        DesignKey designKey = new DesignKey(d.name());
        DesignRow designRow = new DesignRow(d.name(), d.description(), DbCodes.DESIGN_OPEN, false);

        Set<String> registeredDefs = new HashSet<>(knownTypeDefNames == null ? Set.of() : knownTypeDefNames);
        Set<String> newStaticDefsOrdered = new LinkedHashSet<>();
        Consumer<String> ensureStaticTypeDef = fullName -> {
            if (registeredDefs.add(fullName)) {
                newStaticDefsOrdered.add(fullName);
            }
        };

        String langVer = pkg.languageVersion().format();
        List<TypeVersionRow> typeVersions = new ArrayList<>();
        for (int i = 0; i < pkg.types().size(); i++) {
            CompositeTypeDef ct = pkg.types().get(i);
            String fullName = ct.identifier().format();
            ensureStaticTypeDef.accept(fullName);
            TypeDefKey defKey = new TypeDefKey(fullName);
            typeVersions.add(new TypeVersionRow(
                    defKey,
                    DbCodes.STATUS_DRAFT,
                    null,
                    1,
                    DbCodes.CATEGORY_COMPOSITE,
                    designKey,
                    i + 1,
                    ct.name(),
                    ct.description(),
                    ct.sentence(),
                    langVer,
                    null,
                    null,
                    0,
                    false
            ));
        }

        List<VersionChildrenRows> childrenByVersion = new ArrayList<>();
        for (int i = 0; i < pkg.types().size(); i++) {
            CompositeTypeDef ct = pkg.types().get(i);
            TypeVersionRow vRow = typeVersions.get(i);
            childrenByVersion.add(mapCompositeChildren(vRow.key(), vRow.type(), ct, ensureStaticTypeDef));
        }

        List<TypeDefRow> typeDefs = new ArrayList<>(newStaticDefsOrdered.size());
        for (String fullName : newStaticDefsOrdered) {
            typeDefs.add(new TypeDefRow(fullName, DbCodes.KIND_STATIC));
        }

        return new MappedRowBatch(
                List.of(designRow),
                typeDefs,
                typeVersions,
                List.of(),
                childrenByVersion
        );
    }

    /**
     * 将设计内的一份草稿映射为表行批次（2.3：新建草稿，以及预置状态中的草稿；级联草稿另带原因版本）。
     * 版本行 {@code package_seq} 由调用方给定；{@code cascadeCauses} 非空时版本行升级原因记 {@code CASCADE}，
     * 并按给定顺序记原因行（原因版本必须已在库中作为已定稿版本存在）。
     * 草稿登记的 {@code type_def}（本类型自己，以及不带版本引用的未登记静态类型）按出现顺序补齐。
     */
    public static MappedRowBatch mapDraft(
            String designName,
            int packageSeq,
            CompositeTypeDef ct,
            String languageVersion,
            List<StaticTypeRef> cascadeCauses,
            Set<String> knownTypeDefNames
    ) {
        Objects.requireNonNull(designName, "designName");
        Objects.requireNonNull(ct, "ct");
        Objects.requireNonNull(languageVersion, "languageVersion");
        if (ct.identifier() == null) {
            throw new IllegalArgumentException("草稿条目必须带有 identifier");
        }
        Set<String> registeredDefs = new HashSet<>(knownTypeDefNames == null ? Set.of() : knownTypeDefNames);
        Set<String> newStaticDefsOrdered = new LinkedHashSet<>();
        Consumer<String> ensureStaticTypeDef = fullName -> {
            if (registeredDefs.add(fullName)) {
                newStaticDefsOrdered.add(fullName);
            }
        };

        String fullName = ct.identifier().format();
        ensureStaticTypeDef.accept(fullName);
        TypeDefKey defKey = new TypeDefKey(fullName);
        boolean cascade = cascadeCauses != null && !cascadeCauses.isEmpty();
        TypeVersionRow vRow = new TypeVersionRow(
                defKey,
                DbCodes.STATUS_DRAFT,
                null,
                1,
                DbCodes.CATEGORY_COMPOSITE,
                new DesignKey(designName),
                packageSeq,
                ct.name(),
                ct.description(),
                ct.sentence(),
                languageVersion,
                null,
                cascade ? DbCodes.UPGRADE_CASCADE : null,
                0,
                false
        );

        List<VersionCauseRow> causes = new ArrayList<>();
        if (cascade) {
            int seq = 0;
            for (StaticTypeRef cause : cascadeCauses) {
                seq++;
                causes.add(new VersionCauseRow(
                        vRow.key(),
                        seq,
                        TypeVersionKey.finalized(cause.name(), cause.version())
                ));
            }
        }

        VersionChildrenRows children = mapCompositeChildren(vRow.key(), defKey, ct, ensureStaticTypeDef);
        return new MappedRowBatch(
                List.of(),
                toStaticTypeDefRows(newStaticDefsOrdered),
                List.of(vRow),
                causes,
                List.of(children)
        );
    }

    /**
     * 只映射一份已存在草稿的下属行（保存草稿时重写下属表用；版本行本身已存在，不再映射）。
     */
    public static MappedRowBatch mapDraftBody(CompositeTypeDef ct, Set<String> knownTypeDefNames) {
        Objects.requireNonNull(ct, "ct");
        if (ct.identifier() == null) {
            throw new IllegalArgumentException("草稿条目必须带有 identifier");
        }
        Set<String> registeredDefs = new HashSet<>(knownTypeDefNames == null ? Set.of() : knownTypeDefNames);
        Set<String> newStaticDefsOrdered = new LinkedHashSet<>();
        Consumer<String> ensureStaticTypeDef = fullName -> {
            if (registeredDefs.add(fullName)) {
                newStaticDefsOrdered.add(fullName);
            }
        };
        String fullName = ct.identifier().format();
        TypeDefKey defKey = new TypeDefKey(fullName);
        VersionChildrenRows children = mapCompositeChildren(
                TypeVersionKey.draft(fullName), defKey, ct, ensureStaticTypeDef);
        return new MappedRowBatch(
                List.of(),
                toStaticTypeDefRows(newStaticDefsOrdered),
                List.of(),
                List.of(),
                List.of(children)
        );
    }

    private static List<TypeDefRow> toStaticTypeDefRows(Set<String> fullNames) {
        List<TypeDefRow> rows = new ArrayList<>(fullNames.size());
        for (String name : fullNames) {
            rows.add(new TypeDefRow(name, DbCodes.KIND_STATIC));
        }
        return rows;
    }

    /**
     * 将单条已定稿版本条目映射为表行批次（供 2.2 存储层与单元测试复用）。
     */
    public static MappedRowBatch mapFinalizedEntry(
            FinalizedEntrySpec spec,
            String languageVersion,
            Set<String> knownTypeDefNames
    ) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(languageVersion, "languageVersion");
        CatalogEntry.FinalizedEntry entry = spec.entry();
        CompositeTypeDef ct = entry.definition();
        String fullName = entry.fullName();
        TypeDefKey defKey = new TypeDefKey(fullName);

        List<TypeDefRow> typeDefs = new ArrayList<>();
        if (knownTypeDefNames == null || !knownTypeDefNames.contains(fullName)) {
            typeDefs.add(new TypeDefRow(fullName, DbCodes.KIND_STATIC));
        }

        String reasonCode = DbCodes.toUpgradeReasonCode(spec.upgradeReason());
        TypeVersionRow vRow = new TypeVersionRow(
                defKey,
                DbCodes.STATUS_FINAL,
                entry.version(),
                null,
                DbCodes.CATEGORY_COMPOSITE,
                null,
                null,
                ct.name(),
                ct.description(),
                ct.sentence(),
                languageVersion,
                null,
                reasonCode,
                entry.deprecated() ? 1 : 0,
                true
        );

        TypeVersionKey vKey = vRow.key();
        List<VersionCauseRow> causes = new ArrayList<>();
        if (DbCodes.UPGRADE_CASCADE.equals(reasonCode)) {
            int cSeq = 0;
            for (StaticTypeRef causeRef : spec.causes()) {
                cSeq++;
                causes.add(new VersionCauseRow(
                        vKey,
                        cSeq,
                        TypeVersionKey.finalized(causeRef.name(), causeRef.version())
                ));
            }
        }

        VersionChildrenRows children = mapCompositeChildren(vKey, defKey, ct, unversioned -> {
            throw new IllegalArgumentException("已定稿版本中不允许出现不带版本的静态类型引用: " + unversioned);
        });

        return new MappedRowBatch(
                List.of(),
                typeDefs,
                List.of(vRow),
                causes,
                List.of(children)
        );
    }

    /**
     * 将 {@code state.corrupted_finalized} 中的模拟版本损坏定稿条目映射为 {@code status = 'FINAL'} 版本批次（仅供状态预置器使用）：
     * <ul>
     *   <li>本类型及 {@code params[*].type}、{@code fields[*].type} 中尚未登记的不带版本静态类型按出现顺序补齐 {@code STATIC} {@code TypeDefRow}，
     *       并存为 {@code type_ref_kind = 'DRAFT'}；</li>
     *   <li>表达式校验中的类型字面量仅在 {@code resolvableVersionLiteralFilter.test(lit)} 为真时生成 {@code ref_kind = 'VERSION'} 的
     *       {@code LiteralRefRow}，不可解析字面量跳过 {@code type_literal_ref} 行而完整保留校验 {@code content} 原文。</li>
     * </ul>
     */
    public static MappedRowBatch mapCorruptedFinalizedEntry(
            FinalizedEntrySpec spec,
            String languageVersion,
            Set<String> knownTypeDefNames,
            Predicate<TypeRef> resolvableVersionLiteralFilter
    ) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(languageVersion, "languageVersion");
        Objects.requireNonNull(resolvableVersionLiteralFilter, "resolvableVersionLiteralFilter");

        Set<String> registeredDefs = new HashSet<>(knownTypeDefNames == null ? Set.of() : knownTypeDefNames);
        Set<String> newStaticDefsOrdered = new LinkedHashSet<>();
        Consumer<String> ensureStaticTypeDef = fullName -> {
            if (registeredDefs.add(fullName)) {
                newStaticDefsOrdered.add(fullName);
            }
        };

        CatalogEntry.FinalizedEntry entry = spec.entry();
        CompositeTypeDef ct = entry.definition();
        String fullName = entry.fullName();
        ensureStaticTypeDef.accept(fullName);
        TypeDefKey defKey = new TypeDefKey(fullName);

        String reasonCode = DbCodes.toUpgradeReasonCode(spec.upgradeReason());
        TypeVersionRow vRow = new TypeVersionRow(
                defKey,
                DbCodes.STATUS_FINAL,
                entry.version(),
                null,
                DbCodes.CATEGORY_COMPOSITE,
                null,
                null,
                ct.name(),
                ct.description(),
                ct.sentence(),
                languageVersion,
                null,
                reasonCode,
                entry.deprecated() ? 1 : 0,
                true
        );

        TypeVersionKey vKey = vRow.key();
        List<VersionCauseRow> causes = new ArrayList<>();
        if (DbCodes.UPGRADE_CASCADE.equals(reasonCode)) {
            int cSeq = 0;
            for (StaticTypeRef causeRef : spec.causes()) {
                cSeq++;
                causes.add(new VersionCauseRow(
                        vKey,
                        cSeq,
                        TypeVersionKey.finalized(causeRef.name(), causeRef.version())
                ));
            }
        }

        VersionChildrenRows children = mapCompositeChildren(
                vKey,
                defKey,
                ct,
                ensureStaticTypeDef,
                resolvableVersionLiteralFilter
        );

        return new MappedRowBatch(
                List.of(),
                toStaticTypeDefRows(newStaticDefsOrdered),
                List.of(vRow),
                causes,
                List.of(children)
        );
    }

    /**
     * 映射单个复合类型版本（内置复合类型、草稿或已定稿版本）的参数、字段（含向前/自引用的两阶段合法占位与回填）、传参、字段校验、类型校验及类型字面量。
     */
    public static VersionChildrenRows mapCompositeChildren(
            TypeVersionKey versionKey,
            TypeDefKey owningTypeDefKey,
            CompositeTypeDef ct,
            Consumer<String> unversionedStaticRecorder
    ) {
        return mapCompositeChildren(versionKey, owningTypeDefKey, ct, unversionedStaticRecorder, lit -> true);
    }

    /**
     * 映射单个复合类型版本的下属行，允许按 {@code expressionLiteralFilter} 过滤表达式校验中需写入 {@code type_literal_ref} 的类型字面量。
     */
    public static VersionChildrenRows mapCompositeChildren(
            TypeVersionKey versionKey,
            TypeDefKey owningTypeDefKey,
            CompositeTypeDef ct,
            Consumer<String> unversionedStaticRecorder,
            Predicate<TypeRef> expressionLiteralFilter
    ) {
        Objects.requireNonNull(versionKey, "versionKey");
        Objects.requireNonNull(owningTypeDefKey, "owningTypeDefKey");
        Objects.requireNonNull(ct, "ct");
        Objects.requireNonNull(unversionedStaticRecorder, "unversionedStaticRecorder");
        Objects.requireNonNull(expressionLiteralFilter, "expressionLiteralFilter");

        List<ParamRow> params = new ArrayList<>(ct.params().size());
        Set<String> allParamIds = new HashSet<>();
        for (int i = 0; i < ct.params().size(); i++) {
            ParamDef p = ct.params().get(i);
            String pid = p.identifier().value();
            allParamIds.add(pid);
            DbTypeRef dbRef = mapTypeRef(p.type(), unversionedStaticRecorder);
            params.add(new ParamRow(
                    versionKey,
                    i + 1,
                    pid,
                    p.name(),
                    DbCodes.toQuantityCode(p.quantity()),
                    dbRef
            ));
        }

        Set<String> allFieldIds = new HashSet<>();
        for (FieldDef f : ct.fields()) {
            allFieldIds.add(f.identifier().value());
        }

        List<FieldRow> fields = new ArrayList<>(ct.fields().size());
        List<DeferredFieldRefUpdate> deferredUpdates = new ArrayList<>();
        List<FieldArgRow> fieldArgs = new ArrayList<>();
        List<FieldCheckRow> fieldChecks = new ArrayList<>();
        List<LiteralRefRow> literalRefs = new ArrayList<>();

        Set<String> insertedFieldIds = new HashSet<>();
        for (int i = 0; i < ct.fields().size(); i++) {
            FieldDef f = ct.fields().get(i);
            String fid = f.identifier().value();
            FieldKey fieldKey = new FieldKey(versionKey, fid);
            String qtyCode = DbCodes.toQuantityCode(f.quantity());
            ListSpec ls = f.listSpec();
            Integer minItems = ls == null ? null : ls.minItems();
            Integer maxItems = ls == null ? null : ls.maxItems();

            if (f.refTarget() != null) {
                RefTarget rt = f.refTarget();
                String targetIdent = rt.identifier().value();
                if (rt.param()) {
                    if (!allParamIds.contains(targetIdent)) {
                        throw new IllegalArgumentException("字段 " + fid + " 引用的参数不存在: $" + targetIdent);
                    }
                    fields.add(new FieldRow(
                            versionKey,
                            i + 1,
                            fid,
                            f.name(),
                            qtyCode,
                            minItems,
                            maxItems,
                            DbCodes.VALUE_MODE_REF,
                            null,
                            null,
                            new ParamKey(versionKey, targetIdent),
                            f.description()
                    ));
                } else {
                    if (!allFieldIds.contains(targetIdent)) {
                        throw new IllegalArgumentException("字段 " + fid + " 引用的目标字段不存在: " + targetIdent);
                    }
                    FieldKey targetFieldKey = new FieldKey(versionKey, targetIdent);
                    if (insertedFieldIds.contains(targetIdent)) {
                        fields.add(new FieldRow(
                                versionKey,
                                i + 1,
                                fid,
                                f.name(),
                                qtyCode,
                                minItems,
                                maxItems,
                                DbCodes.VALUE_MODE_REF,
                                null,
                                targetFieldKey,
                                null,
                                f.description()
                        ));
                    } else {
                        // 目标字段排在后面或指向自己：第一遍按 value_mode='TYPE' + DRAFT 指向所属 type_def 合法落表，
                        // 插入时刻即满足 chk_type_field_value_mode 与外键约束；全部字段落表后由 DeferredFieldRefUpdate 改为 REF
                        fields.add(new FieldRow(
                                versionKey,
                                i + 1,
                                fid,
                                f.name(),
                                qtyCode,
                                minItems,
                                maxItems,
                                DbCodes.VALUE_MODE_TYPE,
                                DbTypeRef.draft(owningTypeDefKey),
                                null,
                                null,
                                f.description()
                        ));
                        deferredUpdates.add(new DeferredFieldRefUpdate(fieldKey, targetFieldKey));
                    }
                }
            } else {
                DbTypeRef dbRef = mapTypeRef(f.type(), unversionedStaticRecorder);
                fields.add(new FieldRow(
                        versionKey,
                        i + 1,
                        fid,
                        f.name(),
                        qtyCode,
                        minItems,
                        maxItems,
                        DbCodes.VALUE_MODE_TYPE,
                        dbRef,
                        null,
                        null,
                        f.description()
                ));
            }
            insertedFieldIds.add(fid);

            for (int j = 0; j < f.arguments().size(); j++) {
                ArgumentDef arg = f.arguments().get(j);
                String paramIdent = arg.param().value();
                fieldArgs.add(new FieldArgRow(fieldKey, j + 1, paramIdent, arg.value()));
                LiteralOwner owner = new LiteralOwner.OfFieldArg(new FieldArgKey(fieldKey, paramIdent));
                collectValueTypeLiterals(arg.value(), owner, unversionedStaticRecorder, literalRefs);
            }

            for (int j = 0; j < f.fieldChecks().size(); j++) {
                CheckDef fc = f.fieldChecks().get(j);
                fieldChecks.add(new FieldCheckRow(
                        fieldKey,
                        j + 1,
                        DbCodes.toScopeCode(fc.scope()),
                        DbCodes.toFormCode(fc.form()),
                        fc.content()
                ));
                if (fc.form() == CheckForm.EXPRESSION) {
                    LiteralOwner owner = new LiteralOwner.OfFieldCheck(new FieldCheckKey(fieldKey, j + 1));
                    collectExpressionTypeLiterals(
                            fc.content(),
                            owner,
                            unversionedStaticRecorder,
                            expressionLiteralFilter,
                            literalRefs
                    );
                }
            }
        }

        List<TypeCheckRow> typeChecks = new ArrayList<>(ct.typeChecks().size());
        for (int j = 0; j < ct.typeChecks().size(); j++) {
            CheckDef tc = ct.typeChecks().get(j);
            typeChecks.add(new TypeCheckRow(
                    versionKey,
                    j + 1,
                    DbCodes.toFormCode(tc.form()),
                    tc.content()
            ));
            if (tc.form() == CheckForm.EXPRESSION) {
                LiteralOwner owner = new LiteralOwner.OfTypeCheck(new TypeCheckKey(versionKey, j + 1));
                collectExpressionTypeLiterals(
                        tc.content(),
                        owner,
                        unversionedStaticRecorder,
                        expressionLiteralFilter,
                        literalRefs
                );
            }
        }

        return new VersionChildrenRows(
                versionKey,
                params,
                fields,
                deferredUpdates,
                fieldArgs,
                fieldChecks,
                typeChecks,
                literalRefs
        );
    }

    public static DbTypeRef mapTypeRef(TypeRef ref, Consumer<String> unversionedStaticRecorder) {
        Objects.requireNonNull(ref, "ref");
        return switch (ref) {
            case BuiltinTypeRef b -> DbTypeRef.version(TypeVersionKey.builtin(b.name()));
            case StaticTypeRef s -> {
                if (s.version() != null) {
                    yield DbTypeRef.version(TypeVersionKey.finalized(s.name(), s.version()));
                }
                unversionedStaticRecorder.accept(s.name());
                yield DbTypeRef.draft(new TypeDefKey(s.name()));
            }
            case DynamicFieldTypeRef d -> DbTypeRef.dynamicPath(String.join(".", d.path()));
        };
    }

    /**
     * 按表达式句法树提取全部类型字面量（文本字面量引号内的内容属于 {@code LiteralNode}，不会被当作类型字面量；
     * 自然语言与内置校验代码名不调用此方法；句法不合法的原文跳过提取，与参考实现一致）。
     */
    public static List<TypeRef> extractExpressionTypeLiterals(String expressionText) {
        ExprNode expr;
        try {
            expr = ExpressionParser.parse(expressionText);
        } catch (SyntaxException ex) {
            return List.of();
        }
        List<TypeRef> out = new ArrayList<>();
        walkExprForTypeLiterals(expr, out);
        return out;
    }

    /**
     * 按值句法树提取传参值中的类型字面量（句法不合法的原文跳过提取）。
     */
    public static List<TypeRef> extractArgValueTypeLiterals(String argValueText) {
        ValueNode val;
        try {
            val = ValueParser.parseArgValue(argValueText);
        } catch (SyntaxException ex) {
            return List.of();
        }
        if (val instanceof ValueNode.TypeValue tv) {
            return List.of(tv.type());
        }
        return List.of();
    }

    private static void collectExpressionTypeLiterals(
            String exprText,
            LiteralOwner owner,
            Consumer<String> unversionedStaticRecorder,
            Predicate<TypeRef> expressionLiteralFilter,
            List<LiteralRefRow> sink
    ) {
        for (TypeRef ref : extractExpressionTypeLiterals(exprText)) {
            if (expressionLiteralFilter.test(ref)) {
                sink.add(new LiteralRefRow(owner, ref.format(), mapTypeRef(ref, unversionedStaticRecorder)));
            }
        }
    }

    private static void collectValueTypeLiterals(
            String valueText,
            LiteralOwner owner,
            Consumer<String> unversionedStaticRecorder,
            List<LiteralRefRow> sink
    ) {
        for (TypeRef ref : extractArgValueTypeLiterals(valueText)) {
            sink.add(new LiteralRefRow(owner, ref.format(), mapTypeRef(ref, unversionedStaticRecorder)));
        }
    }

    private static void walkExprForTypeLiterals(ExprNode node, List<TypeRef> out) {
        switch (node) {
            case ExprNode.BinaryCondition bc -> {
                if (bc.left() instanceof ValueNode.TypeValue tvLeft) {
                    out.add(tvLeft.type());
                }
                if (bc.right() instanceof ValueNode.TypeValue tvRight) {
                    out.add(tvRight.type());
                }
            }
            case ExprNode.EmptyCondition ignored -> {
            }
            case ExprNode.NotExpr ne -> walkExprForTypeLiterals(ne.operand(), out);
            case ExprNode.GroupExpr ge -> walkExprForTypeLiterals(ge.inner(), out);
            case ExprNode.AndExpr ae -> {
                for (ExprNode item : ae.operands()) {
                    walkExprForTypeLiterals(item, out);
                }
            }
            case ExprNode.OrExpr oe -> {
                for (ExprNode item : oe.operands()) {
                    walkExprForTypeLiterals(item, out);
                }
            }
        }
    }
}
