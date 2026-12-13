package me.mzj.baton.lang.library;

import me.mzj.baton.lang.check.CheckResult;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.check.TypeDependencies;
import me.mzj.baton.lang.check.TypeDependencies.TypeUsage;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.DraftTableOps.DesignRecord;
import me.mzj.baton.lang.db.DraftTableOps.DraftRecord;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.VersionTableOps;
import me.mzj.baton.lang.db.VersionTableOps.DraftFinalizeRow;
import me.mzj.baton.lang.db.VersionTableOps.LockedTarget;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.TypePackage;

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
import java.util.TreeSet;

/**
 * 类型库设计与版本操作（计划 2.3、2.4）：
 * 新建设计、放弃设计、新建草稿、保存草稿、删除草稿、定稿（空级联情形）、标为不再推荐、删除版本。
 * <p>
 * 每个 {@code DataSource} 版本的操作是一个事务，全有或全无；{@code Connection} 版本由调用方掌握事务。
 * 本类假定输入已通过格式检查（格式检查在读入输入时完成），依次做：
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
        DraftTableOps.insertDesign(conn, name, description, DbCodes.DESIGN_OPEN);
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
     * 以设计为单位定稿（计划 2.4）：
     * 检查 → 自下而上拓扑排序 → V2 改写 → 原地更新库表 → 级联范围检查（2.4 空级联边界）→ 从库读回新版本。
     * 任一份草稿静态检查不通过则整个设计不定稿（{@code finalized = false}，不写库）；
     * 若定稿后级联范围中存在需级联处理的类型，抛 {@link CascadeNotImplementedException} 使整个事务回滚。
     */
    public static FinalizeResult finalizeDesign(Connection conn, String design) throws SQLException {
        DesignRecord record = requireOpenDesign(conn, design);
        List<DraftFinalizeRow> draftRows = VersionTableOps.listDraftsForFinalize(conn, record.id());
        if (draftRows.isEmpty()) {
            throw new LibraryException(LibraryErrorCode.DESIGN_EMPTY, "设计内没有草稿: " + record.name());
        }

        // 绑定在当前事务连接上、隐藏全部草稿的目录：静态检查、版本号计算、级联范围计算与读回共用同一套查询
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();

        // 1. 静态检查（含 V3、V6 与 S 组规则；别的设计里的草稿因 withoutDrafts 不可见）
        TypePackage pkg = catalog.readDesignPackage(record.id());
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

        // 5. 计算级联范围并校验 2.4 边界（超出边界抛异常回滚整个定稿事务）
        verifyEmptyCascadeBoundary(catalog, Set.copyOf(order));

        // 6. 从库中读回新定稿的版本
        return FinalizeResult.succeeded(catalog.readFinalizedEntrySpecs(orderedVersionIds));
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

    // ==================== 内部 ====================

    private static void verifyEmptyCascadeBoundary(JdbcTypeCatalog catalog, Set<String> newlyFinalizedIds) {
        Map<String, CatalogEntry.FinalizedEntry> latestByType = new HashMap<>();
        for (CatalogEntry.FinalizedEntry entry : catalog.listFinalizedEntries()) {
            String fullName = entry.fullName();
            CatalogEntry.FinalizedEntry prev = latestByType.get(fullName);
            if (prev == null || entry.version() > prev.version()) {
                latestByType.put(fullName, entry);
            }
        }
        Map<String, CompositeTypeDef> latestDefs = new HashMap<>(latestByType.size());
        Map<String, Integer> latestVersions = new HashMap<>(latestByType.size());
        for (Map.Entry<String, CatalogEntry.FinalizedEntry> e : latestByType.entrySet()) {
            latestDefs.put(e.getKey(), e.getValue().definition());
            latestVersions.put(e.getKey(), e.getValue().version());
        }

        Set<String> scope = CascadeScopeCalculator.computeScope(latestDefs, newlyFinalizedIds);
        Set<String> pending = new TreeSet<>();
        for (String u : scope) {
            boolean newlyFinalized = newlyFinalizedIds.contains(u);
            boolean outdated = CascadeScopeCalculator.hasOutdatedReferences(latestDefs.get(u), latestVersions);
            if (!newlyFinalized || outdated) {
                pending.add(u);
            }
        }
        if (!pending.isEmpty()) {
            throw new CascadeNotImplementedException(pending);
        }
    }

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

    private static DraftView insertNewDraft(Connection conn, DesignRecord record, CompositeTypeDef def)
            throws SQLException {
        String fullName = def.identifier().format();
        int seq = DraftTableOps.nextPackageSeq(conn, record.id());
        long versionId = DraftTableOps.insertDraft(conn, record.name(), seq, def, languageVersion(), List.of());
        return new DraftView(record.name(), DraftTableOps.readDraft(conn, versionId, fullName));
    }

    private static String languageVersion() {
        return LanguageVersion.CURRENT.format();
    }
}
