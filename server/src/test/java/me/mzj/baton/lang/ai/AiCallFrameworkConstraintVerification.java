package me.mzj.baton.lang.ai;

import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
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
import static org.assertj.core.api.Assertions.fail;

/**
 * 步骤 4.5 {@code V12} AI 调用结果缓存表（{@code ai_cache}）与调用记录表扩展列（{@code ai_call_log}）
 * 全部物理约束双端共享反向核对器（H2 与 {@code @Tag("mysql")} 真实临时库共用，类名不以 {@code Test} 结尾）：
 * <ol>
 *   <li>{@code uk_ai_cache_fingerprint}：不同指纹正向落库，重复 64 位指纹被唯一约束精确拒绝；</li>
 *   <li>{@code fk_ai_call_log_execution}：写入悬空 {@code execution_id} 被外键拒绝；对已被 {@code ai_call_log}
 *       引用的 {@code run_execution} 父行执行物理 {@code DELETE} 被无级联外键硬拦截且原行完好保留；</li>
 *   <li>{@code chk_ai_call_log_framework}：直调分支与框架分支（含 {@code cache_hit = 0/1}、带或不带
 *       {@code execution_id}/{@code instance_position}）正向落库；直调分支 5 种单点违规与框架分支 5 种单点违规
 *       共 10 组单点反例全部被 {@code chk_ai_call_log_framework} 精确拒绝；</li>
 *   <li>{@code NOT NULL} 列约束：{@code ai_cache} 全部 6 个无默认值非主键必填列（{@code fingerprint}、
 *       {@code call_kind}、{@code prompt_version}、{@code model_instance}、{@code canonical_input_json}、
 *       {@code response_json}）加显式传入 {@code created_at = NULL}，以及 {@code ai_call_log.cache_hit = NULL}
 *       均被物理非空约束拒绝。</li>
 * </ol>
 */
public final class AiCallFrameworkConstraintVerification {

    private static final String FP_A = "a".repeat(64);
    private static final String FP_B = "b".repeat(64);

    private AiCallFrameworkConstraintVerification() {
    }

    public static String verifyAll(DataSource dataSource) throws Exception {
        String engineLabel;
        try (Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            engineLabel = (product == null || product.isBlank()) ? "DB" : product;
        }
        return verifyAll(dataSource, engineLabel);
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        try (Connection conn = dataSource.getConnection()) {
            // 准备最小静态入口类型版本与两条执行记录：
            // exec1Id 供常规关联核对，execOnlyForAiLogFkId 仅被 ai_call_log 引用以隔离验证物理 DELETE 硬拦截
            long entryTypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/ai_chk/entry', 'STATIC')");
            long entryVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', 'AI约束测试入口', '测试句。', '9.18',
                        '2026-12-24 10:00:00', 'SELF', 0
                    )
                    """.formatted(entryTypeDefId));

            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");

            long exec1Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'RUNNING')
                    """.formatted(entryVerId));
            long execOnlyForAiLogFkId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'CREATED')
                    """.formatted(entryVerId));

            // ==================== 一、uk_ai_cache_fingerprint ====================
            long cache1Id = insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES (
                        '%s', '抽取', 'v1', 'fake-default',
                        '{"materials":["原文A"],"field":{"name":"标题","description":"说明","type":{"base":"def/core/text"}},"params":[],"prior_fields":[]}',
                        '{"found":true,"value":"标题A","quote":"原文A"}'
                    )
                    """.formatted(FP_A));
            assertThat(cache1Id).isPositive();

            long cache2Id = insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES (
                        '%s', '抽取', 'v1', 'fake-default',
                        '{"materials":["原文B"],"field":{"name":"标题","description":"说明","type":{"base":"def/core/text"}},"params":[],"prior_fields":[]}',
                        '{"found":false,"result":"没有"}'
                    )
                    """.formatted(FP_B));
            assertThat(cache2Id).isPositive();

            assertUniqueOrCheck(engineLabel, "uk_ai_cache_fingerprint", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES (
                        '%s', '抽取', 'v1', 'fake-default',
                        '{"materials":["重复指纹"],"field":{"name":"标题","description":"说明","type":{"base":"def/core/text"}},"params":[],"prior_fields":[]}',
                        '{"found":false,"result":"没有"}'
                    )
                    """.formatted(FP_A)));

            // ==================== 二、fk_ai_call_log_execution ====================
            // 2.1 悬空 execution_id 被外键拦截
            assertForeignKey(engineLabel, "fk_ai_call_log_execution", () -> insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'fake-default', 'fake-ai', 'fake-script', '[baton-prompt/v1] 抽取\\n{}',
                        '{"found":false,"result":"没有"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 0, 999999999, 'inst/s1[r01]/title'
                    )
                    """.formatted(FP_A)));

            // 2.2 被 ai_call_log 引用的 run_execution 父行物理 DELETE 被无 ON DELETE 外键硬拦截且原行保留
            long fkProtectedLogId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'fake-default', 'fake-ai', 'fake-script', '[baton-prompt/v1] 抽取\\n{}',
                        '{"found":false,"result":"没有"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 0, %d, 'inst/s2[r02]/title'
                    )
                    """.formatted(FP_A, execOnlyForAiLogFkId));
            assertThat(fkProtectedLogId).isPositive();

            assertForeignKey(engineLabel, "fk_ai_call_log_execution", () -> executeUpdate(conn,
                    "DELETE FROM run_execution WHERE id = " + execOnlyForAiLogFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_execution WHERE id = " + execOnlyForAiLogFkId))
                    .as(engineLabel + ": 被 ai_call_log 引用的 run_execution 物理删除被拒后必须保留")
                    .isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE id = " + fkProtectedLogId))
                    .isEqualTo(1L);

            // ==================== 三、chk_ai_call_log_framework 正向与 5+5 单点反向矩阵 ====================
            // 3.1 两分支合法组合正向落库
            // (a) 直调分支：省略 V12 新增列（走默认值 cache_hit = 0, 其余 NULL）与显式传入全 NULL + cache_hit = 0
            long directImplicitId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        request_id, instance_key, provider_type, model_id, prompt, reply, status, error_message, duration_ms
                    ) VALUES (
                        'req-direct-1', 'agy-gemini-4-carbon-high', 'agy-cli', 'gemini-4-carbon-high',
                        '直调提示词', '直调回复', 'SUCCESS', NULL, 12
                    )
                    """);
            long directExplicitId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'agy-gemini-4-carbon-high', 'agy-cli', 'gemini-4-carbon-high',
                        '直调显式列提示词', NULL, 'FAILED',
                        NULL, NULL, NULL, 0, NULL, NULL
                    )
                    """);
            assertThat(directImplicitId).isPositive();
            assertThat(directExplicitId).isPositive();

            // (b) 框架分支：cache_hit = 0 与 cache_hit = 1，带或不带 execution_id / instance_position
            long fwNoExecMissId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'fake-default', 'fake-ai', 'fake-script', '[baton-prompt/v1] 抽取\\n{"a":1}',
                        '{"found":false,"result":"没有"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 0, NULL, NULL
                    )
                    """.formatted(FP_A));
            long fwNoExecHitId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'fake-default', 'fake-ai', 'fake-script', '[baton-prompt/v1] 抽取\\n{"a":1}',
                        '{"found":false,"result":"没有"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 1, NULL, NULL
                    )
                    """.formatted(FP_A));
            long fwExecOnlyId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'fake-default', 'fake-ai', 'fake-script', '[baton-prompt/v1] 抽取\\n{"a":2}',
                        '{"found":true,"value":"值","quote":"引文"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 0, %d, NULL
                    )
                    """.formatted(FP_B, exec1Id));
            long fwExecAndPosHitId = insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'fake-default', 'fake-ai', 'fake-script', '[baton-prompt/v1] 抽取\\n{"a":2}',
                        '{"found":true,"value":"值","quote":"引文"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 1, %d, 'inst/s1[r01]/title'
                    )
                    """.formatted(FP_B, exec1Id));
            assertThat(fwNoExecMissId).isPositive();
            assertThat(fwNoExecHitId).isPositive();
            assertThat(fwExecOnlyId).isPositive();
            assertThat(fwExecAndPosHitId).isPositive();

            // 3.2 直调分支 5 种单点违规（call_kind IS NULL，分别单独令其余 5 项之一非空或非 0）
            String[] directBranchViolations5 = new String[]{
                    // (1) 直调分支单独令 prompt_version 非空
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('直调违规1', 'SUCCESS', NULL, 'v1', NULL, 0, NULL, NULL)
                    """,
                    // (2) 直调分支单独令 fingerprint 非空
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('直调违规2', 'SUCCESS', NULL, NULL, '%s', 0, NULL, NULL)
                    """.formatted(FP_A),
                    // (3) 直调分支单独令 cache_hit = 1
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('直调违规3', 'SUCCESS', NULL, NULL, NULL, 1, NULL, NULL)
                    """,
                    // (4) 直调分支单独令 execution_id 非空（指向真实存在的 exec1Id，确保外键放行而仅由 CHECK 拦截）
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('直调违规4', 'SUCCESS', NULL, NULL, NULL, 0, %d, NULL)
                    """.formatted(exec1Id),
                    // (5) 直调分支单独令 instance_position 非空
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('直调违规5', 'SUCCESS', NULL, NULL, NULL, 0, NULL, 'inst/s1[r01]/title')
                    """
            };
            assertThat(directBranchViolations5).hasSize(5);
            for (String badDirectSql : directBranchViolations5) {
                assertUniqueOrCheck(engineLabel, "chk_ai_call_log_framework",
                        () -> insertReturningId(conn, badDirectSql));
            }

            // 3.3 框架分支 5 种单点违规（缺 call_kind、缺 prompt_version、缺 fingerprint、cache_hit = 2、cache_hit = -1）
            String[] frameworkBranchViolations5 = new String[]{
                    // (1) 框架分支缺 call_kind (NULL)
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('框架违规1', 'SUCCESS', NULL, 'v1', '%s', 0, NULL, NULL)
                    """.formatted(FP_A),
                    // (2) 框架分支缺 prompt_version (NULL)
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('框架违规2', 'SUCCESS', '抽取', NULL, '%s', 0, NULL, NULL)
                    """.formatted(FP_A),
                    // (3) 框架分支缺 fingerprint (NULL)
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('框架违规3', 'SUCCESS', '抽取', 'v1', NULL, 0, NULL, NULL)
                    """,
                    // (4) 框架分支 cache_hit = 2
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('框架违规4', 'SUCCESS', '抽取', 'v1', '%s', 2, NULL, NULL)
                    """.formatted(FP_A),
                    // (5) 框架分支 cache_hit = -1
                    """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES ('框架违规5', 'SUCCESS', '抽取', 'v1', '%s', -1, NULL, NULL)
                    """.formatted(FP_A)
            };
            assertThat(frameworkBranchViolations5).hasSize(5);
            for (String badFwSql : frameworkBranchViolations5) {
                assertUniqueOrCheck(engineLabel, "chk_ai_call_log_framework",
                        () -> insertReturningId(conn, badFwSql));
            }

            // ==================== 四、NOT NULL 物理非空约束全覆盖 ====================
            // 4.1 ai_cache 全部 6 个无默认值非主键必填列 + 显式传 created_at = NULL（共 7 列）
            assertNotNullColumn(engineLabel, "fingerprint", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES (NULL, '抽取', 'v1', 'fake-default', '{}', '{}')
                    """));
            assertNotNullColumn(engineLabel, "call_kind", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES ('%s', NULL, 'v1', 'fake-default', '{}', '{}')
                    """.formatted("c".repeat(64))));
            assertNotNullColumn(engineLabel, "prompt_version", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES ('%s', '抽取', NULL, 'fake-default', '{}', '{}')
                    """.formatted("c".repeat(64))));
            assertNotNullColumn(engineLabel, "model_instance", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES ('%s', '抽取', 'v1', NULL, '{}', '{}')
                    """.formatted("c".repeat(64))));
            assertNotNullColumn(engineLabel, "canonical_input_json", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES ('%s', '抽取', 'v1', 'fake-default', NULL, '{}')
                    """.formatted("c".repeat(64))));
            assertNotNullColumn(engineLabel, "response_json", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES ('%s', '抽取', 'v1', 'fake-default', '{}', NULL)
                    """.formatted("c".repeat(64))));
            assertNotNullColumn(engineLabel, "created_at", () -> insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json, created_at
                    ) VALUES ('%s', '抽取', 'v1', 'fake-default', '{}', '{}', NULL)
                    """.formatted("c".repeat(64))));

            // 4.2 ai_call_log.cache_hit = NULL 非空约束拒绝
            assertNotNullColumn(engineLabel, "cache_hit", () -> insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        prompt, status, call_kind, prompt_version, fingerprint, cache_hit
                    ) VALUES ('缓存命中列空测试', 'SUCCESS', '抽取', 'v1', '%s', NULL)
                    """.formatted(FP_A)));
            assertNotNullColumn(engineLabel, "cache_hit", () -> insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        prompt, status, cache_hit
                    ) VALUES ('直调缓存命中列空测试', 'SUCCESS', NULL)
                    """));
        } finally {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
        }

        return engineLabel + " V12 ai_cache 与 ai_call_log 物理约束反向核对全部通过："
                + "uk_ai_cache_fingerprint、fk_ai_call_log_execution（含悬空外键拦截与 run_execution 物理 DELETE 硬拦截）、"
                + "chk_ai_call_log_framework（直调 5 种单点反例 + 框架 5 种单点反例 + 两分支正向组合）"
                + "及 ai_cache 7 列与 ai_call_log.cache_hit NOT NULL 约束均精确命中";
    }

    private static void assertUniqueOrCheck(String engineLabel, String expectedConstraintLower, SqlRunnable action) {
        SQLException ex = expectSqlException(action);
        assertThat(DbConstraintClassifier.extractConstraintName(ex))
                .as(engineLabel + ": 预期精确命中约束 " + expectedConstraintLower + "，实际异常: " + ex.getMessage())
                .isEqualTo(Optional.of(expectedConstraintLower));
    }

    private static void assertForeignKey(String engineLabel, String expectedFkNameLower, SqlRunnable action) {
        SQLException ex = expectSqlException(action);
        assertThat(DbConstraintClassifier.extractConstraintName(ex))
                .as(engineLabel + ": 外键冲突不应被误分类为 UNIQUE/CHECK (" + expectedFkNameLower + ")")
                .isEmpty();
        boolean isH2Fk = "23506".equals(ex.getSQLState()) || "23503".equals(ex.getSQLState());
        boolean isMySqlFk = "23000".equals(ex.getSQLState())
                && (ex.getErrorCode() == 1451 || ex.getErrorCode() == 1452);
        assertThat(isH2Fk || isMySqlFk)
                .as(engineLabel + ": 外键冲突应返回 H2 23506/23503 或 MySQL 1451/1452，实际 state="
                        + ex.getSQLState() + ", code=" + ex.getErrorCode() + ", msg=" + ex.getMessage())
                .isTrue();
        assertThat(ex.getMessage().toLowerCase(Locale.ROOT))
                .as(engineLabel + ": 外键冲突消息应包含约束名 " + expectedFkNameLower)
                .contains(expectedFkNameLower);
    }

    private static void assertNotNullColumn(String engineLabel, String expectedColumnLower, SqlRunnable action) {
        SQLException ex = expectSqlException(action);
        boolean isH2NotNull = "23502".equals(ex.getSQLState());
        boolean isMySqlNotNull = "23000".equals(ex.getSQLState()) && ex.getErrorCode() == 1048;
        assertThat(isH2NotNull || isMySqlNotNull)
                .as(engineLabel + ": 列 " + expectedColumnLower + " NOT NULL 冲突应返回 H2 23502 或 MySQL 1048，实际 state="
                        + ex.getSQLState() + ", code=" + ex.getErrorCode() + ", msg=" + ex.getMessage())
                .isTrue();
        assertThat(ex.getMessage().toLowerCase(Locale.ROOT))
                .as(engineLabel + ": NOT NULL 报错消息应包含列名 " + expectedColumnLower)
                .contains(expectedColumnLower);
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
