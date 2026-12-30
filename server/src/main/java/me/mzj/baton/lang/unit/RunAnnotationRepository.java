package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@code run_annotation} 与 {@code run_annotation_evidence} 的纯 JDBC 同连接数据访问与单一序列化真源组件
 * （规范 {@code 五、13}，原则 {@code R1}、{@code R3}、{@code R7}）：
 * <ul>
 *   <li>零 Spring / Web 依赖，全程在调用方显式传入的同一事务 {@link Connection} 上执行；</li>
 *   <li>{@link #insertOnConnection} 在已持有 {@code run_execution} 主键 {@code FOR UPDATE} 行锁的连接上计算单调递增
 *       {@code annotation_no}，预检列宽与 {@code (execution_id, material_doc_id)} 唯一性（冲突抛 {@link UnitErrorCode#STORAGE_CONFLICT}）；</li>
 *   <li>{@link #querySnapshotsOfExecutionOrdered} 与 {@link #queryAllSnapshotsOrdered} 沿 {@code run_instance} 父链实时派生
 *       {@code asking_position} 与 {@code target_position}，严守位置不冗余落库原则 {@code R3}；</li>
 *   <li>{@link #toAnnotationJson} 为内核运行态导出与业务 HTTP {@code ExecutionRuntime} 共享的唯一 JSON 键序序列化真源。</li>
 * </ul>
 */
public final class RunAnnotationRepository {

    public static final int MAX_ASKING_FIELD_IDENT_LENGTH = 128;
    public static final int MAX_IMPACT_STATUS_LENGTH = 24;

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SELECT_NEXT_NO_SQL = """
            SELECT COALESCE(MAX(annotation_no), 0) + 1
            FROM run_annotation
            WHERE execution_id = ?
            """;

    private static final String EXISTS_EXEC_DOC_SQL = """
            SELECT 1
            FROM run_annotation
            WHERE execution_id = ?
              AND material_doc_id = ?
            """;

    private static final String INSERT_ANNOTATION_SQL = """
            INSERT INTO run_annotation (
                execution_id,
                annotation_no,
                asking_instance_id,
                asking_field_ident,
                problem_id,
                material_doc_id,
                question_text,
                impact_status,
                target_instance_id,
                impact_reason,
                regen_start_instance_id,
                new_start_instance_id
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String INSERT_EVIDENCE_SQL = """
            INSERT INTO run_annotation_evidence (
                annotation_id,
                execution_id,
                seq,
                material_doc_id,
                start_pos,
                end_pos
            ) VALUES (?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_EXEC_HEADER_SQL = """
            SELECT ident, stage_ident
            FROM run_execution
            WHERE id = ?
            """;

    private static final String SELECT_EXEC_INSTANCE_CHAIN_SQL = """
            SELECT id, ident, parent_instance_id, parent_field_ident
            FROM run_instance
            WHERE execution_id = ?
            """;

    private static final String SELECT_ANNOTATIONS_BY_EXEC_SQL = """
            SELECT a.id,
                   a.annotation_no,
                   a.asking_instance_id,
                   ask_i.ident AS asking_instance_ident,
                   a.asking_field_ident,
                   p.problem_no,
                   d.doc_no,
                   a.question_text,
                   a.impact_status,
                   a.target_instance_id,
                   tgt_i.ident AS target_instance_ident,
                   a.impact_reason,
                   rs_i.ident AS regen_start_ident,
                   ns_i.ident AS new_start_ident
            FROM run_annotation a
            JOIN run_instance ask_i ON ask_i.id = a.asking_instance_id
            JOIN run_problem p ON p.id = a.problem_id
            JOIN run_material_doc d ON d.id = a.material_doc_id
            LEFT JOIN run_instance tgt_i ON tgt_i.id = a.target_instance_id
            LEFT JOIN run_instance rs_i ON rs_i.id = a.regen_start_instance_id
            LEFT JOIN run_instance ns_i ON ns_i.id = a.new_start_instance_id
            WHERE a.execution_id = ?
            ORDER BY a.annotation_no ASC
            """;

    private static final String SELECT_EVIDENCES_BY_EXEC_SQL = """
            SELECT ev.annotation_id,
                   d.doc_no,
                   ev.start_pos,
                   ev.end_pos
            FROM run_annotation_evidence ev
            JOIN run_material_doc d ON d.id = ev.material_doc_id
            WHERE ev.execution_id = ?
            ORDER BY ev.annotation_id ASC, ev.seq ASC
            """;

    private static final String SELECT_ALL_EXEC_IDS_SQL = """
            SELECT id
            FROM run_execution
            ORDER BY id ASC
            """;

    private record InstanceChainNode(long rowId, String ident, Long parentRowId, String parentFieldIdent) {
    }

    private RunAnnotationRepository() {
    }

    /**
     * 在已排他锁定所属 {@code run_execution} 的同一写事务连接上，按 {@code MAX(annotation_no) + 1} 插入一条人工注解。
     */
    public static AnnotationRowSnapshot insertOnConnection(
            Connection conn,
            long executionRowId,
            String executionIdent,
            long askingInstanceRowId,
            String askingInstanceIdent,
            String askingPosition,
            String askingFieldIdent,
            long problemRowId,
            String problemIdent,
            long materialDocRowId,
            String materialDocPos,
            String questionText,
            AnnotationImpactStatus impactStatus,
            Long targetInstanceRowId,
            String targetInstanceIdent,
            String targetPosition,
            List<String> evidencePositions,
            String impactReason,
            Long regenStartInstanceRowId,
            String regenStartInstanceIdent,
            Long newStartInstanceRowId,
            String newStartInstanceIdent
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        int nextNo;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_NEXT_NO_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("查询下一 annotation_no 未返回结果");
                }
                nextNo = rs.getInt(1);
            }
        }
        return insertSeededRowOnConnection(
                conn,
                executionRowId,
                executionIdent,
                nextNo,
                askingInstanceRowId,
                askingInstanceIdent,
                askingPosition,
                askingFieldIdent,
                problemRowId,
                problemIdent,
                materialDocRowId,
                materialDocPos,
                questionText,
                impactStatus,
                targetInstanceRowId,
                targetInstanceIdent,
                targetPosition,
                evidencePositions,
                impactReason,
                regenStartInstanceRowId,
                regenStartInstanceIdent,
                newStartInstanceRowId,
                newStartInstanceIdent
        );
    }

    /**
     * 按显式给定的 {@code annotationNo} 插入一条人工注解及其可选依据片段（供运行期与第 D 级状态预置器共用）。
     */
    public static AnnotationRowSnapshot insertSeededRowOnConnection(
            Connection conn,
            long executionRowId,
            String executionIdent,
            int annotationNo,
            long askingInstanceRowId,
            String askingInstanceIdent,
            String askingPosition,
            String askingFieldIdent,
            long problemRowId,
            String problemIdent,
            long materialDocRowId,
            String materialDocPos,
            String questionText,
            AnnotationImpactStatus impactStatus,
            Long targetInstanceRowId,
            String targetInstanceIdent,
            String targetPosition,
            List<String> evidencePositions,
            String impactReason,
            Long regenStartInstanceRowId,
            String regenStartInstanceIdent,
            Long newStartInstanceRowId,
            String newStartInstanceIdent
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(askingFieldIdent, "askingFieldIdent");
        Objects.requireNonNull(impactStatus, "impactStatus");

        if (askingFieldIdent.length() > MAX_ASKING_FIELD_IDENT_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "asking_field_ident 超过列宽上限 "
                            + MAX_ASKING_FIELD_IDENT_LENGTH + ": " + askingFieldIdent.length()
            );
        }
        if (impactStatus.code().length() > MAX_IMPACT_STATUS_LENGTH) {
            throw UnitException.precheck(
                    UnitErrorCode.STORAGE_CONFLICT,
                    "impact_status 超过列宽上限 "
                            + MAX_IMPACT_STATUS_LENGTH + ": " + impactStatus.code().length()
            );
        }

        try (PreparedStatement dupPs = conn.prepareStatement(EXISTS_EXEC_DOC_SQL)) {
            dupPs.setLong(1, executionRowId);
            dupPs.setLong(2, materialDocRowId);
            try (ResultSet rs = dupPs.executeQuery()) {
                if (rs.next()) {
                    throw UnitException.precheck(
                            UnitErrorCode.STORAGE_CONFLICT,
                            "同一执行内同一补充素材文档不可重复关联人工注解: " + materialDocPos
                    );
                }
            }
        }

        AnnotationRowSnapshot snapshot = new AnnotationRowSnapshot(
                "a" + annotationNo,
                annotationNo,
                executionIdent,
                askingInstanceIdent,
                askingPosition,
                askingFieldIdent,
                problemIdent,
                materialDocPos,
                questionText,
                impactStatus,
                targetInstanceIdent,
                targetPosition,
                evidencePositions,
                impactReason,
                regenStartInstanceIdent,
                newStartInstanceIdent
        );

        long annotationRowId;
        try (PreparedStatement ps = conn.prepareStatement(INSERT_ANNOTATION_SQL, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, annotationNo);
            ps.setLong(3, askingInstanceRowId);
            ps.setString(4, askingFieldIdent);
            ps.setLong(5, problemRowId);
            ps.setLong(6, materialDocRowId);
            ps.setString(7, questionText);
            ps.setString(8, impactStatus.code());
            if (targetInstanceRowId != null) {
                ps.setLong(9, targetInstanceRowId);
            } else {
                ps.setNull(9, Types.BIGINT);
            }
            if (impactReason != null) {
                ps.setString(10, impactReason);
            } else {
                ps.setNull(10, Types.LONGVARCHAR);
            }
            if (regenStartInstanceRowId != null) {
                ps.setLong(11, regenStartInstanceRowId);
            } else {
                ps.setNull(11, Types.BIGINT);
            }
            if (newStartInstanceRowId != null) {
                ps.setLong(12, newStartInstanceRowId);
            } else {
                ps.setNull(12, Types.BIGINT);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("插入 run_annotation 未返回自增主键");
                }
                annotationRowId = keys.getLong(1);
            }
        }

        if (impactStatus == AnnotationImpactStatus.PROPAGATED && evidencePositions != null) {
            try (PreparedStatement evPs = conn.prepareStatement(INSERT_EVIDENCE_SQL)) {
                for (int i = 0; i < evidencePositions.size(); i++) {
                    MaterialPosition mp = MaterialPosition.parse(evidencePositions.get(i));
                    evPs.setLong(1, annotationRowId);
                    evPs.setLong(2, executionRowId);
                    evPs.setInt(3, i + 1);
                    evPs.setLong(4, materialDocRowId);
                    evPs.setInt(5, mp.start());
                    evPs.setInt(6, mp.end());
                    evPs.addBatch();
                }
                evPs.executeBatch();
            }
        }

        return snapshot;
    }

    /**
     * 按 {@code annotation_no ASC} 升序查询指定执行的全部人工注解确定性快照（实时沿父链派生实例位置）。
     */
    public static List<AnnotationRowSnapshot> querySnapshotsOfExecutionOrdered(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        String execIdent;
        String stageIdent;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXEC_HEADER_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return List.of();
                }
                execIdent = rs.getString("ident");
                stageIdent = rs.getString("stage_ident");
            }
        }

        List<RawAnnotationRow> rawRows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ANNOTATIONS_BY_EXEC_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long rowId = rs.getLong("id");
                    int annotationNo = rs.getInt("annotation_no");
                    long askingInstRowId = rs.getLong("asking_instance_id");
                    String askingInstIdent = rs.getString("asking_instance_ident");
                    String askingFieldIdent = rs.getString("asking_field_ident");
                    int probNo = rs.getInt("problem_no");
                    int docNo = rs.getInt("doc_no");
                    String questionText = rs.getString("question_text");
                    AnnotationImpactStatus impactStatus = AnnotationImpactStatus.fromCode(
                            rs.getString("impact_status")
                    );
                    long rawTgtRowId = rs.getLong("target_instance_id");
                    Long targetInstRowId = rs.wasNull() ? null : rawTgtRowId;
                    String targetInstIdent = rs.getString("target_instance_ident");
                    String impactReason = rs.getString("impact_reason");
                    String regenStartIdent = rs.getString("regen_start_ident");
                    String newStartIdent = rs.getString("new_start_ident");

                    rawRows.add(new RawAnnotationRow(
                            rowId,
                            annotationNo,
                            askingInstRowId,
                            askingInstIdent,
                            askingFieldIdent,
                            "p" + probNo,
                            "src/d" + docNo,
                            questionText,
                            impactStatus,
                            targetInstRowId,
                            targetInstIdent,
                            impactReason,
                            regenStartIdent,
                            newStartIdent
                    ));
                }
            }
        }
        if (rawRows.isEmpty()) {
            return List.of();
        }

        Map<Long, InstanceChainNode> instChainMap = loadExecutionInstanceChainMap(conn, executionRowId);
        Map<Long, List<String>> evidencesByAnnId = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EVIDENCES_BY_EXEC_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long annId = rs.getLong("annotation_id");
                    int docNo = rs.getInt("doc_no");
                    int startPos = rs.getInt("start_pos");
                    int endPos = rs.getInt("end_pos");
                    String formatted = new MaterialPosition(docNo, startPos, endPos).format();
                    evidencesByAnnId.computeIfAbsent(annId, k -> new ArrayList<>()).add(formatted);
                }
            }
        }

        List<AnnotationRowSnapshot> out = new ArrayList<>(rawRows.size());
        for (RawAnnotationRow raw : rawRows) {
            String askingPos = derivePosition(raw.askingInstRowId(), stageIdent, instChainMap);
            String targetPos = raw.targetInstRowId() != null
                    ? derivePosition(raw.targetInstRowId(), stageIdent, instChainMap)
                    : null;
            List<String> evList = raw.impactStatus() == AnnotationImpactStatus.PROPAGATED
                    ? evidencesByAnnId.getOrDefault(raw.rowId(), List.of())
                    : null;
            out.add(new AnnotationRowSnapshot(
                    "a" + raw.annotationNo(),
                    raw.annotationNo(),
                    execIdent,
                    raw.askingInstIdent(),
                    askingPos,
                    raw.askingFieldIdent(),
                    raw.problemIdent(),
                    raw.materialDocPos(),
                    raw.questionText(),
                    raw.impactStatus(),
                    raw.targetInstIdent(),
                    targetPos,
                    evList,
                    raw.impactReason(),
                    raw.regenStartIdent(),
                    raw.newStartIdent()
            ));
        }
        return List.copyOf(out);
    }

    /**
     * 按 {@code run_execution.id ASC}、同执行内 {@code annotation_no ASC} 导出全库全部人工注解确定性快照。
     */
    public static List<AnnotationRowSnapshot> queryAllSnapshotsOrdered(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<Long> execIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_EXEC_IDS_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                execIds.add(rs.getLong(1));
            }
        }
        if (execIds.isEmpty()) {
            return List.of();
        }
        List<AnnotationRowSnapshot> all = new ArrayList<>();
        for (long execRowId : execIds) {
            all.addAll(querySnapshotsOfExecutionOrdered(conn, execRowId));
        }
        return List.copyOf(all);
    }

    /**
     * 人工注解记录全局唯一 JSON 规范键序序列化真源（严格对齐 {@code reference_unit.py#GuideRuntime._snapshot_annotation_row}）。
     */
    public static ObjectNode toAnnotationJson(AnnotationRowSnapshot row) {
        Objects.requireNonNull(row, "row");
        ObjectNode out = NF.objectNode();
        out.put("annotation_id", row.annotationId());
        out.put("annotation_no", row.annotationNo());
        out.put("execution_id", row.executionId());
        out.put("asking_instance_id", row.askingInstanceId());
        out.put("asking_position", row.askingPosition());
        out.put("asking_field", row.askingField());
        out.put("problem_id", row.problemId());
        out.put("material_doc", row.materialDoc());
        out.put("question_text", row.questionText());
        out.put("impact_status", row.impactStatus().code());

        if (row.impactStatus() == AnnotationImpactStatus.PROPAGATED) {
            out.put("target_instance_id", row.targetInstanceId());
            out.put("target_position", row.targetPosition());
            ArrayNode evArr = NF.arrayNode(row.evidencePositions().size());
            for (String ev : row.evidencePositions()) {
                evArr.add(ev);
            }
            out.set("evidence_positions", evArr);
        }
        if (row.impactStatus() == AnnotationImpactStatus.NO_PROPAGATE
                || row.impactStatus() == AnnotationImpactStatus.PROPAGATED) {
            out.put("impact_reason", row.impactReason());
        }
        if (row.regenStartInstanceId() != null) {
            out.put("regen_start_instance_id", row.regenStartInstanceId());
            out.put("new_start_instance_id", row.newStartInstanceId());
        }
        return out;
    }

    private static Map<Long, InstanceChainNode> loadExecutionInstanceChainMap(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Map<Long, InstanceChainNode> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXEC_INSTANCE_CHAIN_SQL)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    String ident = rs.getString("ident");
                    long rawParent = rs.getLong("parent_instance_id");
                    Long parentRowId = rs.wasNull() ? null : rawParent;
                    String parentField = rs.getString("parent_field_ident");
                    map.put(id, new InstanceChainNode(id, ident, parentRowId, parentField));
                }
            }
        }
        return map;
    }

    private static String derivePosition(
            long instanceRowId,
            String stageIdent,
            Map<Long, InstanceChainNode> chainMap
    ) {
        InstanceChainNode cur = chainMap.get(instanceRowId);
        if (cur == null) {
            throw new IllegalStateException("未找到 run_instance 行: id=" + instanceRowId);
        }
        List<PathSegment> reversedSegs = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        while (cur.parentRowId() != null) {
            if (!visited.add(cur.rowId())) {
                throw new IllegalStateException("run_instance 父链出现环路: id=" + instanceRowId);
            }
            reversedSegs.add(new PathSegment(cur.parentFieldIdent(), cur.ident()));
            cur = chainMap.get(cur.parentRowId());
            if (cur == null) {
                throw new IllegalStateException("run_instance 父节点缺失: id=" + instanceRowId);
            }
        }
        Collections.reverse(reversedSegs);
        return new InstancePosition(stageIdent, cur.ident(), reversedSegs).format();
    }

    private record RawAnnotationRow(
            long rowId,
            int annotationNo,
            long askingInstRowId,
            String askingInstIdent,
            String askingFieldIdent,
            String problemIdent,
            String materialDocPos,
            String questionText,
            AnnotationImpactStatus impactStatus,
            Long targetInstRowId,
            String targetInstIdent,
            String impactReason,
            String regenStartIdent,
            String newStartIdent
    ) {
    }
}
