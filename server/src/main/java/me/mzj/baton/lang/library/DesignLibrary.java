package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.check.CheckResult;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.check.TypeDependencies;
import me.mzj.baton.lang.check.TypeDependencies.TypeUsage;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.DraftTableOps.DesignRecord;
import me.mzj.baton.lang.db.DraftTableOps.DraftRecord;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.VersionTableOps;
import me.mzj.baton.lang.db.VersionTableOps.CascadeDraftReadBack;
import me.mzj.baton.lang.db.VersionTableOps.DraftFinalizeRow;
import me.mzj.baton.lang.db.VersionTableOps.LockedTarget;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.ExportResult.ReferencedTypeVersion;
import me.mzj.baton.lang.library.ImportPreviewResult.ImportedTypeChange;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.DesignInfo;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.RawJsonValues;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import me.mzj.baton.lang.model.TypePackageReader.RawObject;
import me.mzj.baton.lang.model.TypePackageWriter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 类型库设计与版本操作（计划 2.3、2.4、2.5）：
 * 新建设计、放弃设计、新建草稿、保存草稿、删除草稿、定稿（含一律级联升级）、预演、标为不再推荐、删除版本。
 * <p>
 * 每个 {@code DataSource} 版本的写操作是一个事务，全有或全无；预演运行同一份定稿与级联代码，事务末尾无条件回滚；
 * {@code Connection} 版本由调用方掌握事务。本类假定输入已通过格式检查（格式检查在读入输入时完成），依次做：
 * 设计与版本状态（{@link LibraryException}）→ 引用（{@code REFERENCE_UNRESOLVED}）→ 库表约束（{@code STORAGE_CONFLICT}）。
 */
public final class DesignLibrary {

    /** 级联升级产生的设计以此为名称前缀，普通设计不能占用（规范二、5）。 */
    public static final String RESERVED_DESIGN_PREFIX = "级联：";

    private final DataSource dataSource;

    public DesignLibrary(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    // ==================== DataSource 版本：一个操作一个事务 ====================

    public DesignView createDesign(String name, String description) {
        return JdbcTransactions.write(dataSource, conn -> createDesign(conn, name, description));
    }

    public AbandonResult abandonDesign(String design) {
        return JdbcTransactions.write(dataSource, conn -> abandonDesign(conn, design));
    }

    public DraftView createDraftFromLatest(String design, StaticTypeRef identifier) {
        return JdbcTransactions.write(dataSource, conn -> createDraftFromLatest(conn, design, identifier));
    }

    public DraftView createDraftFromEntry(String design, CompositeTypeDef entry) {
        return JdbcTransactions.write(dataSource, conn -> createDraftFromEntry(conn, design, entry));
    }

    public DraftView saveDraft(String design, CompositeTypeDef entry) {
        return JdbcTransactions.write(dataSource, conn -> saveDraft(conn, design, entry));
    }

    public String deleteDraft(String design, StaticTypeRef identifier) {
        return JdbcTransactions.write(dataSource, conn -> deleteDraft(conn, design, identifier));
    }

    public FinalizeResult finalizeDesign(String design) {
        return JdbcTransactions.write(dataSource, conn -> finalizeDesign(conn, design));
    }

    /**
     * 预演（计划 2.5，规范第七部分）：在事务中运行与 {@link #finalizeDesign(Connection, String)} 同一份代码，
     * 结束时无条件回滚，返回完全相同的结果且不改动类型库状态。
     */
    public FinalizeResult previewDesign(String design) {
        return JdbcTransactions.executeAndRollback(dataSource, conn -> finalizeDesign(conn, design));
    }

    public void deprecate(StaticTypeRef versionedType) {
        JdbcTransactions.write(dataSource, conn -> {
            deprecate(conn, versionedType);
            return null;
        });
    }

    public void deleteVersion(StaticTypeRef versionedType) {
        JdbcTransactions.write(dataSource, conn -> {
            deleteVersion(conn, versionedType);
            return null;
        });
    }

    public ExportResult exportDesign(String design) {
        return JdbcTransactions.read(dataSource, conn -> exportDesign(conn, design));
    }

    /**
     * 导入预览（计划 2.7）：在事务中真实套用设计包并跑定稿级静态检查，末尾无条件回滚，库状态绝不变化。
     */
    public ImportPreviewResult previewImport(TypePackage designPkg) {
        Objects.requireNonNull(designPkg, "designPkg");
        return JdbcTransactions.executeAndRollback(dataSource, conn -> applyAndCheckImport(conn, designPkg));
    }

    /**
     * 导入确认（计划 2.7）：在写事务中运行与 {@link #previewImport(TypePackage)} 同一条路径，
     * 仅当重算结果为通过态且与 {@code expectedPreview} 严格相等时才提交事务，其余情况一律抛 {@code IMPORT_PREVIEW_STALE} 并回滚。
     */
    public ImportPreviewResult.Valid confirmImport(TypePackage designPkg, RawObject expectedPreview) {
        Objects.requireNonNull(designPkg, "designPkg");
        Objects.requireNonNull(expectedPreview, "expectedPreview");
        return JdbcTransactions.write(dataSource, conn -> confirmImport(conn, designPkg, expectedPreview));
    }

    // ==================== Connection 版本：调用方掌握事务 ====================

    public static DesignView createDesign(Connection conn, String name, String description) throws SQLException {
        Objects.requireNonNull(name, "name");
        if (name.startsWith(RESERVED_DESIGN_PREFIX)) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NAME_RESERVED,
                    "设计名称不能以“" + RESERVED_DESIGN_PREFIX + "”开头: " + name);
        }
        if (DraftTableOps.findDesign(conn, name).isPresent()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NAME_EXISTS, "设计名称已存在: " + name);
        }
        return insertOpenDesign(conn, name, description);
    }

    /**
     * 写入进行中设计行；并发撞上 {@code uk_type_design_name} 时按 {@code DESIGN_NAME_EXISTS} 兜底。
     */
    static DesignView insertOpenDesign(Connection conn, String name, String description) throws SQLException {
        try {
            DraftTableOps.insertDesign(conn, name, description, DbCodes.DESIGN_OPEN);
        } catch (SQLException ex) {
            if (DbConstraintClassifier.extractConstraintName(ex)
                    .filter("uk_type_design_name"::equals)
                    .isPresent()) {
                throw new LibraryException(LibraryErrorCode.DESIGN_NAME_EXISTS, "设计名称已存在: " + name);
            }
            throw ex;
        }
        return new DesignView(name, description, DesignView.STATUS_OPEN);
    }

    /**
     * 放弃设计：删除其中全部草稿（连同级联原因行），再把设计置为已放弃。
     *
     * @param design 设计名；{@code null}（输入缺失或不是字符串）按设计不存在处理
     */
    public static AbandonResult abandonDesign(Connection conn, String design) throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        List<String> deleted = new ArrayList<>();
        for (DraftRecord draft : DraftTableOps.listDrafts(conn, record.id())) {
            DraftTableOps.deleteDraft(conn, draft.versionId());
            deleted.add(draft.fullName());
        }
        DraftTableOps.markDesignAbandoned(conn, record.id());
        Collections.sort(deleted);
        return new AbandonResult(record.name(), List.copyOf(deleted));
    }

    /**
     * 以某类型最新已定稿版本为底稿新建草稿。
     */
    public static DraftView createDraftFromLatest(Connection conn, String design, StaticTypeRef identifier)
            throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        String fullName = identifier.name();
        requireNoDraftElsewhere(conn, fullName);
        Optional<CompositeTypeDef> base = DraftTableOps.readLatestFinalizedDefinition(conn, fullName);
        if (base.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.TYPE_NOT_FOUND, "该类型没有任何已定稿版本: " + fullName);
        }
        return insertNewDraft(conn, record, base.get());
    }

    /**
     * 新建一个全新类型的草稿（类型此前没有任何已定稿版本）。
     */
    public static DraftView createDraftFromEntry(Connection conn, String design, CompositeTypeDef entry)
            throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        String fullName = entry.identifier().format();
        requireNoDraftElsewhere(conn, fullName);
        if (DraftTableOps.hasFinalizedVersion(conn, fullName)) {
            throw new LibraryException(LibraryErrorCode.TYPE_ALREADY_EXISTS,
                    "该类型已有已定稿版本，应以最新版本为底稿新建草稿: " + fullName);
        }
        DraftTableOps.checkDraftReferences(conn, entry);
        return insertNewDraft(conn, record, entry);
    }

    public static DraftView saveDraft(Connection conn, String design, CompositeTypeDef entry) throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        String fullName = entry.identifier().format();
        Optional<DraftRecord> draft = DraftTableOps.findDraft(conn, record.id(), fullName);
        if (draft.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DRAFT_NOT_FOUND,
                    "设计“" + record.name() + "”中没有该类型的草稿: " + fullName);
        }
        DraftTableOps.checkDraftReferences(conn, entry);
        DraftTableOps.replaceDraftBody(conn, draft.get().versionId(), entry, languageVersion());
        return new DraftView(record.name(), DraftTableOps.readDraft(conn, draft.get().versionId(), fullName));
    }

    /**
     * 删除草稿，返回被删草稿的类型全名。
     */
    public static String deleteDraft(Connection conn, String design, StaticTypeRef identifier) throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        String fullName = identifier.name();
        Optional<DraftRecord> draft = DraftTableOps.findDraft(conn, record.id(), fullName);
        if (draft.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DRAFT_NOT_FOUND,
                    "设计“" + record.name() + "”中没有该类型的草稿: " + fullName);
        }
        DraftTableOps.deleteDraft(conn, draft.get().versionId());
        return fullName;
    }

    /**
     * 以设计为单位定稿并执行一律级联升级（计划 2.4、2.5）：
     * 检查 → 自下而上拓扑排序 → V2 改写 → 原地更新库表 → 从库读回本设计新版本 → 同一事务内执行级联升级（V4、V5、V7）。
     * 任一份草稿静态检查不通过则整个设计不定稿（{@code finalized = false}，不写库）。
     */
    public static FinalizeResult finalizeDesign(Connection conn, String design) throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        List<DraftFinalizeRow> draftRows = VersionTableOps.listDraftsForFinalize(conn, record.id());
        if (draftRows.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_EMPTY, "设计内没有草稿: " + record.name());
        }

        // 绑定在当前事务连接上、隐藏全部草稿的目录：静态检查、版本号计算、级联范围与级联检查、读回共用同一套查询
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();

        // 1. 静态检查（含 V3、V6 与 S 组规则；别的设计里的草稿因 withoutDrafts 不可见；不因草稿行内历史 language_version 不一致报错）
        TypePackage pkg = DraftTableOps.readDesignPackageAsCurrentVersion(conn, record);
        CheckResult checkResult = StaticChecker.checkDesignPackage(pkg, catalog);
        if (!checkResult.errors().isEmpty()) {
            return FinalizeResult.rejected(checkResult.errors());
        }

        // 2. 按本设计草稿之间不带版本的引用自下而上拓扑排序，并计算新版本号
        Map<String, CompositeTypeDef> draftDefsByName = new LinkedHashMap<>();
        for (CompositeTypeDef def : pkg.types()) {
            draftDefsByName.put(def.identifier().format(), def);
        }
        Map<String, DraftFinalizeRow> draftRowsByName = new LinkedHashMap<>();
        for (DraftFinalizeRow row : draftRows) {
            draftRowsByName.put(row.fullName(), row);
        }

        Map<String, Set<String>> depMap = new HashMap<>();
        for (Map.Entry<String, CompositeTypeDef> e : draftDefsByName.entrySet()) {
            Set<String> deps = new HashSet<>();
            for (TypeUsage usage : TypeDependencies.extractReferencedTypes(e.getValue(), "")) {
                if (usage.typeRef() instanceof StaticTypeRef s
                        && s.version() == null
                        && draftDefsByName.containsKey(s.name())) {
                    deps.add(s.name());
                }
            }
            depMap.put(e.getKey(), deps);
        }
        List<String> order = CascadeScopeCalculator.topoSort(draftDefsByName.keySet(), depMap);

        Map<String, Integer> nextVerMap = new LinkedHashMap<>();
        Map<String, Boolean> baseDeprecatedByName = new HashMap<>();
        for (String ident : order) {
            Optional<CatalogEntry.FinalizedEntry> latest = catalog.findLatestFinalized(ident);
            nextVerMap.put(ident, latest.map(le -> le.version() + 1).orElse(1));
            baseDeprecatedByName.put(ident, latest.map(CatalogEntry.FinalizedEntry::deprecated).orElse(false));
        }

        // 3. V2 内存改写 + 4. 原地更新库表（db-schema.md 二、5）
        Timestamp finalizedAt = Timestamp.from(Instant.now());
        List<LockedTarget> targets = new ArrayList<>(order.size());
        for (String ident : order) {
            DraftFinalizeRow row = draftRowsByName.get(ident);
            int verNo = nextVerMap.get(ident);
            String reasonCode = row.cascadeDraft() ? DbCodes.UPGRADE_CASCADE : DbCodes.UPGRADE_SELF;
            boolean deprecated = row.cascadeDraft() && Boolean.TRUE.equals(baseDeprecatedByName.get(ident));
            VersionTableOps.finalizeDraftVersion(conn, row.versionId(), verNo, finalizedAt, reasonCode, deprecated);
            targets.add(new LockedTarget(row.typeId(), row.versionId(), ident + "@" + verNo));
        }

        List<Long> orderedVersionIds = new ArrayList<>(order.size());
        for (String ident : order) {
            DraftFinalizeRow row = draftRowsByName.get(ident);
            CompositeTypeDef lockedDef = VersionLocker.lockVersions(draftDefsByName.get(ident), nextVerMap);
            VersionTableOps.lockVersionReferences(conn, row.versionId(), lockedDef, targets);
            orderedVersionIds.add(row.versionId());
        }
        VersionTableOps.markDesignFinalized(conn, record.id(), finalizedAt);

        // 5. 从库中读回本设计刚定稿的新版本
        List<FinalizedEntrySpec> newVersions = catalog.readFinalizedEntrySpecs(orderedVersionIds);

        // 6. 同一事务内执行一律级联升级（规范第七部分，V4、V5、V7）
        CascadeRunResult cascadeResult = runCascade(conn, catalog, Set.copyOf(order), record.name());
        return FinalizeResult.succeeded(newVersions, cascadeResult.items(), cascadeResult.cascadeDesign());
    }

    /**
     * 将已定稿版本标为不再推荐（V9；重复标记保持幂等）。
     */
    public static void deprecate(Connection conn, StaticTypeRef versionedType) throws SQLException {
        Objects.requireNonNull(versionedType, "versionedType");
        if (versionedType.version() == null) {
            throw new LibraryException(LibraryErrorCode.NOT_FINALIZED,
                    "标为不再推荐须指定已定稿版本号: " + versionedType.format());
        }
        boolean found = VersionTableOps.markVersionDeprecated(conn, versionedType.name(), versionedType.version());
        if (!found) {
            throw new LibraryException(LibraryErrorCode.VERSION_NOT_FOUND,
                    "已定稿版本不存在: " + versionedType.format());
        }
    }

    /**
     * 删除已定稿版本：按 V9 一律拒绝，不删任何行。
     */
    public static void deleteVersion(Connection conn, StaticTypeRef versionedType) throws SQLException {
        Objects.requireNonNull(versionedType, "versionedType");
        if (versionedType.version() == null) {
            throw new LibraryException(LibraryErrorCode.NOT_FINALIZED,
                    "删除版本须指定已定稿版本号: " + versionedType.format());
        }
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        if (catalog.findFinalized(versionedType.name(), versionedType.version()).isEmpty()) {
            throw new LibraryException(LibraryErrorCode.VERSION_NOT_FOUND,
                    "已定稿版本不存在: " + versionedType.format());
        }
        throw new LibraryException(LibraryErrorCode.VERSION_CANNOT_DELETE,
                "已定稿版本不可删除（V9）: " + versionedType.format());
    }

    /**
     * 导出进行中且非空的设计为规范设计包（{@code language_version} 恒为当前规范版本），并附外部直接引用类型的最新已定稿版本列表。
     */
    public static ExportResult exportDesign(Connection conn, String design) throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        List<DraftRecord> draftRecords = DraftTableOps.listDrafts(conn, record.id());
        if (draftRecords.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_EMPTY, "设计内没有草稿: " + record.name());
        }

        TypePackage pkg = DraftTableOps.readDesignPackageAsCurrentVersion(conn, record);
        Set<String> draftIds = new HashSet<>(pkg.types().size());
        for (CompositeTypeDef draft : pkg.types()) {
            draftIds.add(draft.identifier().format());
        }

        TreeSet<String> externalNames = new TreeSet<>();
        for (CompositeTypeDef draft : pkg.types()) {
            for (TypeUsage usage : TypeDependencies.extractReferencedTypes(draft, "")) {
                if (usage.typeRef() instanceof StaticTypeRef s && !draftIds.contains(s.name())) {
                    externalNames.add(s.name());
                }
            }
        }

        JdbcTypeCatalog catalogNoDrafts = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        List<ReferencedTypeVersion> references = new ArrayList<>();
        for (String extName : externalNames) {
            Optional<CatalogEntry.FinalizedEntry> latestOpt = catalogNoDrafts.findLatestFinalized(extName);
            if (latestOpt.isPresent()) {
                CatalogEntry.FinalizedEntry latest = latestOpt.get();
                references.add(new ReferencedTypeVersion(latest.version(), latest.definition()));
            }
        }
        return new ExportResult(pkg, references);
    }

    public static ImportPreviewResult.Valid confirmImport(
            Connection conn,
            TypePackage designPkg,
            RawObject expectedPreview
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(designPkg, "designPkg");
        Objects.requireNonNull(expectedPreview, "expectedPreview");
        ImportPreviewResult actual = applyAndCheckImport(conn, designPkg);
        if (!(actual instanceof ImportPreviewResult.Valid valid)) {
            throw new LibraryException(LibraryErrorCode.IMPORT_PREVIEW_STALE,
                    "导入确认重算未通过静态检查，请重新执行导入预览查看问题清单");
        }
        RawJsonValue actualRaw = TypePackageReader.parseStrictJson(valid.toCanonicalJson());
        if (!RawJsonValues.equalsStrict(actualRaw, expectedPreview)) {
            throw new LibraryException(LibraryErrorCode.IMPORT_PREVIEW_STALE,
                    "导入预览结果已过期或与当前重算结果不一致，请重新执行导入预览");
        }
        return valid;
    }

    static ImportPreviewResult applyAndCheckImport(Connection conn, TypePackage pkg) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(pkg, "pkg");
        if (pkg.packageKind() != PackageKind.DESIGN) {
            throw new IllegalArgumentException("applyAndCheckImport 仅接受设计包");
        }

        String dname = pkg.design().name();
        String newDesc = pkg.design().description();
        Optional<DesignRecord> existingOpt = DraftTableOps.findDesign(conn, dname);

        // 第 3 步：设计状态与跨设计草稿唯一性（V1）
        if (existingOpt.isEmpty()) {
            if (dname.startsWith(RESERVED_DESIGN_PREFIX)) {
                throw new LibraryException(LibraryErrorCode.DESIGN_NAME_RESERVED,
                        "新建导入设计的名称不能以“" + RESERVED_DESIGN_PREFIX + "”开头: " + dname);
            }
        } else if (!DbCodes.DESIGN_OPEN.equals(existingOpt.get().status())) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NOT_OPEN, "设计不是进行中: " + dname);
        }

        for (CompositeTypeDef entry : pkg.types()) {
            String fullName = entry.identifier().format();
            Optional<String> owner = DraftTableOps.findDraftOwnerDesign(conn, fullName);
            if (owner.isPresent() && !owner.get().equals(dname)) {
                throw new LibraryException(LibraryErrorCode.DRAFT_ALREADY_EXISTS,
                        "该类型已有草稿，在设计“" + owner.get() + "”中: " + fullName);
            }
        }

        // 第 4a 步：整份包的外键引用预检（REFERENCE_UNRESOLVED，在任何写入前完成）
        DraftTableOps.checkDraftPackageReferences(conn, pkg);

        // 第 4b 步：库表约束与列宽检查（STORAGE_CONFLICT），并在当前事务内原子套用
        JdbcTypeCatalog catalogNoDrafts = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        String designAction;
        String oldDesc;
        DesignRecord workDesign;
        List<DraftRecord> oldDrafts;

        if (existingOpt.isEmpty()) {
            designAction = ImportPreviewResult.DESIGN_ACTION_CREATE;
            oldDesc = null;
            insertOpenDesign(conn, dname, newDesc);
            workDesign = DraftTableOps.findDesign(conn, dname)
                    .orElseThrow(() -> new IllegalStateException("新建导入设计后未查到设计记录: " + dname));
            oldDrafts = List.of();
        } else {
            DesignRecord existing = existingOpt.get();
            designAction = ImportPreviewResult.DESIGN_ACTION_REPLACE;
            oldDesc = existing.description();
            if (!Objects.equals(oldDesc, newDesc)) {
                DraftTableOps.updateDesignDescription(conn, existing.id(), newDesc);
            }
            workDesign = new DesignRecord(existing.id(), existing.name(), newDesc, existing.status());
            oldDrafts = DraftTableOps.listDrafts(conn, existing.id());
        }

        String descAction;
        if (Objects.equals(oldDesc, newDesc)) {
            descAction = ImportPreviewResult.DESC_ACTION_UNCHANGED;
        } else if (oldDesc == null) {
            descAction = ImportPreviewResult.DESC_ACTION_ADDED;
        } else if (newDesc == null) {
            descAction = ImportPreviewResult.DESC_ACTION_CLEARED;
        } else {
            descAction = ImportPreviewResult.DESC_ACTION_UPDATED;
        }

        Map<String, CompositeTypeDef> incomingById = new LinkedHashMap<>(pkg.types().size());
        for (CompositeTypeDef entry : pkg.types()) {
            incomingById.put(entry.identifier().format(), entry);
        }
        Set<String> oldIds = new HashSet<>(oldDrafts.size());
        for (DraftRecord dr : oldDrafts) {
            oldIds.add(dr.fullName());
        }

        List<ImportedTypeChange> retainedItems = new ArrayList<>();
        List<ImportedTypeChange> deletedItems = new ArrayList<>();
        for (DraftRecord oldDr : oldDrafts) {
            CompositeTypeDef incoming = incomingById.get(oldDr.fullName());
            if (incoming == null) {
                DraftTableOps.deleteDraft(conn, oldDr.versionId());
                deletedItems.add(new ImportedTypeChange(
                        oldDr.fullName(), ImportPreviewResult.TYPE_ACTION_DELETED, null));
            } else {
                CompositeTypeDef currentDef = DraftTableOps.readDraft(conn, oldDr.versionId(), oldDr.fullName());
                if (TypePackageWriter.writeTypeEntry(currentDef).equals(TypePackageWriter.writeTypeEntry(incoming))) {
                    DraftTableOps.syncDraftLanguageVersionIfDifferent(conn, oldDr.versionId(), languageVersion());
                    retainedItems.add(new ImportedTypeChange(
                            oldDr.fullName(), ImportPreviewResult.TYPE_ACTION_UNCHANGED, null));
                } else {
                    DraftTableOps.replaceDraftBody(conn, oldDr.versionId(), incoming, languageVersion());
                    retainedItems.add(new ImportedTypeChange(
                            oldDr.fullName(), ImportPreviewResult.TYPE_ACTION_MODIFIED, null));
                }
            }
        }

        List<ImportedTypeChange> addedItems = new ArrayList<>();
        for (CompositeTypeDef incoming : pkg.types()) {
            String fullName = incoming.identifier().format();
            if (!oldIds.contains(fullName)) {
                Optional<CatalogEntry.FinalizedEntry> latestOpt = catalogNoDrafts.findLatestFinalized(fullName);
                insertNewDraft(conn, workDesign, incoming);
                if (latestOpt.isPresent()) {
                    addedItems.add(new ImportedTypeChange(
                            fullName, ImportPreviewResult.TYPE_ACTION_FROM_FINALIZED, latestOpt.get().version()));
                } else {
                    addedItems.add(new ImportedTypeChange(
                            fullName, ImportPreviewResult.TYPE_ACTION_ADDED, null));
                }
            }
        }

        // 第 5 步：套用后运行与定稿第 1 步完全相同的静态检查（全部 S 组规则、V3、V6）
        TypePackage appliedPkg = DraftTableOps.readDesignPackageAsCurrentVersion(conn, workDesign);
        CheckResult checkResult = StaticChecker.checkDesignPackage(appliedPkg, catalogNoDrafts);
        if (!checkResult.errors().isEmpty()) {
            return new ImportPreviewResult.Invalid(checkResult.errors());
        }

        List<ImportedTypeChange> allChanges = new ArrayList<>(
                retainedItems.size() + addedItems.size() + deletedItems.size());
        allChanges.addAll(retainedItems);
        allChanges.addAll(addedItems);
        allChanges.addAll(deletedItems);
        return new ImportPreviewResult.Valid(dname, designAction, newDesc, descAction, allChanges);
    }

    // ==================== 级联升级内部 ====================

    private enum CascadeStepOutcome {
        UPGRADED,
        CHECK_FAILED,
        HAS_DRAFT,
        WAITING
    }

    private sealed interface CascadeSlot permits CascadeSlot.Ready, CascadeSlot.Failed {
        record Ready(CascadeItem item) implements CascadeSlot {
        }

        record Failed(
                String identifier,
                CompositeTypeDef candidate,
                List<StaticTypeRef> causes,
                List<CheckError> errors
        ) implements CascadeSlot {
        }
    }

    private record CascadeRunResult(List<CascadeItem> items, String cascadeDesign) {
    }

    private static CascadeRunResult runCascade(
            Connection conn,
            JdbcTypeCatalog catalog,
            Set<String> newlyFinalizedIds,
            String triggerDesignName
    ) throws SQLException {
        Map<String, CatalogEntry.FinalizedEntry> latestByType = new HashMap<>();
        for (CatalogEntry.FinalizedEntry entry : catalog.listFinalizedEntries()) {
            String fullName = entry.fullName();
            CatalogEntry.FinalizedEntry prev = latestByType.get(fullName);
            if (prev == null || entry.version() > prev.version()) {
                latestByType.put(fullName, entry);
            }
        }

        // 每个已定稿类型按它最新定稿版本中 V2 记下的下层类型（不回追历史版本）确定直接依赖
        Map<String, CompositeTypeDef> latestDefs = new HashMap<>(latestByType.size());
        Map<String, Set<String>> directDeps = new HashMap<>(latestByType.size());
        for (Map.Entry<String, CatalogEntry.FinalizedEntry> e : latestByType.entrySet()) {
            CompositeTypeDef def = e.getValue().definition();
            latestDefs.put(e.getKey(), def);
            Set<String> deps = new HashSet<>();
            for (TypeUsage usage : TypeDependencies.extractReferencedTypes(def, "")) {
                if (usage.typeRef() instanceof StaticTypeRef s) {
                    deps.add(s.name());
                }
            }
            directDeps.put(e.getKey(), Set.copyOf(deps));
        }

        Set<String> scope = CascadeScopeCalculator.computeScope(latestDefs, newlyFinalizedIds);
        if (scope.isEmpty()) {
            return new CascadeRunResult(List.of(), null);
        }

        List<String> order = CascadeScopeCalculator.topoSort(scope, directDeps);
        Set<String> openDraftTypes = VersionTableOps.findOpenDraftTypes(conn);
        Map<String, CascadeStepOutcome> outcomes = new HashMap<>(order.size());
        List<CascadeSlot> slots = new ArrayList<>(order.size());
        boolean hasFailed = false;

        for (String u : order) {
            // 3.1 U 在任何进行中设计里已有草稿 → 已有草稿（不动原草稿）
            if (openDraftTypes.contains(u)) {
                outcomes.put(u, CascadeStepOutcome.HAS_DRAFT);
                slots.add(new CascadeSlot.Ready(new CascadeItem.HasDraft(u)));
                continue;
            }
            // 3.2 U 直接用到的下层中，有本次级联结果为“已有草稿”“检查不通过”“等待”的 → 等待
            if (hasBlockedDirectDep(directDeps.getOrDefault(u, Set.of()), outcomes)) {
                outcomes.put(u, CascadeStepOutcome.WAITING);
                slots.add(new CascadeSlot.Ready(new CascadeItem.Waiting(u)));
                continue;
            }
            // 3.3 本设计刚定稿的类型，若最新定稿版本中没有低于最新的版本号，不处理、不列入 cascade
            CatalogEntry.FinalizedEntry base = latestByType.get(u);
            if (newlyFinalizedIds.contains(u) && !hasOutdatedRefsAgainstLatest(base.definition(), latestByType)) {
                continue;
            }
            // 3.4 以 U 最新定稿版本为底稿，替换所有低于下层当前最新定稿版本的版本号
            Map<String, Integer> replaceMap = new HashMap<>();
            Map<String, StaticTypeRef> causesByType = new TreeMap<>();
            for (TypeUsage usage : TypeDependencies.extractReferencedTypes(base.definition(), "")) {
                if (usage.typeRef() instanceof StaticTypeRef s && s.version() != null) {
                    CatalogEntry.FinalizedEntry depLatest = latestByType.get(s.name());
                    if (depLatest != null && s.version() < depLatest.version()) {
                        int newestVer = depLatest.version();
                        replaceMap.put(s.format(), newestVer);
                        causesByType.put(s.name(), new StaticTypeRef(s.name(), newestVer));
                    }
                }
            }
            List<StaticTypeRef> causes = List.copyOf(causesByType.values());
            if (causes.isEmpty()) {
                throw new IllegalStateException("级联 3.4 出新版本时升级原因必须非空: " + u);
            }

            CompositeTypeDef candidate = VersionLocker.lockVersions(base.definition(), replaceMap);
            TypePackage candidatePkg = new TypePackage(
                    LanguageVersion.CURRENT,
                    PackageKind.DESIGN,
                    new DesignInfo("级联检查", null),
                    List.of(),
                    List.of(candidate)
            );
            CheckResult chk = StaticChecker.checkDesignPackage(candidatePkg, catalog);
            if (chk.errors().isEmpty()) {
                FinalizedEntrySpec toInsert = new FinalizedEntrySpec(
                        new CatalogEntry.FinalizedEntry(base.version() + 1, base.deprecated(), candidate),
                        FinalizedEntryReader.UPGRADE_CASCADE,
                        causes
                );
                long newVersionId = VersionTableOps.insertCascadeFinalizedVersion(conn, toInsert, languageVersion());
                FinalizedEntrySpec readBack = catalog.readFinalizedEntrySpec(newVersionId);
                latestByType.put(u, readBack.entry());
                outcomes.put(u, CascadeStepOutcome.UPGRADED);
                slots.add(new CascadeSlot.Ready(new CascadeItem.Upgraded(readBack)));
            } else {
                outcomes.put(u, CascadeStepOutcome.CHECK_FAILED);
                slots.add(new CascadeSlot.Failed(u, candidate, causes, chk.errors()));
                hasFailed = true;
            }
        }

        String cascadeDesignName = null;
        if (hasFailed) {
            cascadeDesignName = RESERVED_DESIGN_PREFIX + triggerDesignName;
            DraftTableOps.insertDesign(conn, cascadeDesignName, null, DbCodes.DESIGN_OPEN);
        }

        List<CascadeItem> items = new ArrayList<>(slots.size());
        int failedSeq = 0;
        for (CascadeSlot slot : slots) {
            switch (slot) {
                case CascadeSlot.Ready ready -> items.add(ready.item());
                case CascadeSlot.Failed failed -> {
                    failedSeq++;
                    CascadeDraftReadBack rb = VersionTableOps.insertCascadeFailedDraft(
                            conn, cascadeDesignName, failedSeq, failed.candidate(), languageVersion(), failed.causes());
                    items.add(new CascadeItem.CheckFailed(
                            failed.identifier(), rb.causes(), failed.errors(), rb.entry()));
                }
            }
        }
        return new CascadeRunResult(List.copyOf(items), cascadeDesignName);
    }

    private static boolean hasBlockedDirectDep(Set<String> deps, Map<String, CascadeStepOutcome> outcomes) {
        for (String dep : deps) {
            CascadeStepOutcome outcome = outcomes.get(dep);
            if (outcome == CascadeStepOutcome.HAS_DRAFT
                    || outcome == CascadeStepOutcome.CHECK_FAILED
                    || outcome == CascadeStepOutcome.WAITING) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasOutdatedRefsAgainstLatest(
            CompositeTypeDef def,
            Map<String, CatalogEntry.FinalizedEntry> latestByType
    ) {
        for (TypeUsage usage : TypeDependencies.extractReferencedTypes(def, "")) {
            if (usage.typeRef() instanceof StaticTypeRef s && s.version() != null) {
                CatalogEntry.FinalizedEntry depLatest = latestByType.get(s.name());
                if (depLatest != null && s.version() < depLatest.version()) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== 其余内部 ====================

    private static DesignRecord requireOpenDesign(Connection conn, String design) throws SQLException {
        Optional<DesignRecord> record = design == null ? Optional.empty() : DraftTableOps.findDesign(conn, design);
        if (record.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NOT_FOUND, "设计不存在: " + design);
        }
        if (!DbCodes.DESIGN_OPEN.equals(record.get().status())) {
            throw new LibraryException(LibraryErrorCode.DESIGN_NOT_OPEN, "设计不是进行中: " + design);
        }
        return record.get();
    }

    /** V1：一个类型同一时间只有一份草稿，不论在哪个设计里。 */
    private static void requireNoDraftElsewhere(Connection conn, String fullName) throws SQLException {
        Optional<String> owner = DraftTableOps.findDraftOwnerDesign(conn, fullName);
        if (owner.isPresent()) {
            throw new LibraryException(LibraryErrorCode.DRAFT_ALREADY_EXISTS,
                    "该类型已有草稿，在设计“" + owner.get() + "”中: " + fullName);
        }
    }

    /**
     * 写入一份新草稿行；并发撞上 {@code uk_type_version_unversioned} 时按 {@code DRAFT_ALREADY_EXISTS} 兜底。
     */
    static DraftView insertNewDraft(Connection conn, DesignRecord record, CompositeTypeDef def)
            throws SQLException {
        String fullName = def.identifier().format();
        int seq = DraftTableOps.nextPackageSeq(conn, record.id());
        long versionId;
        try {
            versionId = DraftTableOps.insertDraft(conn, record.name(), seq, def, languageVersion(), List.of());
        } catch (SQLException ex) {
            if (DbConstraintClassifier.extractConstraintName(ex)
                    .filter("uk_type_version_unversioned"::equals)
                    .isPresent()) {
                throw new LibraryException(LibraryErrorCode.DRAFT_ALREADY_EXISTS,
                        "该类型已有草稿: " + fullName);
            }
            throw ex;
        }
        return new DraftView(record.name(), DraftTableOps.readDraft(conn, versionId, fullName));
    }

    private static String languageVersion() {
        return LanguageVersion.CURRENT.format();
    }
}
