package me.mzj.baton.lang.db;

import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 类型库只读关系查询（计划 2.8，纯 JDBC，零 Spring 依赖）：
 * <ul>
 *   <li>定义还原继续委托同包 {@link TypeLibraryRowReader}，保持“表 ↔ 模型”映射只有一份；</li>
 *   <li>V2 范围内的类型引用查询直接基于落库时维护好的四处外键关系表（{@code type_param}、{@code type_field}、
 *       {@code type_check -> type_literal_ref}、{@code type_field -> type_field_check -> type_literal_ref}，
 *       不含 {@code arg_id} 传参字面量与内置类型）；</li>
 *   <li>定稿时间 {@code finalized_at} 直接按 {@link LocalDateTime} 读取库中存储的 {@code DATETIME} 字面值并原样格式化为
 *       {@code yyyy-MM-dd'T'HH:mm:ss}，不做任何时区换算。</li>
 * </ul>
 */
public final class TypeLibraryReadQueries {

    public static final String CATEGORY_FINALIZED = "已定稿";
    public static final String CATEGORY_DRAFT_ONLY = "只有草稿";
    public static final String CATEGORY_BUILTIN = "内置";

    private static final DateTimeFormatter STORED_DATETIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /**
     * 单个版本或草稿行（{@code src_version_id}）在 V2 范围内的全部类型引用外键并集：
     * 参数类型、自己存值的非动态字段类型、类型校验与字段校验表达式中的类型字面量（不含 {@code arg_id}）。
     */
    private static final String V2_REF_UNION_SQL =
            "SELECT p.version_id AS src_version_id, "
                    + "p.type_ref_kind AS ref_kind, "
                    + "p.type_version_ref_id AS ref_version_id, "
                    + "p.type_def_ref_id AS ref_type_def_id "
                    + "FROM type_param p "
                    + "UNION ALL "
                    + "SELECT f.version_id AS src_version_id, "
                    + "f.type_ref_kind AS ref_kind, "
                    + "f.type_version_ref_id AS ref_version_id, "
                    + "f.type_def_ref_id AS ref_type_def_id "
                    + "FROM type_field f "
                    + "WHERE f.value_mode = 'TYPE' AND f.type_ref_kind IN ('VERSION', 'DRAFT') "
                    + "UNION ALL "
                    + "SELECT tc.version_id AS src_version_id, "
                    + "lr.ref_kind AS ref_kind, "
                    + "lr.type_version_ref_id AS ref_version_id, "
                    + "lr.type_def_ref_id AS ref_type_def_id "
                    + "FROM type_literal_ref lr "
                    + "JOIN type_check tc ON tc.id = lr.check_id "
                    + "UNION ALL "
                    + "SELECT f2.version_id AS src_version_id, "
                    + "lr.ref_kind AS ref_kind, "
                    + "lr.type_version_ref_id AS ref_version_id, "
                    + "lr.type_def_ref_id AS ref_type_def_id "
                    + "FROM type_literal_ref lr "
                    + "JOIN type_field_check fc ON fc.id = lr.field_check_id "
                    + "JOIN type_field f2 ON f2.id = fc.field_id";

    public record VersionHistoryRow(FinalizedEntrySpec spec, String finalizedAt) {
        public VersionHistoryRow {
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(finalizedAt, "finalizedAt");
        }
    }

    public record TypeSummaryRow(
            String identifier,
            String name,
            String description,
            String category,
            Integer latestVersion,
            boolean hasDraft,
            String draftDesign,
            boolean deprecated,
            boolean outdated
    ) {
    }

    public record FinalizedHeader(
            long versionId,
            int versionNo,
            String finalizedAt,
            String upgradeReason,
            List<StaticTypeRef> causes,
            boolean deprecated,
            boolean outdated
    ) {
        public FinalizedHeader {
            Objects.requireNonNull(finalizedAt, "finalizedAt");
            Objects.requireNonNull(upgradeReason, "upgradeReason");
            causes = causes == null ? List.of() : List.copyOf(causes);
        }
    }

    public record OpenDraftHeader(
            long versionId,
            long designId,
            String designName,
            String designDescription,
            List<StaticTypeRef> cascadeCauses
    ) {
        public OpenDraftHeader {
            Objects.requireNonNull(designName, "designName");
            cascadeCauses = cascadeCauses == null ? List.of() : List.copyOf(cascadeCauses);
        }
    }

    public record StaticTypeOverview(
            String fullName,
            List<FinalizedHeader> finalizedVersions,
            Optional<OpenDraftHeader> openDraft
    ) {
        public boolean existsInLibrary() {
            return !finalizedVersions.isEmpty() || openDraft.isPresent();
        }

        public Optional<FinalizedHeader> latestFinalized() {
            return finalizedVersions.isEmpty()
                    ? Optional.empty()
                    : Optional.of(finalizedVersions.get(finalizedVersions.size() - 1));
        }

        public Optional<FinalizedHeader> findVersion(int versionNo) {
            for (FinalizedHeader h : finalizedVersions) {
                if (h.versionNo() == versionNo) {
                    return Optional.of(h);
                }
            }
            return Optional.empty();
        }
    }

    public record DependencyRow(
            String target,
            String identifier,
            Integer version,
            String name,
            Integer latestVersion,
            boolean outdated,
            boolean exists,
            boolean hasDraft
    ) {
    }

    public record FinalizedDependentRow(
            String identifier,
            String name,
            int latestVersion,
            int referencedVersion,
            boolean outdated
    ) {
    }

    public record DraftDependentRow(
            String identifier,
            String name,
            String design
    ) {
    }

    public record DependentsRows(
            List<FinalizedDependentRow> finalized,
            List<DraftDependentRow> drafts
    ) {
    }

    private record LatestFinalInfo(
            long versionId,
            int versionNo,
            String name,
            String description,
            boolean deprecated
    ) {
    }

    private record OpenDraftInfo(
            long designId,
            String designName,
            String name,
            String description
    ) {
    }

    private record DependencyKey(String identifier, Integer version) implements Comparable<DependencyKey> {
        @Override
        public int compareTo(DependencyKey other) {
            int byId = this.identifier.compareTo(other.identifier);
            if (byId != 0) {
                return byId;
            }
            if (this.version == null && other.version == null) {
                return 0;
            }
            if (this.version == null) {
                return -1;
            }
            if (other.version == null) {
                return 1;
            }
            return Integer.compare(this.version, other.version);
        }
    }

    private TypeLibraryReadQueries() {
    }

    /**
     * 读取某个静态类型的全部已定稿版本（按版本号升序）及其库中存储的 {@code finalized_at}。
     */
    public static List<VersionHistoryRow> queryVersionHistory(Connection conn, String fullName) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(fullName, "fullName");
        String sql = "SELECT v.id, v.finalized_at "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ? "
                + "ORDER BY v.version_no ASC";
        List<Long> versionIds = new ArrayList<>();
        List<String> finalizedAts = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    versionIds.add(rs.getLong(1));
                    finalizedAts.add(formatStoredDateTime(rs, 2));
                }
            }
        }
        if (versionIds.isEmpty()) {
            return List.of();
        }
        List<VersionHistoryRow> out = new ArrayList<>(versionIds.size());
        for (int i = 0; i < versionIds.size(); i++) {
            FinalizedEntrySpec spec = TypeLibraryRowReader.readFinalizedEntrySpec(conn, versionIds.get(i));
            out.add(new VersionHistoryRow(spec, finalizedAts.get(i)));
        }
        return List.copyOf(out);
    }

    /**
     * 查询类型总表：静态类型（已定稿 + 只有草稿，排除无版本且无草稿的 {@code type_def} 空壳行）按全名字典序升序排列在前，
     * 14 个内置类型按内置包 {@code package_seq} 升序排列在后。
     */
    public static List<TypeSummaryRow> queryTypeSummaries(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");

        Map<String, LatestFinalInfo> latestFinalByType = queryAllLatestFinalInfos(conn);
        Set<Long> outdatedVersionIds = queryOutdatedFinalizedVersionIds(conn);
        Map<String, OpenDraftInfo> openDraftByType = queryAllOpenDraftInfos(conn);

        TreeMap<String, TypeSummaryRow> staticRows = new TreeMap<>();
        for (Map.Entry<String, LatestFinalInfo> e : latestFinalByType.entrySet()) {
            String ident = e.getKey();
            LatestFinalInfo fin = e.getValue();
            OpenDraftInfo draft = openDraftByType.get(ident);
            staticRows.put(ident, new TypeSummaryRow(
                    ident,
                    fin.name(),
                    fin.description(),
                    CATEGORY_FINALIZED,
                    fin.versionNo(),
                    draft != null,
                    draft != null ? draft.designName() : null,
                    fin.deprecated(),
                    outdatedVersionIds.contains(fin.versionId())
            ));
        }
        for (Map.Entry<String, OpenDraftInfo> e : openDraftByType.entrySet()) {
            String ident = e.getKey();
            if (staticRows.containsKey(ident)) {
                continue;
            }
            OpenDraftInfo draft = e.getValue();
            staticRows.put(ident, new TypeSummaryRow(
                    ident,
                    draft.name(),
                    draft.description(),
                    CATEGORY_DRAFT_ONLY,
                    null,
                    true,
                    draft.designName(),
                    false,
                    false
            ));
        }

        List<TypeSummaryRow> result = new ArrayList<>(staticRows.size() + 16);
        result.addAll(staticRows.values());

        String builtinSql = "SELECT d.full_name, v.name, v.description "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.status = ? "
                + "ORDER BY v.package_seq ASC";
        try (PreparedStatement ps = conn.prepareStatement(builtinSql)) {
            ps.setString(1, DbCodes.STATUS_BUILTIN);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new TypeSummaryRow(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getString(3),
                            CATEGORY_BUILTIN,
                            null,
                            false,
                            null,
                            false,
                            false
                    ));
                }
            }
        }
        return List.copyOf(result);
    }

    public static Optional<CatalogEntry.BuiltinEntry> findBuiltin(Connection conn, BuiltinTypeRef ref)
            throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(ref, "ref");
        return TypeLibraryRowReader.findBuiltin(conn, ref);
    }

    /**
     * 读取单个静态类型的全部已定稿版本表头与当前进行中草稿表头（若有）。
     */
    public static StaticTypeOverview queryStaticTypeOverview(Connection conn, String fullName) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(fullName, "fullName");

        Set<Long> outdatedVersionIds = queryOutdatedFinalizedVersionIdsForType(conn, fullName);

        String finalSql = "SELECT v.id, v.version_no, v.finalized_at, v.upgrade_reason, v.deprecated "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE d.full_name = ? AND v.status = ? "
                + "ORDER BY v.version_no ASC";
        List<FinalizedHeader> finals = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(finalSql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long vid = rs.getLong(1);
                    int verNo = rs.getInt(2);
                    String finalizedAt = formatStoredDateTime(rs, 3);
                    String reasonCode = rs.getString(4);
                    boolean deprecated = rs.getInt(5) != 0;
                    String reasonLabel = DbCodes.fromUpgradeReasonCode(reasonCode);
                    List<StaticTypeRef> causes = DbCodes.UPGRADE_CASCADE.equals(reasonCode)
                            ? TypeLibraryRowReader.readVersionCauses(conn, vid)
                            : List.of();
                    finals.add(new FinalizedHeader(
                            vid,
                            verNo,
                            finalizedAt,
                            reasonLabel,
                            causes,
                            deprecated,
                            outdatedVersionIds.contains(vid)
                    ));
                }
            }
        }

        String draftSql = "SELECT v.id, g.id, g.name, g.description "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "JOIN type_design g ON g.id = v.design_id "
                + "WHERE d.full_name = ? AND v.status = ? AND g.status = ?";
        Optional<OpenDraftHeader> openDraft = Optional.empty();
        try (PreparedStatement ps = conn.prepareStatement(draftSql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            ps.setString(3, DbCodes.DESIGN_OPEN);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long draftVid = rs.getLong(1);
                    long designId = rs.getLong(2);
                    String designName = rs.getString(3);
                    String designDesc = rs.getString(4);
                    List<StaticTypeRef> causes = TypeLibraryRowReader.readVersionCauses(conn, draftVid);
                    openDraft = Optional.of(new OpenDraftHeader(draftVid, designId, designName, designDesc, causes));
                }
            }
        }

        return new StaticTypeOverview(fullName, List.copyOf(finals), openDraft);
    }

    public static CompositeTypeDef readFinalizedDefinition(Connection conn, long versionId) throws SQLException {
        return TypeLibraryRowReader.readFinalizedEntrySpec(conn, versionId).entry().definition();
    }

    public static CompositeTypeDef readDraftDefinition(Connection conn, long versionId, String fullName)
            throws SQLException {
        return TypeLibraryRowReader.readDraftDefinition(conn, versionId, fullName);
    }

    /**
     * 查询给定版本行或草稿行（{@code srcVersionId}）在 V2 范围内直接引用的静态类型（不含内置类型和动态类型）。
     */
    public static List<DependencyRow> queryDirectStaticDependencies(
            Connection conn,
            long srcVersionId,
            Long srcOpenDesignId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Map<String, LatestFinalInfo> latestFinalByType = queryAllLatestFinalInfos(conn);
        Map<String, OpenDraftInfo> openDraftByType = queryAllOpenDraftInfos(conn);

        String sql = "SELECT r.ref_kind, "
                + "rv_d.full_name AS ver_full_name, rv.version_no AS ver_no, rv.name AS ver_name, "
                + "dd.full_name AS draft_full_name "
                + "FROM (" + V2_REF_UNION_SQL + ") r "
                + "LEFT JOIN type_version rv ON rv.id = r.ref_version_id "
                + "LEFT JOIN type_def rv_d ON rv_d.id = rv.type_id "
                + "LEFT JOIN type_def dd ON dd.id = r.ref_type_def_id "
                + "WHERE r.src_version_id = ? "
                + "AND ((r.ref_kind = 'VERSION' AND rv_d.kind = ?) "
                + "  OR (r.ref_kind = 'DRAFT' AND dd.kind = ?))";

        TreeMap<DependencyKey, DependencyRow> byKey = new TreeMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, srcVersionId);
            ps.setString(2, DbCodes.KIND_STATIC);
            ps.setString(3, DbCodes.KIND_STATIC);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String refKind = rs.getString(1);
                    if (DbCodes.REF_KIND_VERSION.equals(refKind)) {
                        String ident = rs.getString(2);
                        int verNo = rs.getInt(3);
                        String verName = rs.getString(4);
                        DependencyKey key = new DependencyKey(ident, verNo);
                        if (!byKey.containsKey(key)) {
                            LatestFinalInfo latest = latestFinalByType.get(ident);
                            Integer latestVer = latest != null ? latest.versionNo() : verNo;
                            boolean targetHasDraft = openDraftByType.containsKey(ident);
                            byKey.put(key, new DependencyRow(
                                    ident + "@" + verNo,
                                    ident,
                                    verNo,
                                    verName,
                                    latestVer,
                                    verNo < latestVer,
                                    true,
                                    targetHasDraft
                            ));
                        }
                    } else if (DbCodes.REF_KIND_DRAFT.equals(refKind)) {
                        String ident = rs.getString(5);
                        DependencyKey key = new DependencyKey(ident, null);
                        if (!byKey.containsKey(key)) {
                            LatestFinalInfo latest = latestFinalByType.get(ident);
                            OpenDraftInfo draft = openDraftByType.get(ident);
                            boolean exists = latest != null || draft != null;
                            Integer latestVer = latest != null ? latest.versionNo() : null;
                            String displayName = null;
                            if (draft != null && srcOpenDesignId != null && draft.designId() == srcOpenDesignId) {
                                displayName = draft.name();
                            } else if (latest != null) {
                                displayName = latest.name();
                            } else if (draft != null) {
                                displayName = draft.name();
                            }
                            byKey.put(key, new DependencyRow(
                                    ident,
                                    ident,
                                    null,
                                    displayName,
                                    latestVer,
                                    false,
                                    exists,
                                    draft != null
                            ));
                        }
                    }
                }
            }
        }
        return List.copyOf(byKey.values());
    }

    /**
     * 查询某个静态类型（{@code targetFullName}）的两组被依赖列表：
     * (a) 最新已定稿版本中 V2 记下的引用包含本类型的已定稿类型；
     * (b) 进行中设计里 V2 范围内引用了本类型（带版本或不带版本都算）的草稿。
     */
    public static DependentsRows queryDirectDependents(
            Connection conn,
            String targetFullName,
            Integer targetLatestVersion
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(targetFullName, "targetFullName");

        List<FinalizedDependentRow> finalized = new ArrayList<>();
        if (targetLatestVersion != null) {
            String finSql = "SELECT u_d.full_name, u_v.name, u_v.version_no, MIN(t_v.version_no) AS ref_ver "
                    + "FROM (" + V2_REF_UNION_SQL + ") r "
                    + "JOIN type_version u_v ON u_v.id = r.src_version_id "
                    + "JOIN type_def u_d ON u_d.id = u_v.type_id "
                    + "JOIN type_version t_v ON t_v.id = r.ref_version_id "
                    + "JOIN type_def t_d ON t_d.id = t_v.type_id "
                    + "WHERE r.ref_kind = 'VERSION' "
                    + "AND u_d.kind = ? AND u_v.status = ? "
                    + "AND NOT EXISTS ("
                    + "    SELECT 1 FROM type_version u_v2 "
                    + "    WHERE u_v2.type_id = u_v.type_id AND u_v2.status = ? AND u_v2.version_no > u_v.version_no"
                    + ") "
                    + "AND t_d.full_name = ? "
                    + "GROUP BY u_d.full_name, u_v.name, u_v.version_no "
                    + "ORDER BY u_d.full_name ASC";
            try (PreparedStatement ps = conn.prepareStatement(finSql)) {
                ps.setString(1, DbCodes.KIND_STATIC);
                ps.setString(2, DbCodes.STATUS_FINAL);
                ps.setString(3, DbCodes.STATUS_FINAL);
                ps.setString(4, targetFullName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String uIdent = rs.getString(1);
                        String uName = rs.getString(2);
                        int uLatestVer = rs.getInt(3);
                        int refVer = rs.getInt(4);
                        finalized.add(new FinalizedDependentRow(
                                uIdent,
                                uName,
                                uLatestVer,
                                refVer,
                                refVer < targetLatestVersion
                        ));
                    }
                }
            }
        }

        String draftSql = "SELECT DISTINCT u_d.full_name, u_v.name, g.name "
                + "FROM (" + V2_REF_UNION_SQL + ") r "
                + "JOIN type_version u_v ON u_v.id = r.src_version_id "
                + "JOIN type_def u_d ON u_d.id = u_v.type_id "
                + "JOIN type_design g ON g.id = u_v.design_id "
                + "LEFT JOIN type_version t_v ON t_v.id = r.ref_version_id "
                + "LEFT JOIN type_def t_vd ON t_vd.id = t_v.type_id "
                + "LEFT JOIN type_def t_dd ON t_dd.id = r.ref_type_def_id "
                + "WHERE u_d.kind = ? AND u_v.status = ? AND g.status = ? "
                + "AND ((r.ref_kind = 'VERSION' AND t_vd.full_name = ?) "
                + "  OR (r.ref_kind = 'DRAFT' AND t_dd.full_name = ?)) "
                + "ORDER BY u_d.full_name ASC";
        List<DraftDependentRow> drafts = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(draftSql)) {
            ps.setString(1, DbCodes.KIND_STATIC);
            ps.setString(2, DbCodes.STATUS_DRAFT);
            ps.setString(3, DbCodes.DESIGN_OPEN);
            ps.setString(4, targetFullName);
            ps.setString(5, targetFullName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    drafts.add(new DraftDependentRow(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getString(3)
                    ));
                }
            }
        }

        return new DependentsRows(List.copyOf(finalized), List.copyOf(drafts));
    }

    // ==================== 内部辅助 ====================

    static String formatStoredDateTime(ResultSet rs, int columnIndex) throws SQLException {
        LocalDateTime ldt = rs.getObject(columnIndex, LocalDateTime.class);
        if (ldt == null) {
            throw new IllegalStateException("已定稿版本的 finalized_at 不能为空");
        }
        return ldt.truncatedTo(ChronoUnit.SECONDS).format(STORED_DATETIME_FMT);
    }

    private static Map<String, LatestFinalInfo> queryAllLatestFinalInfos(Connection conn) throws SQLException {
        String sql = "SELECT d.full_name, v.id, v.version_no, v.name, v.description, v.deprecated "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "WHERE v.status = ? "
                + "AND NOT EXISTS ("
                + "    SELECT 1 FROM type_version v2 "
                + "    WHERE v2.type_id = v.type_id AND v2.status = ? AND v2.version_no > v.version_no"
                + ")";
        Map<String, LatestFinalInfo> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_FINAL);
            ps.setString(2, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getString(1), new LatestFinalInfo(
                            rs.getLong(2),
                            rs.getInt(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getInt(6) != 0
                    ));
                }
            }
        }
        return map;
    }

    private static Map<String, OpenDraftInfo> queryAllOpenDraftInfos(Connection conn) throws SQLException {
        String sql = "SELECT d.full_name, g.id, g.name, v.name, v.description "
                + "FROM type_version v "
                + "JOIN type_def d ON d.id = v.type_id "
                + "JOIN type_design g ON g.id = v.design_id "
                + "WHERE v.status = ? AND g.status = ?";
        Map<String, OpenDraftInfo> map = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_DRAFT);
            ps.setString(2, DbCodes.DESIGN_OPEN);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getString(1), new OpenDraftInfo(
                            rs.getLong(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5)
                    ));
                }
            }
        }
        return map;
    }

    private static Set<Long> queryOutdatedFinalizedVersionIds(Connection conn) throws SQLException {
        String sql = "SELECT DISTINCT r.src_version_id "
                + "FROM (" + V2_REF_UNION_SQL + ") r "
                + "JOIN type_version src_v ON src_v.id = r.src_version_id "
                + "JOIN type_version ref_v ON ref_v.id = r.ref_version_id "
                + "JOIN type_def ref_d ON ref_d.id = ref_v.type_id "
                + "WHERE src_v.status = ? AND r.ref_kind = 'VERSION' AND ref_d.kind = ? "
                + "AND EXISTS ("
                + "    SELECT 1 FROM type_version newer_v "
                + "    WHERE newer_v.type_id = ref_v.type_id "
                + "    AND newer_v.status = ? AND newer_v.version_no > ref_v.version_no"
                + ")";
        Set<Long> ids = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DbCodes.STATUS_FINAL);
            ps.setString(2, DbCodes.KIND_STATIC);
            ps.setString(3, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }

    private static Set<Long> queryOutdatedFinalizedVersionIdsForType(Connection conn, String fullName)
            throws SQLException {
        String sql = "SELECT DISTINCT r.src_version_id "
                + "FROM (" + V2_REF_UNION_SQL + ") r "
                + "JOIN type_version src_v ON src_v.id = r.src_version_id "
                + "JOIN type_def src_d ON src_d.id = src_v.type_id "
                + "JOIN type_version ref_v ON ref_v.id = r.ref_version_id "
                + "JOIN type_def ref_d ON ref_d.id = ref_v.type_id "
                + "WHERE src_d.full_name = ? AND src_v.status = ? "
                + "AND r.ref_kind = 'VERSION' AND ref_d.kind = ? "
                + "AND EXISTS ("
                + "    SELECT 1 FROM type_version newer_v "
                + "    WHERE newer_v.type_id = ref_v.type_id "
                + "    AND newer_v.status = ? AND newer_v.version_no > ref_v.version_no"
                + ")";
        Set<Long> ids = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fullName);
            ps.setString(2, DbCodes.STATUS_FINAL);
            ps.setString(3, DbCodes.KIND_STATIC);
            ps.setString(4, DbCodes.STATUS_FINAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }
}
