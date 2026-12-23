package me.mzj.baton.lang.src;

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
 * {@code V9} 素材文档表（{@code run_material_doc}）全部 8 项数据库物理约束反向核对器
 * （H2 与 {@code @Tag("mysql")} 真实临时库双端共用，类名不以 {@code Test} 结尾）：
 * <ol>
 *   <li>{@code uk_run_material_doc_no}：同执行重复 {@code doc_no} 命中，跨执行同为 {@code doc_no = 1} 放行；</li>
 *   <li>{@code uk_run_material_doc_replaces}：同执行及跨执行多行 {@code replaces_doc_id = NULL} 放行，两行指向同一非空 {@code replaces_doc_id} 命中；</li>
 *   <li>{@code fk_run_material_doc_execution}：不存在的 {@code execution_id} 被拦截；物理 {@code DELETE FROM run_execution} 被硬拦截且两表数据保留；</li>
 *   <li>{@code fk_run_material_doc_replaces}（R4 物理保护）：不存在的 {@code replaces_doc_id} 被拦截；物理 {@code DELETE FROM run_material_doc} 删除已被替换旧文档被硬拦截；</li>
 *   <li>{@code chk_run_material_doc_no}：{@code doc_no = 0} 与 {@code doc_no = -1} 精确命中；</li>
 *   <li>{@code chk_run_material_doc_char_count}：{@code char_count = 0} 与 {@code char_count = -1} 精确命中；</li>
 *   <li>{@code chk_run_material_doc_source}：{@code USER_SUPPLEMENT} 带非空 {@code replaces_doc_id} 及未知 {@code source_kind = 'EXTERNAL'} 精确命中；</li>
 *   <li>非空列约束：{@code execution_id}、{@code doc_no}、{@code source_kind}、{@code content}、{@code char_count}、{@code created_at} 写入 {@code NULL} 均被拒绝。</li>
 * </ol>
 */
public final class RunMaterialDocConstraintVerification {

    private RunMaterialDocConstraintVerification() {
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        try (Connection conn = dataSource.getConnection()) {
            // 准备最小入口版本与两个执行记录 r01、r02
            long typeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/src_chk/item', 'STATIC')");
            long versionId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '素材约束测试项', '测试句。', '9.18',
                        '2026-12-21 10:00:00', 'SELF', 0
                    )
                    """.formatted(typeDefId));

            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");
            long exec1Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'CREATED')
                    """.formatted(versionId));
            long exec2Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'CREATED')
                    """.formatted(versionId));

            // ==================== 1. uk_run_material_doc_no ====================
            long e1Doc1Id = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 1, 'RAW_DATA', '执行一首份原始材料', 9, NULL)
                    """.formatted(exec1Id));
            assertThat(e1Doc1Id).isPositive();

            // 同执行重复 doc_no = 1 -> 精确命中 uk_run_material_doc_no
            SQLException dupDocNoEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 1, 'USER_SUPPLEMENT', '重复文档号', 5, NULL)
                    """.formatted(exec1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(dupDocNoEx))
                    .as(engineLabel + ": 同执行重复 doc_no 应精确命中 uk_run_material_doc_no")
                    .isEqualTo(Optional.of("uk_run_material_doc_no"));

            // 跨不同执行同为 doc_no = 1 -> 正常放行（同时验证跨执行多行 replaces_doc_id = NULL 放行）
            long e2Doc1Id = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 1, 'RAW_DATA', '执行二首份原始材料', 9, NULL)
                    """.formatted(exec2Id));
            assertThat(e2Doc1Id).isPositive();

            // ==================== 2. uk_run_material_doc_replaces ====================
            // 同执行插入第二行 replaces_doc_id = NULL -> 正常放行
            long e1Doc2NullReplaceId = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 2, 'USER_SUPPLEMENT', '同执行第二个NULL替换列', 13, NULL)
                    """.formatted(exec1Id));
            assertThat(e1Doc2NullReplaceId).isPositive();

            // 首次替换 e1Doc1Id -> 正常放行
            long e1Doc3Replaces1Id = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 3, 'RAW_DATA', '替换首份文档的新原始数据', 12, %d)
                    """.formatted(exec1Id, e1Doc1Id));
            assertThat(e1Doc3Replaces1Id).isPositive();

            // 第二行再次指向同一非空 replaces_doc_id (e1Doc1Id) -> 精确命中 uk_run_material_doc_replaces
            SQLException dupReplaceEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 4, 'RAW_DATA', '试图二次分叉替换同一旧文档', 13, %d)
                    """.formatted(exec1Id, e1Doc1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(dupReplaceEx))
                    .as(engineLabel + ": 两行指向同一 replaces_doc_id 应精确命中 uk_run_material_doc_replaces")
                    .isEqualTo(Optional.of("uk_run_material_doc_replaces"));

            // ==================== 3. fk_run_material_doc_execution ====================
            SQLException missingExecFkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (999999999, 1, 'RAW_DATA', '悬空执行外键', 6)
                    """));
            assertThat(DbConstraintClassifier.extractConstraintName(missingExecFkEx)).isEmpty();
            assertThat(missingExecFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_material_doc_execution");

            // 对已登记素材的 run_execution 执行物理 DELETE -> 被 fk_run_material_doc_execution 硬拦截且两表数据保留
            SQLException deleteExecWithDocsFkEx = expectSqlException(() -> executeUpdate(conn,
                    "DELETE FROM run_execution WHERE id = " + exec2Id));
            assertThat(DbConstraintClassifier.extractConstraintName(deleteExecWithDocsFkEx)).isEmpty();
            assertThat(deleteExecWithDocsFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_material_doc_execution");
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_execution WHERE id = " + exec2Id)).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_material_doc WHERE id = " + e2Doc1Id)).isEqualTo(1L);

            // ==================== 4. fk_run_material_doc_replaces（R4 物理保护） ====================
            SQLException missingReplaceFkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 4, 'RAW_DATA', '悬空替换文档外键', 8, 999999999)
                    """.formatted(exec1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(missingReplaceFkEx)).isEmpty();
            assertThat(missingReplaceFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_material_doc_replaces");

            // 对已被新文档替换的旧文档（e1Doc1Id）执行物理 DELETE -> 被 fk_run_material_doc_replaces 硬拦截且旧文档完好保留
            SQLException deleteReplacedOldDocFkEx = expectSqlException(() -> executeUpdate(conn,
                    "DELETE FROM run_material_doc WHERE id = " + e1Doc1Id));
            assertThat(DbConstraintClassifier.extractConstraintName(deleteReplacedOldDocFkEx)).isEmpty();
            assertThat(deleteReplacedOldDocFkEx.getMessage().toLowerCase(Locale.ROOT))
                    .contains("fk_run_material_doc_replaces");
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_material_doc WHERE id = " + e1Doc1Id))
                    .as(engineLabel + ": 已被替换的旧文档物理删除被拒后必须完好保留（R4）")
                    .isEqualTo(1L);

            // ==================== 5. chk_run_material_doc_no ====================
            for (int badDocNo : new int[]{0, -1}) {
                SQLException badDocNoEx = expectSqlException(() -> insertReturningId(conn, """
                        INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                        VALUES (%d, %d, 'RAW_DATA', '非法文档号', 5)
                        """.formatted(exec1Id, badDocNo)));
                assertThat(DbConstraintClassifier.extractConstraintName(badDocNoEx))
                        .as(engineLabel + ": doc_no=" + badDocNo + " 应精确命中 chk_run_material_doc_no")
                        .isEqualTo(Optional.of("chk_run_material_doc_no"));
            }

            // ==================== 6. chk_run_material_doc_char_count ====================
            for (int badCharCount : new int[]{0, -1}) {
                SQLException badCharCountEx = expectSqlException(() -> insertReturningId(conn, """
                        INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                        VALUES (%d, 10, 'RAW_DATA', '非法字符计数', %d)
                        """.formatted(exec1Id, badCharCount)));
                assertThat(DbConstraintClassifier.extractConstraintName(badCharCountEx))
                        .as(engineLabel + ": char_count=" + badCharCount + " 应精确命中 chk_run_material_doc_char_count")
                        .isEqualTo(Optional.of("chk_run_material_doc_char_count"));
            }

            // ==================== 7. chk_run_material_doc_source ====================
            // ① USER_SUPPLEMENT 携带非空 replaces_doc_id
            SQLException suppWithReplaceEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 11, 'USER_SUPPLEMENT', '补充文档误带替换外键', 10, %d)
                    """.formatted(exec1Id, e1Doc3Replaces1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(suppWithReplaceEx))
                    .as(engineLabel + ": USER_SUPPLEMENT 携带非空 replaces_doc_id 应精确命中 chk_run_material_doc_source")
                    .isEqualTo(Optional.of("chk_run_material_doc_source"));

            // ② 未知 source_kind = 'EXTERNAL'（replaces_doc_id 为 NULL）
            SQLException badSourceNullRepEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 12, 'EXTERNAL', '未知来源无替换', 7, NULL)
                    """.formatted(exec1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(badSourceNullRepEx))
                    .as(engineLabel + ": 未知 source_kind(NULL replaces_doc_id) 应精确命中 chk_run_material_doc_source")
                    .isEqualTo(Optional.of("chk_run_material_doc_source"));

            // ③ 未知 source_kind = 'EXTERNAL'（replaces_doc_id 非空）
            SQLException badSourceWithRepEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, replaces_doc_id)
                    VALUES (%d, 13, 'EXTERNAL', '未知来源带替换', 7, %d)
                    """.formatted(exec1Id, e1Doc3Replaces1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(badSourceWithRepEx))
                    .as(engineLabel + ": 未知 source_kind(非空 replaces_doc_id) 应精确命中 chk_run_material_doc_source")
                    .isEqualTo(Optional.of("chk_run_material_doc_source"));

            // ==================== 8. 非空列约束 ====================
            expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count) "
                            + "VALUES (NULL, 20, 'RAW_DATA', '空执行列', 4)"));
            expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count) "
                            + "VALUES (" + exec1Id + ", NULL, 'RAW_DATA', '空序号列', 4)"));
            expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count) "
                            + "VALUES (" + exec1Id + ", 21, NULL, '空来源列', 4)"));
            expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count) "
                            + "VALUES (" + exec1Id + ", 22, 'RAW_DATA', NULL, 4)"));
            expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count) "
                            + "VALUES (" + exec1Id + ", 23, 'RAW_DATA', '空字数列', NULL)"));
            expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count, created_at) "
                            + "VALUES (" + exec1Id + ", 24, 'RAW_DATA', '空时间列', 4, NULL)"));
        } finally {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            }
        }

        return engineLabel + " run_material_doc 物理约束反向核对全部通过：uk_run_material_doc_no、uk_run_material_doc_replaces、"
                + "fk_run_material_doc_execution（含物理 DELETE 拦截）、fk_run_material_doc_replaces（含 R4 旧文档物理 DELETE 拦截）、"
                + "chk_run_material_doc_no、chk_run_material_doc_char_count、chk_run_material_doc_source 及 6 列非空约束均精确命中";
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
