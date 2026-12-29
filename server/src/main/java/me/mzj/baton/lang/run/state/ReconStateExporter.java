package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.run.RunExecuteResult;
import me.mzj.baton.lang.unit.ReconstructResult;
import me.mzj.baton.lang.unit.ReconstructResult.CoveredEntry;
import me.mzj.baton.lang.unit.ReconstructResult.OmittedEntry;
import me.mzj.baton.lang.unit.RunUnassignedRepository;
import me.mzj.baton.lang.unit.UnassignedRowSnapshot;
import me.mzj.baton.lang.unit.state.UnitStateExporter;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 步骤 5.8 第 C 级运行态（{@code V5}–{@code V13}）确定性状态快照导出器及
 * {@code unit.reconstruct}、{@code run.execute}、{@code run.resume} 规范键序 JSON 序列化器
 * （{@code docs/tests/README.md} 三、9（三），对齐 {@code reference_unit.py#ReconRuntime.export_state}）：
 * <ul>
 *   <li>在 {@link JdbcTransactions#readConsistentSnapshot}（{@code REPEATABLE_READ} 一致性只读事务）内按固定 10 键顺序导出快照：
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "unassigned", "model_instances", "ai_cache", "ai_call_logs"]}；</li>
 *   <li>{@code unassigned} 数组按 {@code run_unassigned.id ASC} 排列，每项固定键序为
 *       {@code ["instance_id", "seq", "position", "status", "eliminated", "eliminated_by_instance_id"?, "eliminated_by_field"?, "reported_problem_id"?]}；</li>
 *   <li>第 7 层 {@code unit.reconstruct} 的 {@code ok} 在 {@code "暂缓"} 时固定 4 键顺序
 *       {@code ["instance", "status", "unassigned", "problems"]}，其余三态固定 7 键顺序
 *       {@code ["instance", "status", "rendered_sentence", "covered", "omitted", "unassigned", "problems"]}
 *       （{@code unassigned} 在 {@code problems} 之前）；</li>
 *   <li>第 8 层 {@code run.execute} 与 {@code run.resume} 的 {@code ok} 固定 6 键顺序
 *       {@code ["execution", "root_instance_id", "rendered_root", "instances", "problems", "unassigned"]}
 *       （{@code problems} 在 {@code unassigned} 之前）。</li>
 * </ul>
 */
public final class ReconStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ReconStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = UnitStateExporter.emptyBaseSixSlices();
        root.putArray("unassigned");
        return UnitStateExporter.appendEmptyAiThreeSlices(root);
    }

    public static ObjectNode read(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return JdbcTransactions.readConsistentSnapshot(dataSource, ReconStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = UnitStateExporter.exportBaseSixSlices(conn);
        root.set("unassigned", exportUnassignedSlice(conn));
        return UnitStateExporter.appendAiThreeSlices(conn, root);
    }

    public static ArrayNode exportUnassignedSlice(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<UnassignedRowSnapshot> rows = RunUnassignedRepository.queryAllSnapshotsOrdered(conn);
        ArrayNode arr = NF.arrayNode(rows.size());
        for (UnassignedRowSnapshot row : rows) {
            arr.add(toUnassignedJson(row));
        }
        return arr;
    }

    public static ObjectNode toUnassignedJson(UnassignedRowSnapshot row) {
        Objects.requireNonNull(row, "row");
        ObjectNode out = NF.objectNode();
        out.put("instance_id", row.instanceId());
        out.put("seq", row.seq());
        out.put("position", row.position());
        out.put("status", row.status().label());
        out.put("eliminated", row.eliminated());
        if (row.eliminatedByInstanceId() != null) {
            out.put("eliminated_by_instance_id", row.eliminatedByInstanceId());
        }
        if (row.eliminatedByField() != null) {
            out.put("eliminated_by_field", row.eliminatedByField());
        }
        if (row.reportedProblemId() != null) {
            out.put("reported_problem_id", row.reportedProblemId());
        }
        return out;
    }

    public static ObjectNode toCoveredJson(CoveredEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.put("field", entry.field());
        if (entry.quote() != null) {
            out.put("quote", entry.quote());
            out.put("position", entry.position());
        }
        return out;
    }

    public static ObjectNode toOmittedJson(OmittedEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.put("field", entry.field());
        out.put("quote", entry.quote());
        out.put("position", entry.position());
        out.put("reason", entry.reason());
        return out;
    }

    public static ObjectNode toReconstructResultJson(ReconstructResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));
        out.put("status", result.status());

        if (!ReconstructResult.STATUS_DEFERRED.equals(result.status())) {
            out.put("rendered_sentence", result.renderedSentence());

            ArrayNode covArr = NF.arrayNode(result.covered().size());
            for (CoveredEntry c : result.covered()) {
                covArr.add(toCoveredJson(c));
            }
            out.set("covered", covArr);

            ArrayNode omiArr = NF.arrayNode(result.omitted().size());
            for (OmittedEntry o : result.omitted()) {
                omiArr.add(toOmittedJson(o));
            }
            out.set("omitted", omiArr);
        }

        ArrayNode unaArr = NF.arrayNode(result.unassigned().size());
        for (UnassignedRowSnapshot u : result.unassigned()) {
            unaArr.add(toUnassignedJson(u));
        }
        out.set("unassigned", unaArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot p : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(p));
        }
        out.set("problems", probArr);
        return out;
    }

    public static ObjectNode toRunExecuteResultJson(RunExecuteResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        out.put("root_instance_id", result.rootInstanceId());
        out.put("rendered_root", result.renderedRoot());

        ArrayNode instArr = NF.arrayNode(result.instances().size());
        for (InstanceSnapshot inst : result.instances()) {
            instArr.add(InstStateExporter.toInstanceJson(inst));
        }
        out.set("instances", instArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot p : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(p));
        }
        out.set("problems", probArr);

        ArrayNode unaArr = NF.arrayNode(result.unassigned().size());
        for (UnassignedRowSnapshot u : result.unassigned()) {
            unaArr.add(toUnassignedJson(u));
        }
        out.set("unassigned", unaArr);
        return out;
    }
}
