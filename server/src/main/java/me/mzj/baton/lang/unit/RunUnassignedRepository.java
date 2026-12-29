package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot.UnassignedStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * {@code run_unassigned} 未归属素材片段表的纯 JDBC 同连接数据访问组件（规范 {@code 五、14}，原则 {@code R1}、{@code R3}、{@code R7}）：
 * <ul>
 *   <li>全程在调用方显式传入的同一事务 {@link Connection} 上执行，不自行开启或提交事务；</li>
 *   <li>支持同连接插入、按实例 {@code (material_doc_id, start_pos, end_pos)} 区间去重与最大 {@code seq} 查询；</li>
 *   <li>支持将 {@code PENDING} 记录更新为 {@code ELIMINATED}（前置校验 {@code eliminated_by_field_ident} 列宽 {@code <= 64}，超限抛 {@link UnitErrorCode#STORAGE_CONFLICT}）或 {@code REPORTED}；</li>
 *   <li>支持按 {@code run_unassigned.id ASC} 确定性顺序查询全库、单次执行全量或指定子树内的未归属记录。</li>
 * </ul>
 */
public final class RunUnassignedRepository {

    public static final int MAX_STATUS_LENGTH = 16;
    public static final int MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH = 64;

    private static final int IN_CLAUSE_CHUNK_SIZE = 400;

    private static final String INSERT_SQL = """
            INSERT INTO run_unassigned (
                execution_id,
                instance_id,
                seq,
                material_doc_id,
                start_pos,
                end_pos,
                status,
                eliminated,
                eliminated_by_instance_id,
                eliminated_by_field_ident,
                reported_problem_id
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_INSTANCE_RANGES_SQL = """
            SELECT seq,
                   material_doc_id,
                   start_pos,
                   end_pos
            FROM run_unassigned
            WHERE instance_id = ?
            ORDER BY seq ASC
            """;

    private static final String UPDATE_ELIMINATED_SQL = """
            UPDATE run_unassigned
            SET status = 'ELIMINATED',
                eliminated = 1,
                eliminated_by_instance_id = ?,
                eliminated_by_field_ident = ?,
                reported_problem_id = NULL
            WHERE id = ?
              AND status = 'PENDING'
            """;

    private static final String UPDATE_REPORTED_SQL = """
            UPDATE run_unassigned
            SET status = 'REPORTED',
                eliminated = 0,
                eliminated_by_instance_id = NULL,
                eliminated_by_field_ident = NULL,
                reported_problem_id = ?
            WHERE id = ?
              AND status = 'PENDING'
            """;

    private static final String SELECT_JOIN_PROJECTION = """
            SELECT u.id,
                   u.execution_id,
                   e.ident AS execution_ident,
                   u.instance_id,
                   i.ident AS instance_ident,
                   u.seq,
                   u.material_doc_id,
                   d.doc_no,
                   u.start_pos,
                   u.end_pos,
                   u.status,
                   u.eliminated,
                   u.eliminated_by_instance_id,
                   ei.ident AS eliminated_by_instance_ident,
                   u.eliminated_by_field_ident,
                   u.reported_problem_id,
                   p.problem_no AS reported_problem_no
            FROM run_unassigned u
            JOIN run_execution e ON e.id = u.execution_id
            JOIN run_instance i ON i.id = u.instance_id
            JOIN run_material_doc d ON d.id = u.material_doc_id
            LEFT JOIN run_instance ei ON ei.id = u.eliminated_by_instance_id
            LEFT JOIN run_problem p ON p.id = u.reported_problem_id
            """;

    private static final String SELECT_ALL_ORDERED_SQL =
            SELECT_JOIN_PROJECTION + " ORDER BY u.id ASC";

    private static final String SELECT_BY_EXECUTION_ORDERED_SQL =
            SELECT_JOIN_PROJECTION + " WHERE u.execution_id = ? ORDER BY u.id ASC";

    private RunUnassignedRepository() {
    }

    /**
     * 单个实例内用于幂等去重的素材闭区间键 {@code (material_doc_id, start_pos, end_pos)}。
     */
    public record MaterialRangeKey(long materialDocRowId, int startPos, int endPos) {
        public MaterialRangeKey {
            if (startPos < 1 || endPos < startPos) {
                throw new IllegalArgumentException("非法的素材片段区间: " + startPos + "~" + endPos);
            }
        }
    }

    /**
     * 单个实例当前在 {@code run_unassigned} 中已持久化的最大 {@code seq}（无记录时为 {@code 0}）与既有区间集合。
     */
    public record InstanceRangeIndex(int maxSeq, Set<MaterialRangeKey> existingRanges) {
        public InstanceRangeIndex {
            if (maxSeq < 0) {
                throw new IllegalArgumentException("maxSeq 不能为负数: " + maxSeq);
            }
            existingRanges = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(existingRanges, "existingRanges")
            ));
        }
    }

    /**
     * 携带物理主键与关联行主键的 {@code run_unassigned} 行视图（供同连接双向消去与根守卫上报定位更新）。
     */
    public record StoredUnassignedRow(
            long rowId,
            long executionRowId,
            long instanceRowId,
            long materialDocRowId,
            Long eliminatedByInstanceRowId,
            Long reportedProblemRowId,
            UnassignedRowSnapshot snapshot
    ) {
        public StoredUnassignedRow {
            Objects.requireNonNull(snapshot, "snapshot");
        }
    }

    /**
     * 查询指定实例已有的 {@code (material_doc_id, start_pos, end_pos)} 集合与最大 {@code seq}（无记录时 {@code maxSeq == 0}）。
     */
    public static InstanceRangeIndex queryInstanceRangeIndex(
            Connection conn,
            long instanceRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        int maxSeq = 0;
        Set<MaterialRangeKey> ranges = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_INSTANCE_RANGES_SQL)) {
            ps.setLong(1, instanceRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int seq = rs.getInt("seq");
                    if (seq > maxSeq) {
                        maxSeq = seq;
                    }
                    ranges.add(new MaterialRangeKey(
                            rs.getLong("material_doc_id"),
                            rs.getInt("start_pos"),
                            rs.getInt("end_pos")
                    ));
                }
            }
        }
        return new InstanceRangeIndex(maxSeq, ranges);
    }

    /**
     * 在同一连接插入一条初始 {@code PENDING}（{@code "待汇总"}）未归属记录，返回自增主键 {@code id}。
     */
    public static long insertPending(
            Connection conn,
            long executionRowId,
            long instanceRowId,
            int seq,
            long materialDocRowId,
            int startPos,
            int endPos
    ) throws SQLException {
        return insertRow(
                conn,
                executionRowId,
                instanceRowId,
                seq,
                materialDocRowId,
                startPos,
                endPos,
                UnassignedStatus.PENDING,
                null,
                null,
                null
        );
    }

    /**
     * 按实例 {@code (material_doc_id, start_pos, end_pos)} 幂等去重插入 {@code PENDING} 记录：
     * 若该实例下已存在相同区间则跳过并返回 {@code -1L}；否则按 {@code maxSeq + 1} 插入并返回新行 {@code id}。
     */
    public static long insertPendingIfAbsent(
            Connection conn,
            long executionRowId,
            long instanceRowId,
            long materialDocRowId,
            int startPos,
            int endPos
    ) throws SQLException {
        InstanceRangeIndex idx = queryInstanceRangeIndex(conn, instanceRowId);
        MaterialRangeKey key = new MaterialRangeKey(materialDocRowId, startPos, endPos);
        if (idx.existingRanges().contains(key)) {
            return -1L;
        }
        return insertPending(
                conn,
                executionRowId,
                instanceRowId,
                idx.maxSeq() + 1,
                materialDocRowId,
                startPos,
                endPos
        );
    }

    /**
     * 在同一连接插入完整三态之一的 {@code run_unassigned} 记录（供运行期及第 C 级前置状态预置器共用），返回自增主键 {@code id}。
     */
    public static long insertRow(
            Connection conn,
            long executionRowId,
            long instanceRowId,
            int seq,
            long materialDocRowId,
            int startPos,
            int endPos,
            UnassignedStatus status,
            Long eliminatedByInstanceRowId,
            String eliminatedByFieldIdent,
            Long reportedProblemRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(status, "status");
        if (seq < 1) {
            throw new IllegalArgumentException("seq 必须 >= 1: " + seq);
        }
        if (startPos < 1 || endPos < startPos) {
            throw new IllegalArgumentException("非法的片段区间: " + startPos + "~" + endPos);
        }
        switch (status) {
            case PENDING -> {
                if (eliminatedByInstanceRowId != null
                        || eliminatedByFieldIdent != null
                        || reportedProblemRowId != null) {
                    throw new IllegalArgumentException("PENDING 状态不得携带消去或上报关联列");
                }
            }
            case ELIMINATED -> {
                if (eliminatedByInstanceRowId == null
                        || eliminatedByFieldIdent == null
                        || eliminatedByFieldIdent.isBlank()
                        || reportedProblemRowId != null) {
                    throw new IllegalArgumentException("ELIMINATED 状态必须携带非空消去实例与字段且不含上报问题");
                }
                if (eliminatedByFieldIdent.length() > MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH) {
                    throw UnitException.precheck(
                            UnitErrorCode.STORAGE_CONFLICT,
                            "eliminated_by_field_ident 超过列宽上限 "
                                    + MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH + ": " + eliminatedByFieldIdent.length()
                    );
                }
            }
            case REPORTED -> {
                if (reportedProblemRowId == null
                        || eliminatedByInstanceRowId != null
                        || eliminatedByFieldIdent != null) {
                    throw new IllegalArgumentException("REPORTED 状态必须携带非空上报问题且不含消去关联列");
                }
            }
        }

        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, executionRowId);
            ps.setLong(2, instanceRowId);
            ps.setInt(3, seq);
            ps.setLong(4, materialDocRowId);
            ps.setInt(5, startPos);
            ps.setInt(6, endPos);
            ps.setString(7, status.code());
            ps.setInt(8, status.eliminatedFlag() ? 1 : 0);
            if (eliminatedByInstanceRowId != null) {
                ps.setLong(9, eliminatedByInstanceRowId);
            } else {
                ps.setNull(9, Types.BIGINT);
            }
            if (eliminatedByFieldIdent != null) {
                ps.setString(10, eliminatedByFieldIdent);
            } else {
                ps.setNull(10, Types.VARCHAR);
            }
            if (reportedProblemRowId != null) {
                ps.setLong(11, reportedProblemRowId);
            } else {
                ps.setNull(11, Types.BIGINT);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("插入 run_unassigned 未返回自增主键");
                }
                return keys.getLong(1);
            }
        }
    }

    /**
     * 将一条 {@code PENDING} 记录更新为 {@code ELIMINATED}（{@code "已消去"}）。
     * 当 {@code eliminatedByFieldIdent} 长度超过 {@code VARCHAR(64)} 列宽上限时抛出 {@link UnitErrorCode#STORAGE_CONFLICT}。
     */
    public static void markEliminated(
            Connection conn,
            long unassignedRowId,
            long eliminatedByInstanceRowId,
            String eliminatedByFieldIdent
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (eliminatedByFieldIdent == null || eliminatedByFieldIdent.isBlank()) {
            throw new IllegalArgumentException("eliminatedByFieldIdent 不能为空");
        }
        if (eliminatedByFieldIdent.length() > MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "eliminated_by_field_ident 超过列宽上限 "
                            + MAX_ELIMINATED_BY_FIELD_IDENT_LENGTH + ": " + eliminatedByFieldIdent.length()
            );
        }
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_ELIMINATED_SQL)) {
            ps.setLong(1, eliminatedByInstanceRowId);
            ps.setString(2, eliminatedByFieldIdent);
            ps.setLong(3, unassignedRowId);
            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new IllegalStateException(
                        "仅允许将存在的 PENDING 未归属记录流转为 ELIMINATED: id=" + unassignedRowId
                );
            }
        }
    }

    /**
     * 将一条 {@code PENDING} 记录更新为 {@code REPORTED}（{@code "已上报"}）。
     */
    public static void markReported(
            Connection conn,
            long unassignedRowId,
            long reportedProblemRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_REPORTED_SQL)) {
            ps.setLong(1, reportedProblemRowId);
            ps.setLong(2, unassignedRowId);
            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new IllegalStateException(
                        "仅允许将存在的 PENDING 未归属记录流转为 REPORTED: id=" + unassignedRowId
                );
            }
        }
    }

    /**
     * 按 {@code run_unassigned.id ASC} 升序查询全库全部未归属记录快照（供 {@code ReconStateExporter} 使用）。
     */
    public static List<UnassignedRowSnapshot> queryAllSnapshotsOrdered(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<UnassignedRowSnapshot> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_ORDERED_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(readStoredRow(rs).snapshot());
            }
        }
        return List.copyOf(result);
    }

    /**
     * 按 {@code run_unassigned.id ASC} 升序查询指定执行的全部未归属行（含物理主键）。
     */
    public static List<StoredUnassignedRow> queryStoredRowsOfExecutionOrdered(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<StoredUnassignedRow> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_EXECUTION_ORDERED_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(readStoredRow(rs));
                }
            }
        }
        return List.copyOf(result);
    }

    /**
     * 按 {@code run_unassigned.id ASC} 升序查询指定执行的全部未归属记录确定性快照。
     */
    public static List<UnassignedRowSnapshot> querySnapshotsOfExecutionOrdered(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        List<StoredUnassignedRow> stored = queryStoredRowsOfExecutionOrdered(conn, executionRowId);
        List<UnassignedRowSnapshot> result = new ArrayList<>(stored.size());
        for (StoredUnassignedRow row : stored) {
            result.add(row.snapshot());
        }
        return List.copyOf(result);
    }

    /**
     * 按 {@code run_unassigned.id ASC} 升序查询指定执行内归属给定子树实例物理主键集合的未归属行。
     */
    public static List<StoredUnassignedRow> queryStoredRowsInSubtreeOrdered(
            Connection conn,
            long executionRowId,
            Collection<Long> subtreeInstanceRowIds
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(subtreeInstanceRowIds, "subtreeInstanceRowIds");
        if (subtreeInstanceRowIds.isEmpty()) {
            return List.of();
        }
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(subtreeInstanceRowIds));
        if (distinctIds.size() <= IN_CLAUSE_CHUNK_SIZE) {
            return querySubtreeChunkByRowIds(conn, executionRowId, distinctIds);
        }
        Set<Long> idSet = new LinkedHashSet<>(distinctIds);
        List<StoredUnassignedRow> allInExec = queryStoredRowsOfExecutionOrdered(conn, executionRowId);
        List<StoredUnassignedRow> filtered = new ArrayList<>();
        for (StoredUnassignedRow row : allInExec) {
            if (idSet.contains(row.instanceRowId())) {
                filtered.add(row);
            }
        }
        return List.copyOf(filtered);
    }

    /**
     * 按 {@code run_unassigned.id ASC} 升序查询指定执行内归属给定子树实例标识（{@code rNN}）集合的未归属记录。
     */
    public static List<StoredUnassignedRow> queryStoredRowsInSubtreeByIdentsOrdered(
            Connection conn,
            long executionRowId,
            Collection<String> subtreeInstanceIdents
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(subtreeInstanceIdents, "subtreeInstanceIdents");
        if (subtreeInstanceIdents.isEmpty()) {
            return List.of();
        }
        Set<String> identSet = Set.copyOf(subtreeInstanceIdents);
        List<StoredUnassignedRow> allInExec = queryStoredRowsOfExecutionOrdered(conn, executionRowId);
        List<StoredUnassignedRow> filtered = new ArrayList<>();
        for (StoredUnassignedRow row : allInExec) {
            if (identSet.contains(row.snapshot().instanceId())) {
                filtered.add(row);
            }
        }
        return List.copyOf(filtered);
    }

    private static List<StoredUnassignedRow> querySubtreeChunkByRowIds(
            Connection conn,
            long executionRowId,
            List<Long> instanceRowIds
    ) throws SQLException {
        StringBuilder sb = new StringBuilder(SELECT_JOIN_PROJECTION.length() + 64 + instanceRowIds.size() * 3);
        sb.append(SELECT_JOIN_PROJECTION);
        sb.append(" WHERE u.execution_id = ? AND u.instance_id IN (");
        for (int i = 0; i < instanceRowIds.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        sb.append(") ORDER BY u.id ASC");

        List<StoredUnassignedRow> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sb.toString())) {
            ps.setLong(1, executionRowId);
            for (int i = 0; i < instanceRowIds.size(); i++) {
                ps.setLong(i + 2, instanceRowIds.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(readStoredRow(rs));
                }
            }
        }
        return List.copyOf(result);
    }

    private static StoredUnassignedRow readStoredRow(ResultSet rs) throws SQLException {
        long rowId = rs.getLong("id");
        long execRowId = rs.getLong("execution_id");
        String execIdent = rs.getString("execution_ident");
        long instRowId = rs.getLong("instance_id");
        String instIdent = rs.getString("instance_ident");
        int seq = rs.getInt("seq");
        long docRowId = rs.getLong("material_doc_id");
        int docNo = rs.getInt("doc_no");
        int startPos = rs.getInt("start_pos");
        int endPos = rs.getInt("end_pos");
        UnassignedStatus status = UnassignedStatus.fromCode(rs.getString("status"));
        boolean eliminated = rs.getInt("eliminated") != 0;

        long rawElimInstRowId = rs.getLong("eliminated_by_instance_id");
        Long elimInstRowId = rs.wasNull() ? null : rawElimInstRowId;
        String elimInstIdent = rs.getString("eliminated_by_instance_ident");
        String elimFieldIdent = rs.getString("eliminated_by_field_ident");

        long rawRepProbRowId = rs.getLong("reported_problem_id");
        Long repProbRowId = rs.wasNull() ? null : rawRepProbRowId;
        int rawProbNo = rs.getInt("reported_problem_no");
        String repProbIdent = rs.wasNull() ? null : ("p" + rawProbNo);

        String position = new MaterialPosition(docNo, startPos, endPos).format();
        UnassignedRowSnapshot snapshot = new UnassignedRowSnapshot(
                execIdent,
                instIdent,
                seq,
                docNo,
                startPos,
                endPos,
                position,
                status,
                eliminated,
                elimInstIdent,
                elimFieldIdent,
                repProbIdent
        );
        return new StoredUnassignedRow(
                rowId,
                execRowId,
                instRowId,
                docRowId,
                elimInstRowId,
                repProbRowId,
                snapshot
        );
    }
}
