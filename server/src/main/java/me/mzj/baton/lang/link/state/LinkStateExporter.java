package me.mzj.baton.lang.link.state;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.LibrarySnapshotReader;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.ExecutionWithPlan;
import me.mzj.baton.lang.link.LinkRuntimeService;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 链接与执行计划阶段的统一规范状态导出器（{@code docs/tests/README.md} 三、7（五）、{@code DEC-20261217-02}）：
 * <ul>
 *   <li>顶层固定规范键序 {@code ["library", "allocated_ids", "executions"]}；</li>
 *   <li>{@code allocated_ids} 按 {@code run_ident.seq ASC} 排列；</li>
 *   <li>{@code executions} 按 {@code run_execution.id ASC} 排列，每项按
 *       {@code ["execution_id", "root_instance_id", "stage", "entry_type", "status", "outcome"?, "superseded_by"?, "plan"?]}
 *       固定键序输出（仅当 {@code run_plan} 存在对应行时输出 {@code "plan"}）。</li>
 * </ul>
 */
public final class LinkStateExporter {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private LinkStateExporter() {
    }

    public static ObjectNode emptyState() {
        ObjectNode root = NF.objectNode();
        ObjectNode library = root.putObject("library");
        library.putArray("finalized");
        library.putArray("designs");
        root.putArray("allocated_ids");
        root.putArray("executions");
        return root;
    }

    public static ObjectNode read(DataSource dataSource) {
        return JdbcTransactions.read(dataSource, LinkStateExporter::export);
    }

    public static ObjectNode export(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ObjectNode library = LibraryStateExporter.export(LibrarySnapshotReader.read(conn));
        ArrayNode allocatedIds = readAllocatedIds(conn);
        ArrayNode executions = NF.arrayNode();
        List<ExecutionWithPlan> records = LinkRuntimeService.queryAllExecutionsWithPlanOrdered(conn);
        for (ExecutionWithPlan item : records) {
            executions.add(toExecutionJsonWithPlan(item.execution(), item.plan()));
        }

        ObjectNode root = NF.objectNode();
        root.set("library", library);
        root.set("allocated_ids", allocatedIds);
        root.set("executions", executions);
        return root;
    }

    public static ObjectNode toExecutionJson(ExecutionRecord record) {
        Objects.requireNonNull(record, "record");
        ObjectNode out = NF.objectNode();
        out.put("execution_id", record.executionId());
        out.put("root_instance_id", record.rootInstanceId());
        out.put("stage", record.stage());
        out.put("entry_type", record.entryType());
        out.put("status", record.status().label());
        if (record.status() == ExecutionStatus.ENDED && record.outcome() != null) {
            out.put("outcome", record.outcome().label());
        }
        if (record.supersededBy() != null) {
            out.put("superseded_by", record.supersededBy());
        }
        return out;
    }

    public static ObjectNode toExecutionJsonWithPlan(ExecutionRecord record, ObjectNode plan) {
        ObjectNode out = toExecutionJson(record);
        if (plan != null) {
            out.set("plan", plan.deepCopy());
        }
        return out;
    }

    private static ArrayNode readAllocatedIds(Connection conn) throws SQLException {
        ArrayNode out = NF.arrayNode();
        try (PreparedStatement ps = conn.prepareStatement("SELECT ident FROM run_ident ORDER BY seq ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
