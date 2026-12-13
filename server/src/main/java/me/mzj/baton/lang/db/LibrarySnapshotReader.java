package me.mzj.baton.lang.db;

import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 从库表读出类型库的完整状态（已定稿版本、设计、设计内草稿、级联原因），经外键按表还原，
 * 供测试底座与验证台核对“操作前后的库状态”。不含内置类型。
 * <p>
 * 顺序：已定稿版本按版本主键（调用方比较时再按（类型全名，版本号）排序）；设计按 {@code type_design.id}；
 * 设计内草稿按 {@code package_seq}；级联原因按 {@code type_version_cause.seq}。
 */
public final class LibrarySnapshotReader {

    /** 设计内的一份草稿；{@code causes} 仅级联草稿非空。 */
    public record DraftSnapshot(String fullName, int packageSeq, CompositeTypeDef definition,
                                List<StaticTypeRef> causes) {
    }

    /** 一个设计及其草稿；{@code status} 为 {@link DbCodes} 的 OPEN / FINALIZED / ABANDONED。 */
    public record DesignSnapshot(String name, String description, String status, List<DraftSnapshot> drafts) {
    }

    public record LibrarySnapshot(List<FinalizedEntrySpec> finalized, List<DesignSnapshot> designs) {
    }

    private LibrarySnapshotReader() {
    }

    public static LibrarySnapshot read(Connection conn) throws SQLException {
        List<Long> finalizedIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM type_version WHERE status = ? ORDER BY id ASC")) {
            ps.setString(1, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    finalizedIds.add(rs.getLong(1));
                }
            }
        }
        List<FinalizedEntrySpec> finalized = new ArrayList<>(finalizedIds.size());
        for (long id : finalizedIds) {
            finalized.add(TypeLibraryRowReader.readFinalizedEntrySpec(conn, id));
        }

        List<DraftTableOps.DesignRecord> records = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name, description, status FROM type_design ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                records.add(new DraftTableOps.DesignRecord(
                        rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
        }
        List<DesignSnapshot> designs = new ArrayList<>(records.size());
        for (DraftTableOps.DesignRecord record : records) {
            List<DraftSnapshot> drafts = new ArrayList<>();
            for (DraftTableOps.DraftRecord draft : DraftTableOps.listDrafts(conn, record.id())) {
                CompositeTypeDef def = TypeLibraryRowReader.readDraftDefinition(
                        conn, draft.versionId(), draft.fullName());
                drafts.add(new DraftSnapshot(
                        draft.fullName(),
                        draft.packageSeq(),
                        def,
                        TypeLibraryRowReader.readVersionCauses(conn, draft.versionId())));
            }
            designs.add(new DesignSnapshot(record.name(), record.description(), record.status(), List.copyOf(drafts)));
        }
        return new LibrarySnapshot(List.copyOf(finalized), List.copyOf(designs));
    }
}
