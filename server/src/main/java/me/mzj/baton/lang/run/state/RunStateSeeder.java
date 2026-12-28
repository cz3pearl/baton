package me.mzj.baton.lang.run.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.prob.state.ProbStateSeeder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 步骤 5.1 第 A 级运行态（{@code run.start_skeleton}、{@code run.resume_skeleton}、{@code run.get_state}）
 * 前置状态 {@code state} 装入器（{@code docs/tests/README.md} 三、9（三））：
 * <ul>
 *   <li>完整复用 {@link ProbStateSeeder} 的第 A 级 7 键白名单（{@code finalized}、{@code designs}、{@code allocated_ids}、
 *       {@code executions}、{@code material_docs}、{@code instances}、{@code problems}）单事务联合核对与落库，
 *       不修改阶段 4 既有类的校验逻辑；</li>
 *   <li>当 {@code stateKeyPresent == true} 时，在同一写事务内追加阶段 5 跨表前置一致性硬约束
 *       （对齐 {@code reference_render.py#validate_stage5_exec_instance_consistency} 与
 *       {@code reference_run.py#SkeletonRuntime._load_state}）：状态为 {@code "已创建"}（{@code CREATED}）或
 *       {@code "已就绪"}（{@code PLANNED}）的执行，在 {@code run_instance} 表（含 {@code COMPOSITE} 与
 *       {@code LIST_ITEM_LEAF}，含已作废行）中严禁存在任何归属该执行的实例记录，违者抛出
 *       {@link StateRejectedException} 触发整事务回滚；</li>
 *   <li>当 {@code stateKeyPresent == false} 时直接核验沙盒库为空库并返回 {@link ProbStateExporter#emptyState()}。</li>
 * </ul>
 */
public final class RunStateSeeder {

    private RunStateSeeder() {
    }

    public static ObjectNode seed(
            DataSource dataSource,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        if (!stateKeyPresent) {
            return ProbStateSeeder.seed(dataSource, null, false, capability);
        }

        ObjectNode expected = JdbcTransactions.write(dataSource, conn -> {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
            return seedInTransaction(catalog, conn, state, true, capability);
        });

        ObjectNode actual = ProbStateExporter.read(dataSource);
        if (!expected.equals(actual)
                || !CanonicalJsonPrinter.printJsonNode(expected)
                        .equals(CanonicalJsonPrinter.printJsonNode(actual))) {
            throw new IllegalStateException(
                    "第 8 层骨架预置状态读出后与输入的规范化状态不一致：期望 " + expected + "，实际 " + actual
            );
        }
        return actual;
    }

    public static ObjectNode seedInTransaction(
            JdbcTypeCatalog catalog,
            Connection conn,
            JsonNode state,
            boolean stateKeyPresent,
            String capability
    ) throws SQLException {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(conn, "conn");
        if (!stateKeyPresent) {
            return ProbStateExporter.emptyState();
        }
        ObjectNode seeded = ProbStateSeeder.seedBaseInTransaction(catalog, conn, state, true, capability);
        validateStage5ExecInstanceConsistency(conn);
        return seeded;
    }

    /**
     * 阶段 5 跨表前置一致性硬约束：{@code "已创建"} 或 {@code "已就绪"} 的执行不得存在任何归属该执行的 {@code run_instance} 行。
     */
    private static void validateStage5ExecInstanceConsistency(Connection conn) throws SQLException {
        String sql = """
                SELECT e.ident, e.status, i.ident
                FROM run_instance i
                JOIN run_execution e ON e.id = i.execution_id
                WHERE e.status IN ('CREATED', 'PLANNED')
                ORDER BY i.id ASC
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String execIdent = rs.getString(1);
                String statusCode = rs.getString(2);
                String instIdent = rs.getString(3);
                String statusLabel = ExecutionStatus.fromCode(statusCode).label();
                throw new StateRejectedException(
                        "执行 " + execIdent + " 状态为 '" + statusLabel + "'，不能预置归属该执行的实例记录（" + instIdent + "）"
                );
            }
        }
    }
}
