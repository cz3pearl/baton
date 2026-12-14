package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.DesignInfo;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.TypePackage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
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
        return TableSqlSupport.translateStorageConflict(() -> {
            String sql = "INSERT INTO type_design (name, description, status, finalized_at) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name);
                TableSqlSupport.setNullableString(ps, 2, description);
                ps.setString(3, status);
                if (DbCodes.DESIGN_FINALIZED.equals(status)) {
                    ps.setTimestamp(4, TableSqlSupport.nowTimestamp());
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
        });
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

    /**
     * 更新进行中设计的说明（导入替换用；超长报 {@code STORAGE_CONFLICT}）。
     */
    public static void updateDesignDescription(Connection conn, long designId, String description) throws SQLException {
        TableSqlSupport.translateStorageConflictVoid(() -> {
            try (PreparedStatement ps = conn.prepareStatement("UPDATE type_design SET description = ? WHERE id = ?")) {
                TableSqlSupport.setNullableString(ps, 1, description);
                ps.setLong(2, designId);
                ps.executeUpdate();
            }
        });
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

    /**
     * 按设计内草稿顺序（{@code package_seq ASC}）读出全部草稿并组装为当前规范版本（{@link LanguageVersion#CURRENT}）的设计包。
     * 不检查各草稿行内历史 {@code language_version} 是否一致，供导出、导入套用后检查与定稿第 1 步共用；
     * {@link JdbcTypeCatalog#readDesignPackage} 保持原样供 {@code db.roundtrip} 单包往返使用。
     */
    public static TypePackage readDesignPackageAsCurrentVersion(Connection conn, DesignRecord design)
            throws SQLException {
        Objects.requireNonNull(design, "design");
        List<DraftRecord> draftRecords = listDrafts(conn, design.id());
        if (draftRecords.isEmpty()) {
            throw new IllegalStateException("设计 " + design.name() + " 中没有草稿类型记录");
        }
        List<CompositeTypeDef> drafts = new ArrayList<>(draftRecords.size());
        for (DraftRecord dr : draftRecords) {
            drafts.add(readDraft(conn, dr.versionId(), dr.fullName()));
        }
        return new TypePackage(
                LanguageVersion.CURRENT,
                PackageKind.DESIGN,
                new DesignInfo(design.name(), design.description()),
                List.of(),
                List.copyOf(drafts)
        );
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

    /**
     * 整份设计包全部草稿的外键引用预检（在任何数据库写入前查完整个包，不满足抛 {@code REFERENCE_UNRESOLVED}）。
     */
    public static void checkDraftPackageReferences(Connection conn, TypePackage designPkg) throws SQLException {
        Objects.requireNonNull(designPkg, "designPkg");
        DbReferenceChecker.checkFinalizedAndDesign(conn, List.of(), designPkg);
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
        TableSqlSupport.translateStorageConflictVoid(() -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE type_version SET name = ?, description = ?, sentence = ?, language_version = ? WHERE id = ?")) {
                ps.setString(1, draft.name());
                TableSqlSupport.setNullableString(ps, 2, draft.description());
                TableSqlSupport.setNullableString(ps, 3, draft.sentence());
                ps.setString(4, languageVersion);
                ps.setLong(5, versionId);
                ps.executeUpdate();
            }
        });
        deleteVersionChildren(conn, versionId);
        MappedRowBatch body = TypeLibraryRowMapper.mapDraftBody(draft, JdbcTypeCatalog.loadTypeDefNames(conn));
        JdbcTypeCatalog.insertWithFreshIndex(conn, body);
    }

    /**
     * 导入替换时对内容“不变”的保留草稿：不动下属子表与级联原因，仅在原行 {@code language_version} 与当前版本不同时同步为当前版本。
     */
    public static void syncDraftLanguageVersionIfDifferent(
            Connection conn,
            long versionId,
            String languageVersion
    ) throws SQLException {
        Objects.requireNonNull(languageVersion, "languageVersion");
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE type_version SET language_version = ? WHERE id = ? AND language_version <> ?")) {
            ps.setString(1, languageVersion);
            ps.setLong(2, versionId);
            ps.setString(3, languageVersion);
            ps.executeUpdate();
        }
    }

    /**
     * 删除一份草稿的全部行（含级联原因行），保留 {@code type_def}。
     */
    public static void deleteDraft(Connection conn, long versionId) throws SQLException {
        deleteVersionChildren(conn, versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_version_cause WHERE version_id = ?", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_version WHERE id = ?", versionId);
    }

    /**
     * 按 db-schema.md 二、2 第 9 条的顺序删除某版本的下属行。
     * 字段之间可以互相引用（ref_field_id 自引用外键），先把引用字段的行改成不引用任何字段的合法占位行再整批删除，
     * 避免 MySQL 逐行检查自引用外键。
     */
    private static void deleteVersionChildren(Connection conn, long versionId) throws SQLException {
        String fieldIds = "SELECT id FROM type_field WHERE version_id = ?";
        TableSqlSupport.executeById(conn, "DELETE FROM type_literal_ref WHERE check_id IN "
                + "(SELECT id FROM type_check WHERE version_id = ?)", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_literal_ref WHERE field_check_id IN "
                + "(SELECT id FROM type_field_check WHERE field_id IN (" + fieldIds + "))", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_literal_ref WHERE arg_id IN "
                + "(SELECT id FROM type_field_arg WHERE field_id IN (" + fieldIds + "))", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_field_arg WHERE field_id IN (" + fieldIds + ")", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_field_check WHERE field_id IN (" + fieldIds + ")", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_check WHERE version_id = ?", versionId);
        TableSqlSupport.executeById(conn, "UPDATE type_field SET value_mode = 'TYPE', type_ref_kind = 'DYNAMIC', type_path = '_', "
                + "type_version_ref_id = NULL, type_def_ref_id = NULL, ref_field_id = NULL, ref_param_id = NULL "
                + "WHERE version_id = ? AND value_mode = 'REF'", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_field WHERE version_id = ?", versionId);
        TableSqlSupport.executeById(conn, "DELETE FROM type_param WHERE version_id = ?", versionId);
    }
}
