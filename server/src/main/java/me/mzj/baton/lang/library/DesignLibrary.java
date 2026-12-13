package me.mzj.baton.lang.library;

import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.DraftTableOps.DesignRecord;
import me.mzj.baton.lang.db.DraftTableOps.DraftRecord;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.LanguageVersion;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 设计与草稿的五种操作（计划 2.3）：新建设计、放弃设计、新建草稿、保存草稿、删除草稿。
 * <p>
 * 每个 {@code DataSource} 版本的操作是一个事务，全有或全无；{@code Connection} 版本由调用方掌握事务。
 * 本类假定输入已通过格式检查（格式检查在读入输入时完成），依次做：
 * 设计与草稿状态（{@link LibraryException}）→ 引用（{@code REFERENCE_UNRESOLVED}）→ 库表约束（{@code STORAGE_CONFLICT}），
 * 每一步查完再进入下一步。引用与约束由 {@link DraftTableOps} 经存储层抛出，不在此另写一份。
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

    // ==================== 内部 ====================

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
