package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 定稿、级联升级与标为不再推荐的表操作原语（计划 2.4、2.5）：与 {@link DraftTableOps} 并列，只在调用方给定的
 * {@link Connection} 上执行 SQL，事务与业务规则由 {@code lang.library} 掌控；
 * 读出查询统一复用绑定在同一事务连接上的 {@link JdbcTypeCatalog} 与同包 {@link TypeLibraryRowReader}，不另写重复查询。
 */
public final class VersionTableOps {

    /**
     * 设计内待定稿的一份草稿版本行摘要。
     *
     * @param cascadeDraft 版本行的 {@code upgrade_reason} 是否预记为 {@code CASCADE}
     */
    public record DraftFinalizeRow(
            long versionId,
            long typeId,
            String fullName,
            int packageSeq,
            boolean cascadeDraft
    ) {
    }

    /**
     * 本设计刚定稿的一个类型在表里锁定时所需的目标映射：
     * 把指向 {@code targetTypeDefId} 的 {@code DRAFT} 引用改为指向 {@code newVersionId} 的 {@code VERSION} 引用，
     * 类型字面量原文同步改为 {@code lockedLiteralText}（{@code fullName@versionNo}）。
     */
    public record LockedTarget(
            long targetTypeDefId,
            long newVersionId,
            String lockedLiteralText
    ) {
    }

    /**
     * 级联检查不通过生成草稿落库后从库表读回的草稿定义与升级原因版本。
     */
    public record CascadeDraftReadBack(
            CompositeTypeDef entry,
            List<StaticTypeRef> causes
    ) {
    }

    private VersionTableOps() {
    }

    /**
     * 查询设计内的全部草稿版本行，按 {@code package_seq} 升序。
     */
    public static List<DraftFinalizeRow> listDraftsForFinalize(Connection conn, long designId) throws SQLException {
        String sql = "SELECT v.id, v.type_id, d.full_name, v.package_seq, v.upgrade_reason "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.design_id = ? AND v.status = ? "
                + "ORDER BY v.package_seq ASC";
        List<DraftFinalizeRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, designId);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    boolean cascade = DbCodes.UPGRADE_CASCADE.equals(rs.getString(5));
                    out.add(new DraftFinalizeRow(
                            rs.getLong(1),
                            rs.getLong(2),
                            rs.getString(3),
                            rs.getInt(4),
                            cascade
                    ));
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * 查询当前所有进行中设计里已持有草稿的类型全名集合（供级联升级 3.1 步判断“已有草稿”）。
     */
    public static Set<String> findOpenDraftTypes(Connection conn) throws SQLException {
        String sql = "SELECT d.full_name FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "JOIN type_design g ON g.id = v.design_id "
                + "WHERE v.status = ? AND g.status = ?";
        Set<String> out = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_DRAFT);
            ps.setString(2, DbCodes.DESIGN_OPEN);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return Set.copyOf(out);
    }

    /**
     * 写入级联自动升版通过的新已定稿版本行（含 {@code type_version_cause} 与全部下属行），返回新版本主键。
     * 复用 {@link TypeLibraryRowMapper#mapFinalizedEntry} 与 {@link JdbcTypeCatalog#insertWithFreshIndex}。
     */
    public static long insertCascadeFinalizedVersion(
            Connection conn,
            FinalizedEntrySpec spec,
            String languageVersion
    ) throws SQLException {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(languageVersion, "languageVersion");
        MappedRowBatch batch = TypeLibraryRowMapper.mapFinalizedEntry(
                spec, languageVersion, JdbcTypeCatalog.loadTypeDefNames(conn));
        Long versionId = JdbcTypeCatalog.insertWithFreshIndex(conn, batch);
        if (versionId == null) {
            throw new IllegalStateException("级联定稿版本写入未产生版本行");
        }
        return versionId;
    }

    /**
     * 仅供链接阶段状态预置器（{@code LinkStateSeeder}）写入 {@code state.corrupted_finalized} 中的模拟损坏已定稿版本行：
     * 复用 {@link TypeLibraryRowMapper#mapCorruptedFinalizedEntry} 与同包 {@link JdbcTypeCatalog#insertWithFreshIndex}，
     * 不放宽任何正式业务写入方法。
     */
    public static long insertCorruptedFinalizedVersionForSeed(
            Connection conn,
            FinalizedEntrySpec spec,
            String languageVersion,
            Set<String> builtinNames,
            Set<String> availableFinalKeys
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(languageVersion, "languageVersion");
        Objects.requireNonNull(builtinNames, "builtinNames");
        Objects.requireNonNull(availableFinalKeys, "availableFinalKeys");

        Predicate<TypeRef> resolvableVersionLiteralFilter = lit -> switch (lit) {
            case BuiltinTypeRef b -> builtinNames.contains(b.name());
            case StaticTypeRef s -> s.version() != null && availableFinalKeys.contains(s.format());
            default -> false;
        };
        MappedRowBatch batch = TypeLibraryRowMapper.mapCorruptedFinalizedEntry(
                spec,
                languageVersion,
                JdbcTypeCatalog.loadTypeDefNames(conn),
                resolvableVersionLiteralFilter
        );
        Long versionId = JdbcTypeCatalog.insertWithFreshIndex(conn, batch);
        if (versionId == null) {
            throw new IllegalStateException(
                    "预置损坏定稿版本写入未产生版本行: " + spec.entry().fullName() + "@" + spec.entry().version()
            );
        }
        return versionId;
    }

    /**
     * 写入级联检查不通过的一份级联草稿（含 {@code upgrade_reason = 'CASCADE'} 与 {@code type_version_cause}），
     * 并复用 {@link TypeLibraryRowReader} 从库中读回草稿定义与原因版本。
     */
    public static CascadeDraftReadBack insertCascadeFailedDraft(
            Connection conn,
            String cascadeDesignName,
            int packageSeq,
            CompositeTypeDef candidate,
            String languageVersion,
            List<StaticTypeRef> causes
    ) throws SQLException {
        long versionId = DraftTableOps.insertDraft(
                conn, cascadeDesignName, packageSeq, candidate, languageVersion, causes);
        CompositeTypeDef entry = TypeLibraryRowReader.readDraftDefinition(
                conn, versionId, candidate.identifier().format());
        List<StaticTypeRef> readBackCauses = TypeLibraryRowReader.readVersionCauses(conn, versionId);
        return new CascadeDraftReadBack(entry, readBackCauses);
    }

    /**
     * 按 docs/design/db-schema.md 二、5 第 1 条：把草稿行原地改为 {@code FINAL}，填版本号、清空
     * {@code unversioned_marker}、记定稿时间、填升级原因与不再推荐标记（保留原有的 {@code design_id}、
     * {@code package_seq} 与级联草稿的 {@code type_version_cause} 行）。
     */
    public static void finalizeDraftVersion(
            Connection conn,
            long versionId,
            int versionNo,
            Timestamp finalizedAt,
            String upgradeReasonCode,
            boolean deprecated
    ) throws SQLException {
        Objects.requireNonNull(finalizedAt, "finalizedAt");
        Objects.requireNonNull(upgradeReasonCode, "upgradeReasonCode");
        String sql = "UPDATE type_version "
                + "SET status = ?, version_no = ?, unversioned_marker = NULL, "
                + "finalized_at = ?, upgrade_reason = ?, deprecated = ? "
                + "WHERE id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_FINAL);
            ps.setInt(2, versionNo);
            ps.setTimestamp(3, finalizedAt);
            ps.setString(4, upgradeReasonCode);
            ps.setInt(5, deprecated ? 1 : 0);
            ps.setLong(6, versionId);
            ps.executeUpdate();
        }
    }

    /**
     * 按 docs/design/db-schema.md 二、5 第 2–3 条：把本版本（{@code versionId}）下属的参数、字段、类型字面量中
     * 指向本设计草稿的 {@code DRAFT} 引用原地改为 {@code VERSION}，并同步更新表达式校验原文。
     * 所有 UPDATE 均严格限定在 {@code versionId} 及其下属行内，绝不改动其他设计里的草稿引用。
     */
    public static void lockVersionReferences(
            Connection conn,
            long versionId,
            CompositeTypeDef lockedDef,
            Collection<LockedTarget> targets
    ) throws SQLException {
        Objects.requireNonNull(lockedDef, "lockedDef");
        Objects.requireNonNull(targets, "targets");
        TableSqlSupport.translateStorageConflictVoid(() -> doLockVersionReferences(conn, versionId, lockedDef, targets));
    }

    private static void doLockVersionReferences(
            Connection conn,
            long versionId,
            CompositeTypeDef lockedDef,
            Collection<LockedTarget> targets
    ) throws SQLException {

        // 1. 参数与字段上的 DRAFT 引用改为 VERSION
        try (PreparedStatement psParam = conn.prepareStatement(
                "UPDATE type_param SET type_ref_kind = ?, type_version_ref_id = ?, type_def_ref_id = NULL "
                        + "WHERE version_id = ? AND type_ref_kind = ? AND type_def_ref_id = ?");
             PreparedStatement psField = conn.prepareStatement(
                     "UPDATE type_field SET type_ref_kind = ?, type_version_ref_id = ?, type_def_ref_id = NULL "
                             + "WHERE version_id = ? AND value_mode = ? AND type_ref_kind = ? AND type_def_ref_id = ?");
             PreparedStatement psTypeLit = conn.prepareStatement(
                     "UPDATE type_literal_ref SET literal_text = ?, ref_kind = ?, "
                             + "type_version_ref_id = ?, type_def_ref_id = NULL "
                             + "WHERE check_id IN (SELECT id FROM type_check WHERE version_id = ?) "
                             + "AND ref_kind = ? AND type_def_ref_id = ?");
             PreparedStatement psFieldLit = conn.prepareStatement(
                     "UPDATE type_literal_ref SET literal_text = ?, ref_kind = ?, "
                             + "type_version_ref_id = ?, type_def_ref_id = NULL "
                             + "WHERE field_check_id IN ("
                             + "SELECT fc.id FROM type_field_check fc "
                             + "JOIN type_field f ON f.id = fc.field_id "
                             + "WHERE f.version_id = ?) "
                             + "AND ref_kind = ? AND type_def_ref_id = ?")) {
            for (LockedTarget target : targets) {
                psParam.setString(1, DbCodes.REF_KIND_VERSION);
                psParam.setLong(2, target.newVersionId());
                psParam.setLong(3, versionId);
                psParam.setString(4, DbCodes.REF_KIND_DRAFT);
                psParam.setLong(5, target.targetTypeDefId());
                psParam.executeUpdate();

                psField.setString(1, DbCodes.REF_KIND_VERSION);
                psField.setLong(2, target.newVersionId());
                psField.setLong(3, versionId);
                psField.setString(4, DbCodes.VALUE_MODE_TYPE);
                psField.setString(5, DbCodes.REF_KIND_DRAFT);
                psField.setLong(6, target.targetTypeDefId());
                psField.executeUpdate();

                psTypeLit.setString(1, target.lockedLiteralText());
                psTypeLit.setString(2, DbCodes.REF_KIND_VERSION);
                psTypeLit.setLong(3, target.newVersionId());
                psTypeLit.setLong(4, versionId);
                psTypeLit.setString(5, DbCodes.REF_KIND_DRAFT);
                psTypeLit.setLong(6, target.targetTypeDefId());
                psTypeLit.executeUpdate();

                psFieldLit.setString(1, target.lockedLiteralText());
                psFieldLit.setString(2, DbCodes.REF_KIND_VERSION);
                psFieldLit.setLong(3, target.newVersionId());
                psFieldLit.setLong(4, versionId);
                psFieldLit.setString(5, DbCodes.REF_KIND_DRAFT);
                psFieldLit.setLong(6, target.targetTypeDefId());
                psFieldLit.executeUpdate();
            }
        }

        // 2. 更新表达式类型校验与表达式字段校验的锁定后原文
        List<CheckDef> typeChecks = lockedDef.typeChecks();
        if (!typeChecks.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE type_check SET content = ? WHERE version_id = ? AND seq = ? AND form = ?")) {
                for (int i = 0; i < typeChecks.size(); i++) {
                    CheckDef chk = typeChecks.get(i);
                    if (chk.form() == CheckForm.EXPRESSION) {
                        ps.setString(1, chk.content());
                        ps.setLong(2, versionId);
                        ps.setInt(3, i + 1);
                        ps.setString(4, DbCodes.FORM_EXPRESSION);
                        ps.executeUpdate();
                    }
                }
            }
        }

        List<FieldDef> fields = lockedDef.fields();
        boolean hasFieldExprCheck = false;
        for (FieldDef f : fields) {
            for (CheckDef fc : f.fieldChecks()) {
                if (fc.form() == CheckForm.EXPRESSION) {
                    hasFieldExprCheck = true;
                    break;
                }
            }
            if (hasFieldExprCheck) {
                break;
            }
        }
        if (hasFieldExprCheck) {
            Map<Integer, Long> fieldIdBySeq = loadFieldIdsBySeq(conn, versionId);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE type_field_check SET content = ? WHERE field_id = ? AND seq = ? AND form = ?")) {
                for (int i = 0; i < fields.size(); i++) {
                    List<CheckDef> fieldChecks = fields.get(i).fieldChecks();
                    if (fieldChecks.isEmpty()) {
                        continue;
                    }
                    Long fieldId = fieldIdBySeq.get(i + 1);
                    if (fieldId == null) {
                        throw new IllegalStateException("未找到 version_id=" + versionId + ", seq=" + (i + 1) + " 的字段行");
                    }
                    for (int j = 0; j < fieldChecks.size(); j++) {
                        CheckDef fc = fieldChecks.get(j);
                        if (fc.form() == CheckForm.EXPRESSION) {
                            ps.setString(1, fc.content());
                            ps.setLong(2, fieldId);
                            ps.setInt(3, j + 1);
                            ps.setString(4, DbCodes.FORM_EXPRESSION);
                            ps.executeUpdate();
                        }
                    }
                }
            }
        }
    }

    /**
     * 按 docs/design/db-schema.md 二、5 第 4 条：把设计置为已定稿并记录定稿时间。
     */
    public static void markDesignFinalized(Connection conn, long designId, Timestamp finalizedAt) throws SQLException {
        Objects.requireNonNull(finalizedAt, "finalizedAt");
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE type_design SET status = ?, finalized_at = ? WHERE id = ?")) {
            ps.setString(1, DbCodes.DESIGN_FINALIZED);
            ps.setTimestamp(2, finalizedAt);
            ps.setLong(3, designId);
            ps.executeUpdate();
        }
    }

    /**
     * 将已定稿版本标为不再推荐（幂等）；按版本主键更新，存在即返回 {@code true}，不存在返回 {@code false}。
     */
    public static boolean markVersionDeprecated(Connection conn, String fullName, int versionNo) throws SQLException {
        String findSql = "SELECT v.id FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ? AND v.version_no = ?";
        long versionId;
        try (PreparedStatement ps = conn.prepareStatement(findSql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            ps.setInt(3, versionNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                versionId = rs.getLong(1);
            }
        }
        TableSqlSupport.executeById(conn, "UPDATE type_version SET deprecated = 1 WHERE id = ?", versionId);
        return true;
    }

    private static Map<Integer, Long> loadFieldIdsBySeq(Connection conn, long versionId) throws SQLException {
        Map<Integer, Long> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT seq, id FROM type_field WHERE version_id = ?")) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getInt(1), rs.getLong(2));
                }
            }
        }
        return map;
    }
}
