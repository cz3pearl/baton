package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.prob.ProblemSnapshot;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.run.AdvancedFieldRecord;
import me.mzj.baton.lang.run.ExecutionStateSnapshot;
import me.mzj.baton.lang.run.SkeletonRunResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 步骤 5.1 第 A 级运行态导出器与三个执行器骨架能力规范键序 {@code ok} JSON 构造器
 * （{@code docs/tests/README.md} 三、9（三）（六））：
 * <ul>
 *   <li>{@code export_state()} 固定 6 键顺序直接委托 {@link ProbStateExporter}：
 *       {@code ["library", "allocated_ids", "executions", "material_docs", "instances", "problems"]}；</li>
 *   <li>{@code run.start_skeleton} 与 {@code run.resume_skeleton} 的 {@code ok} 固定 5 键顺序：
 *       {@code ["execution", "root_instance_id", "advanced_fields", "instances", "problems"]}；</li>
 *   <li>{@code run.get_state} 的 {@code ok} 在存在存活根实例时固定 4 键顺序
 *       {@code ["execution", "root_instance_id", "instances", "problems"]}，无存活根实例时省略顶层
 *       {@code root_instance_id} 为 3 键顺序 {@code ["execution", "instances", "problems"]}；</li>
 *   <li>直接复用 {@link LinkStateExporter#toExecutionJson}（不含 {@code plan} 大字段）、
 *       {@link InstStateExporter#toInstanceJson} 与 {@link ProbStateExporter#toProblemJson}。</li>
 * </ul>
 */
public final class RunStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private RunStateExporter() {
    }

    public static ObjectNode emptyState() {
        return ProbStateExporter.emptyState();
    }

    public static ObjectNode read(DataSource dataSource) {
        return ProbStateExporter.read(dataSource);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        return ProbStateExporter.export(conn);
    }

    public static ObjectNode toAdvancedFieldJson(AdvancedFieldRecord rec) {
        Objects.requireNonNull(rec, "rec");
        ObjectNode out = NF.objectNode();
        out.put("instance_id", rec.instanceId());
        out.put("field", rec.field());
        out.put("position", rec.position());
        out.put("action", rec.action());
        out.put("after_status", rec.afterStatus());
        return out;
    }

    public static ObjectNode toSkeletonRunResultJson(SkeletonRunResult result) {
        Objects.requireNonNull(result, "result");
        ObjectNode out = NF.objectNode();
        out.set("execution", LinkStateExporter.toExecutionJson(result.execution()));
        out.put("root_instance_id", result.rootInstanceId());

        ArrayNode advArr = NF.arrayNode();
        for (AdvancedFieldRecord rec : result.advancedFields()) {
            advArr.add(toAdvancedFieldJson(rec));
        }
        out.set("advanced_fields", advArr);

        ArrayNode instsArr = NF.arrayNode();
        for (InstanceSnapshot snap : result.instances()) {
            instsArr.add(InstStateExporter.toInstanceJson(snap));
        }
        out.set("instances", instsArr);

        ArrayNode probsArr = NF.arrayNode();
        for (ProblemSnapshot prob : result.problems()) {
            probsArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probsArr);
        return out;
    }

    public static ObjectNode toExecutionStateSnapshotJson(ExecutionStateSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        ObjectNode out = NF.objectNode();
        out.set("execution", LinkStateExporter.toExecutionJson(snapshot.execution()));
        if (snapshot.activeRootInstanceId() != null) {
            out.put("root_instance_id", snapshot.activeRootInstanceId());
        }

        ArrayNode instsArr = NF.arrayNode();
        for (InstanceSnapshot snap : snapshot.instances()) {
            instsArr.add(InstStateExporter.toInstanceJson(snap));
        }
        out.set("instances", instsArr);

        ArrayNode probsArr = NF.arrayNode();
        for (ProblemSnapshot prob : snapshot.problems()) {
            probsArr.add(ProbStateExporter.toProblemJson(prob));
        }
        out.set("problems", probsArr);
        return out;
    }
}
