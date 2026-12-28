package me.mzj.baton.lang.unit.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.state.AiStateExporter;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.unit.DeferredCheckEntry;
import me.mzj.baton.lang.unit.ValueFieldResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 阶段 5 第 B 级运行态（9 切片）确定性导出器与 {@code unit.value_field} 规范键序 {@code ok} JSON 构造器：
 * <ul>
 *   <li>状态快照固定 9 键顺序：
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "model_instances", "ai_cache", "ai_call_logs"]}；</li>
 *   <li>{@code unit.value_field} 的 {@code ok} 固定 3 键顺序：
 *       {@code ["instance", "deferred_checks", "problems"]}，其中 {@code deferred_checks[*]} 固定 4 键顺序
 *       {@code ["at", "scope", "form", "reason"]}。</li>
 * </ul>
 */
public final class UnitStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private UnitStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = ProbStateExporter.emptyState();
        root.putArray("model_instances");
        root.putArray("ai_cache");
        root.putArray("ai_call_logs");
        return root;
    }

    public static ObjectNode read(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return JdbcTransactions.read(dataSource, UnitStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode root = ProbStateExporter.export(conn);
        return AiStateExporter.appendAiSlices(conn, root);
    }

    public static ObjectNode toDeferredCheckJson(DeferredCheckEntry entry) {
        Objects.requireNonNull(entry, "entry");
        ObjectNode out = NF.objectNode();
        out.put("at", entry.at());
        out.put("scope", entry.scope());
        out.put("form", entry.form());
        out.put("reason", entry.reason());
        return out;
    }

    public static ObjectNode toValueFieldResultJson(ValueFieldResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("instance", InstStateExporter.toInstanceJson(result.instance()));

        ArrayNode defArr = NF.arrayNode(result.deferredChecks().size());
        for (DeferredCheckEntry entry : result.deferredChecks()) {
            defArr.add(toDeferredCheckJson(entry));
        }
        out.set("deferred_checks", defArr);

        ArrayNode probArr = NF.arrayNode(result.problems().size());
        for (ProblemSnapshot prob : result.problems()) {
            probArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probArr);
        return out;
    }
}
