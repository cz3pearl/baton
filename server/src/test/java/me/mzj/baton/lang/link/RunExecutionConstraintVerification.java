package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * {@code V7} 运行表（{@code run_ident}、{@code run_execution}）约束与列宽回滚原子性反向核对套件
 * （H2 与 {@code @Tag("mysql")} 真实临时库双端共用）：
 * <ol>
 *   <li>{@code run_ident} 唯一键与 CHECK 约束反例：{@code uk_run_ident_seq}、{@code uk_run_ident_ident}、
 *       {@code chk_run_ident_seq}（{@code 0} 与 {@code -1}）、{@code chk_run_ident_for}；</li>
 *   <li>{@code run_execution} 唯一键与 4 条无级联外键反例：{@code uk_run_execution_ident}、{@code fk_run_execution_ident}、
 *       {@code fk_run_execution_entry_version}（含物理 {@code DELETE FROM type_version} 被外键硬拦截证明 V9）、
 *       {@code fk_run_execution_upstream}、{@code fk_run_execution_superseded_by}；</li>
 *   <li>{@code chk_run_execution_status} 全分支反例（含 {@code status='ENDED', outcome IS NULL} 三值逻辑零逃逸）；</li>
 *   <li>65 字符 {@code stage} 触发 {@code STORAGE_CONFLICT} 整单回滚后 {@code run_ident} 零残留，紧接着合法创建仍分配 {@code r01}。</li>
 * </ol>
 */
public final class RunExecutionConstraintVerification {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RunExecutionConstraintVerification() {
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        try (Connection conn = dataSource.getConnection()) {
            // ==================== 1. run_ident 约束反例 ====================
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");

            SQLException dupSeqEx = expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r02', 'GENERAL')"));
            assertThat(DbConstraintClassifier.extractConstraintName(dupSeqEx))
                    .as(engineLabel + ": 重复 seq 应精确命中 uk_run_ident_seq")
                    .isEqualTo(Optional.of("uk_run_ident_seq"));

            SQLException dupIdentEx = expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r01', 'GENERAL')"));
            assertThat(DbConstraintClassifier.extractConstraintName(dupIdentEx))
                    .as(engineLabel + ": 重复 ident 应精确命中 uk_run_ident_ident")
                    .isEqualTo(Optional.of("uk_run_ident_ident"));

            for (long badSeq : new long[]{0L, -1L}) {
                SQLException badSeqEx = expectSqlException(() -> insertReturningId(conn,
                        "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (" + badSeq + ", 'rbad', 'GENERAL')"));
                assertThat(DbConstraintClassifier.extractConstraintName(badSeqEx))
                        .as(engineLabel + ": seq=" + badSeq + " 应精确命中 chk_run_ident_seq")
                        .isEqualTo(Optional.of("chk_run_ident_seq"));
            }

            SQLException badForEx = expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'UNKNOWN')"));
            assertThat(DbConstraintClassifier.extractConstraintName(badForEx))
                    .as(engineLabel + ": 未知 allocated_for 应精确命中 chk_run_ident_for")
                    .isEqualTo(Optional.of("chk_run_ident_for"));

            // ==================== 2. run_execution 唯一键与外键反例（含 V9 / G3 物理删除拦截） ====================
            // 建一个无任何子表行引用的独立 FINAL type_version，确保物理删除时唯一拦截者就是 fk_run_execution_entry_version
            long v9TypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/c/v9_target', 'STATIC')");
            long v9FinalVersionId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', 'V9受保护版本', '固定句。', '9.17',
                        '2026-12-17 10:00:00', 'SELF', 0
                    )
                    """.formatted(v9TypeDefId));

            long exec1RowId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'CREATED')
                    """.formatted(v9FinalVersionId));
            assertThat(exec1RowId).isPositive();

            // 2.1 uk_run_execution_ident：重复执行标识
            SQLException dupExecIdentEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's2', %d, 'CREATED')
                    """.formatted(v9FinalVersionId)));
            assertThat(DbConstraintClassifier.extractConstraintName(dupExecIdentEx))
                    .as(engineLabel + ": 重复执行 ident 应精确命中 uk_run_execution_ident")
                    .isEqualTo(Optional.of("uk_run_execution_ident"));

            // 2.2 fk_run_execution_ident：未登记 run_ident 直接插入 run_execution
            SQLException unregisteredIdentFkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r99', 's2', %d, 'CREATED')
                    """.formatted(v9FinalVersionId)));
            assertThat(DbConstraintClassifier.extractConstraintName(unregisteredIdentFkEx)).isEmpty();
            assertThat(unregisteredIdentFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_execution_ident");

            // 2.3 G3 物理保护：尝试物理删除已被 run_execution 引用的 run_ident 行被 fk_run_execution_ident 硬拦截
            SQLException deleteIdentFkEx = expectSqlException(() -> executeUpdate(conn,
                    "DELETE FROM run_ident WHERE ident = 'r01'"));
            assertThat(deleteIdentFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_execution_ident");
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident WHERE ident = 'r01'")).isEqualTo(1L);

            // 2.4 V9 物理保护：尝试物理删除已被 run_execution 引用的 FINAL type_version 行被 fk_run_execution_entry_version 硬拦截
            SQLException deleteVersionFkEx = expectSqlException(() -> executeUpdate(conn,
                    "DELETE FROM type_version WHERE id = " + v9FinalVersionId));
            assertThat(DbConstraintClassifier.extractConstraintName(deleteVersionFkEx)).isEmpty();
            assertThat(deleteVersionFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_execution_entry_version");
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM type_version WHERE id = " + v9FinalVersionId))
                    .as(engineLabel + ": 被执行引用的 type_version 物理删除被拒后必须完好保留（V9）")
                    .isEqualTo(1L);

            // 2.5 fk_run_execution_entry_version：引用不存在的 type_version.id
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");
            SQLException missingVersionFkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', 999999999, 'CREATED')
                    """));
            assertThat(missingVersionFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_execution_entry_version");

            // 2.6 fk_run_execution_upstream & fk_run_execution_superseded_by：引用不存在的 run_execution.id
            SQLException missingUpstreamFkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, upstream_execution_id)
                    VALUES ('r02', 's2', %d, 'CREATED', 999999999)
                    """.formatted(v9FinalVersionId)));
            assertThat(missingUpstreamFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_execution_upstream");

            SQLException missingSupersededFkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_execution (
                        ident, stage_ident, entry_version_id, status, outcome, ended_at, superseded_by_id
                    ) VALUES (
                        'r02', 's2', %d, 'ENDED', 'VOIDED', '2026-12-17 11:00:00', 999999999
                    )
                    """.formatted(v9FinalVersionId)));
            assertThat(missingSupersededFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_execution_superseded_by");

            // ==================== 3. chk_run_execution_status 状态机全分支反例 ====================
            long exec2RowId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'PLANNED')
                    """.formatted(v9FinalVersionId));

            for (int seq = 10; seq <= 22; seq++) {
                insertReturningId(conn,
                        "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (" + seq + ", 'r" + seq + "', 'EXECUTION')");
            }

            String[] badStatusInserts = new String[]{
                    // ① CREATED / PLANNED / RUNNING 携带非空 outcome、ended_at、superseded_by_id
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome) "
                            + "VALUES ('r10', 's', " + v9FinalVersionId + ", 'CREATED', 'COMPLETED')",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, ended_at) "
                            + "VALUES ('r11', 's', " + v9FinalVersionId + ", 'CREATED', '2026-12-17 12:00:00')",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, superseded_by_id) "
                            + "VALUES ('r12', 's', " + v9FinalVersionId + ", 'CREATED', " + exec2RowId + ")",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome) "
                            + "VALUES ('r13', 's', " + v9FinalVersionId + ", 'RUNNING', 'INCOMPLETE')",
                    // ② status = 'ENDED' 但 outcome IS NULL（三值逻辑零逃逸验证）
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at) "
                            + "VALUES ('r14', 's', " + v9FinalVersionId + ", 'ENDED', NULL, '2026-12-17 12:00:00')",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at) "
                            + "VALUES ('r15', 's', " + v9FinalVersionId + ", 'ENDED', NULL, NULL)",
                    // ③ status = 'ENDED', outcome = 'VOIDED' 但 ended_at IS NULL
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at) "
                            + "VALUES ('r16', 's', " + v9FinalVersionId + ", 'ENDED', 'VOIDED', NULL)",
                    // ④ status = 'ENDED', outcome = 'COMPLETED' / 'INCOMPLETE' 却携带非空 superseded_by_id 或缺 ended_at
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at, superseded_by_id) "
                            + "VALUES ('r17', 's', " + v9FinalVersionId + ", 'ENDED', 'COMPLETED', '2026-12-17 12:00:00', "
                            + exec2RowId + ")",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at, superseded_by_id) "
                            + "VALUES ('r18', 's', " + v9FinalVersionId + ", 'ENDED', 'INCOMPLETE', '2026-12-17 12:00:00', "
                            + exec2RowId + ")",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at) "
                            + "VALUES ('r19', 's', " + v9FinalVersionId + ", 'ENDED', 'COMPLETED', NULL)",
                    // ⑤ 未知 status = 'PAUSED' 或未知 outcome = 'ABORTED'
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status) "
                            + "VALUES ('r20', 's', " + v9FinalVersionId + ", 'PAUSED')",
                    "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status, outcome, ended_at) "
                            + "VALUES ('r21', 's', " + v9FinalVersionId + ", 'ENDED', 'ABORTED', '2026-12-17 12:00:00')"
            };

            for (String badSql : badStatusInserts) {
                SQLException statusChkEx = expectSqlException(() -> insertReturningId(conn, badSql));
                assertThat(DbConstraintClassifier.extractConstraintName(statusChkEx))
                        .as(engineLabel + ": 非法状态组合必须被 chk_run_execution_status 拦截 -> " + badSql)
                        .isEqualTo(Optional.of("chk_run_execution_status"));
            }
        }

        // ==================== 4. 列宽超限 STORAGE_CONFLICT 整单回滚零标识消耗实测 ====================
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        LinkStateSeeder.seed(dataSource, MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/a/item",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "条目",
                      "sentence": "{title}",
                      "fields": [
                        { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                      ]
                    }
                  ]
                }
                """), true, "link.create_execution");

        LinkRuntimeService runtimeService = new LinkRuntimeService(dataSource);
        String overlongStage65 = "s_" + "a".repeat(63);
        assertThat(overlongStage65).hasSize(65);

        assertThatThrownBy(() -> runtimeService.createExecution(overlongStage65, "def/a/item@1"))
                .isInstanceOf(LinkException.class)
                .extracting(ex -> ((LinkException) ex).code())
                .isEqualTo(LinkErrorCode.STORAGE_CONFLICT);

        try (Connection conn = dataSource.getConnection()) {
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident"))
                    .as(engineLabel + ": STORAGE_CONFLICT 回滚后 run_ident 必须零残留（不消耗全局标识）")
                    .isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_execution"))
                    .as(engineLabel + ": STORAGE_CONFLICT 回滚后 run_execution 必须零残留")
                    .isZero();
        }

        String exactStage64 = "s_" + "a".repeat(62);
        assertThat(exactStage64).hasSize(64);
        ExecutionRecord createdAfterRollback = runtimeService.createExecution(exactStage64, "def/a/item@1");
        assertThat(createdAfterRollback.executionId()).isEqualTo("r01");
        assertThat(createdAfterRollback.rootInstanceId()).isEqualTo("r01");

        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }

        return engineLabel + " 运行表反向约束与回滚原子性核对全部通过：run_ident 5 项、run_execution 唯一键与 4 条外键（含 V9/G3 物理删除拦截）、"
                + "chk_run_execution_status 12 项（含 ENDED+NULL 三值逻辑拦截）及 65 字符 STORAGE_CONFLICT 回滚零标识消耗均精确命中";
    }

    private static void executeUpdate(Connection conn, String sql) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
        }
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static long insertReturningId(Connection conn, String sql) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = stmt.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("未返回自增主键: " + sql);
                }
                return keys.getLong(1);
            }
        }
    }

    @FunctionalInterface
    private interface SqlRunnable {
        void run() throws SQLException;
    }

    private static SQLException expectSqlException(SqlRunnable action) {
        try {
            action.run();
            fail("预期数据库应抛出约束冲突 SQLException，实际却执行成功");
            return null;
        } catch (SQLException ex) {
            return ex;
        }
    }
}
