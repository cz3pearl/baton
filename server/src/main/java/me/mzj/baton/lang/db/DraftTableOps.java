package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 设计与草稿的表操作原语（计划 2.3）：只在调用方给定的 {@link Connection} 上工作，事务由调用方掌握；
 * 业务规则与检查先后放在 {@code lang.library}，这里只管 SQL。
 * <p>
 * 写入草稿复用 {@link TypeLibraryRowMapper} 与 {@link JdbcTypeCatalog} 的插入与约束冲突翻译，模型与表的对应只有一份；
 * 删除按 docs/design/db-schema.md 二、2 第 9 条的顺序：类型字面量 → 传参、字段校验、类型校验 → 字段 → 参数 → 版本。
 */
public final class DraftTableOps {

    /** 一个设计（{@code status} 为 {@link DbCodes} 中的 OPEN / FINALIZED / ABANDONED）。 */
    public record DesignRecord(long id, String name, String description, String status) {
    }

    /** 设计内的一份草稿（版本行）。 */
    public record DraftRecord(long versionId, String fullName, int packageSeq) {
    }

    private DraftTableOps() {
    }

    // ==================== 设计 ====================

    public static Optional<DesignRecord> findDesign(Connection conn, String name) throws SQLException {
        Objects.requireNonNull(name, "name");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name, description, status FROM type_design WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new DesignRecord(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
        }
    }

    /**
     * 新建一个设计；{@code FINALIZED} 状态记当前时间为定稿时间（满足 chk_type_design_status）。
     */
    public static long insertDesign(Connection conn, String name, String description, String status)
            throws SQLException {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(status, "status");
        String sql = "INSERT INTO type_design (name, description, status, finalized_at) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            if (description == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, description);
            }
            ps.setString(3, status);
            if (DbCodes.DESIGN_FINALIZED.equals(status)) {
                ps.setTimestamp(4, Timestamp.from(Instant.now()));
            } else {
                ps.setNull(4, Types.TIMESTAMP);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("INSERT 未返回自增主键");
                }
                return keys.getLong(1);
            }
        }
    }

    /**
     * 把设计置为已放弃；调用方须先删完其中的草稿。
     */
    public static void markDesignAbandoned(Connection conn, long designId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE type_design SET status = ? WHERE id = ?")) {
            ps.setString(1, DbCodes.DESIGN_ABANDONED);
            ps.setLong(2, designId);
            ps.executeUpdate();
        }
    }

    // ==================== 草稿查询 ====================

    /** 设计内的全部草稿，按 package_seq 升序。 */
    public static List<DraftRecord> listDrafts(Connection conn, long designId) throws SQLException {
        String sql = "SELECT v.id, d.full_name, v.package_seq FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.design_id = ? AND v.status = ? ORDER BY v.package_seq ASC";
        List<DraftRecord> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, designId);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new DraftRecord(rs.getLong(1), rs.getString(2), rs.getInt(3)));
                }
            }
        }
        return List.copyOf(out);
    }

    public static Optional<DraftRecord> findDraft(Connection conn, long designId, String fullName)
            throws SQLException {
        for (DraftRecord record : listDrafts(conn, designId)) {
            if (record.fullName().equals(fullName)) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    /**
     * 任一进行中设计里持有该类型草稿的设计名（一个类型同一时间只有一份草稿）。
     */
    public static Optional<String> findDraftOwnerDesign(Connection conn, String fullName) throws SQLException {
        String sql = "SELECT g.name FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "JOIN type_design g ON g.id = v.design_id "
                + "WHERE d.full_name = ? AND v.status = ? AND g.status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            ps.setString(3, DbCodes.DESIGN_OPEN);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    public static boolean hasFinalizedVersion(Connection conn, String fullName) throws SQLException {
        String sql = "SELECT COUNT(*) FROM type_version v JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    /** 该类型最新已定稿版本的定义（没有已定稿版本时为空）。 */
    public static Optional<CompositeTypeDef> readLatestFinalizedDefinition(Connection conn, String fullName)
            throws SQLException {
        return TypeLibraryRowReader.findLatestFinalized(conn, fullName).map(e -> e.definition());
    }

    /** 设计内下一份草稿的顺序号：当前最大值 + 1（删除留下的空缺不重排）。 */
    public static int nextPackageSeq(Connection conn, long designId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(package_seq), 0) + 1 FROM type_version WHERE design_id = ?")) {
            ps.setLong(1, designId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public static CompositeTypeDef readDraft(Connection conn, long versionId, String fullName) throws SQLException {
        return TypeLibraryRowReader.readDraftDefinition(conn, versionId, fullName);
    }

    // ==================== 引用检查 ====================

    /**
     * 单份草稿的引用检查：不带版本的静态类型放行，带版本的须是库中已定稿版本，否则抛
     * {@link DbStorageException}（{@code REFERENCE_UNRESOLVED}）。不写库。
     */
    public static void checkDraftReferences(Connection conn, CompositeTypeDef draft) throws SQLException {
        Objects.requireNonNull(draft, "draft");
        DbReferenceChecker.checkDraft(conn, draft);
    }

    // ==================== 草稿写入 ====================

    /**
     * 新增一份草稿，返回版本行主键。{@code cascadeCauses} 非空时记为级联草稿（预置状态用）。
     * 约束冲突抛 {@link DbStorageException}（{@code STORAGE_CONFLICT}）。
     */
    public static long insertDraft(
            Connection conn,
            String designName,
            int packageSeq,
            CompositeTypeDef draft,
            String languageVersion,
            List<StaticTypeRef> cascadeCauses
    ) throws SQLException {
        MappedRowBatch batch = TypeLibraryRowMapper.mapDraft(
                designName, packageSeq, draft, languageVersion, cascadeCauses, JdbcTypeCatalog.loadTypeDefNames(conn));
        Long versionId = JdbcTypeCatalog.insertWithFreshIndex(conn, batch);
        if (versionId == null) {
            throw new IllegalStateException("草稿写入未产生版本行");
        }
        return versionId;
    }

    /**
     * 保存草稿：更新版本行（保留顺序号、升级原因与级联原因行），只重写下属表。
     */
    public static void replaceDraftBody(
            Connection conn,
            long versionId,
            CompositeTypeDef draft,
            String languageVersion
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE type_version SET name = ?, description = ?, sentence = ?, language_version = ? WHERE id = ?")) {
            ps.setString(1, draft.name());
            if (draft.description() == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, draft.description());
            }
            if (draft.sentence() == null) {
                ps.setNull(3, Types.VARCHAR);
            } else {
                ps.setString(3, draft.sentence());
            }
            ps.setString(4, languageVersion);
            ps.setLong(5, versionId);
            ps.executeUpdate();
        }
        deleteVersionChildren(conn, versionId);
        MappedRowBatch body = TypeLibraryRowMapper.mapDraftBody(draft, JdbcTypeCatalog.loadTypeDefNames(conn));
        JdbcTypeCatalog.insertWithFreshIndex(conn, body);
    }

    /**
     * 删除一份草稿的全部行（含级联原因行），保留 {@code type_def}。
     */
    public static void deleteDraft(Connection conn, long versionId) throws SQLException {
        deleteVersionChildren(conn, versionId);
        execute(conn, "DELETE FROM type_version_cause WHERE version_id = ?", versionId);
        execute(conn, "DELETE FROM type_version WHERE id = ?", versionId);
    }

    /**
     * 按 db-schema.md 二、2 第 9 条的顺序删除某版本的下属行。
     * 字段之间可以互相引用（ref_field_id 自引用外键），先把引用字段的行改成不引用任何字段的合法占位行再整批删除，
     * 避免 MySQL 逐行检查自引用外键。
     */
    private static void deleteVersionChildren(Connection conn, long versionId) throws SQLException {
        String fieldIds = "SELECT id FROM type_field WHERE version_id = ?";
        execute(conn, "DELETE FROM type_literal_ref WHERE check_id IN "
                + "(SELECT id FROM type_check WHERE version_id = ?)", versionId);
        execute(conn, "DELETE FROM type_literal_ref WHERE field_check_id IN "
                + "(SELECT id FROM type_field_check WHERE field_id IN (" + fieldIds + "))", versionId);
        execute(conn, "DELETE FROM type_literal_ref WHERE arg_id IN "
                + "(SELECT id FROM type_field_arg WHERE field_id IN (" + fieldIds + "))", versionId);
        execute(conn, "DELETE FROM type_field_arg WHERE field_id IN (" + fieldIds + ")", versionId);
        execute(conn, "DELETE FROM type_field_check WHERE field_id IN (" + fieldIds + ")", versionId);
        execute(conn, "DELETE FROM type_check WHERE version_id = ?", versionId);
        execute(conn, "UPDATE type_field SET value_mode = 'TYPE', type_ref_kind = 'DYNAMIC', type_path = '_', "
                + "type_version_ref_id = NULL, type_def_ref_id = NULL, ref_field_id = NULL, ref_param_id = NULL "
                + "WHERE version_id = ? AND value_mode = 'REF'", versionId);
        execute(conn, "DELETE FROM type_field WHERE version_id = ?", versionId);
        execute(conn, "DELETE FROM type_param WHERE version_id = ?", versionId);
    }

    private static void execute(Connection conn, String sql, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }
}
