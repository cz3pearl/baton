package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 步骤 5.8 {@code V13} 未归属素材片段记录表（{@code run_unassigned}）物理约束双端共享反向核对器
 * （H2 与 {@code @Tag("mysql")} 真实临时库共用，类名不以 {@code Test} 结尾，遵守 {@code DEC-20261220-02} / {@code DEC-20261221-01}）：
 * <ol>
 *   <li>{@link DatabaseMetaData} 元数据核对：精确 14 列顺序、类型、列宽（{@code status} 16、{@code eliminated_by_field_ident} 64）、
 *       可空性与 5 条无级联外键定义；</li>
 *   <li>{@code uk_run_unassigned_inst_seq}：同实例重复 {@code seq = 1} 被唯一键拒绝；跨实例相同 {@code seq = 1} 及多行
 *       {@code reported_problem_id = NULL} 允许共存；</li>
 *   <li>{@code uk_run_unassigned_problem}：两条 {@code REPORTED} 记录指向同一 {@code reported_problem_id} 被唯一键拒绝；</li>
 *   <li>5 条无级联外键（{@code fk_run_unassigned_execution}、{@code fk_run_unassigned_instance}、{@code fk_run_unassigned_doc}、
 *       {@code fk_run_unassigned_elim_instance}、{@code fk_run_unassigned_problem}）：指向不存在的目标主键 ID 被拒绝，
 *       且对被引用父行直接执行 {@code DELETE} 被零级联外键硬拦截并保留原父子数据；</li>
 *   <li>{@code chk_run_unassigned_seq}：{@code seq = 0} 与 {@code seq = -1} 被拒绝；</li>
 *   <li>{@code chk_run_unassigned_range}：{@code start_pos = 0}、{@code start_pos = -1} 与 {@code end_pos < start_pos} 被拒绝；</li>
 *   <li>{@code chk_run_unassigned_status}：非法未知状态、{@code PENDING} 4 种单点违规、{@code ELIMINATED} 4 种单点违规
 *       （含 {@code IS NOT NULL} 三值逻辑拦截）、{@code REPORTED} 4 种单点违规（含 {@code IS NOT NULL} 三值逻辑拦截）
 *       共 13 组单点状态违规全部精确命中；</li>
 *   <li>8 个业务 {@code NOT NULL} 列（{@code execution_id}、{@code instance_id}、{@code seq}、{@code material_doc_id}、
 *       {@code start_pos}、{@code end_pos}、{@code status}、{@code eliminated}）及时间戳列显式传 {@code NULL} 的独立单点反例拦截，
 *       以及 {@code status}/{@code eliminated_by_field_ident} 列宽超限拦截。</li>
 * </ol>
 */
public final class RunUnassignedConstraintVerification {

    private static final List<String> EXPECTED_14_COLUMNS = List.of(
            "id",
            "execution_id",
            "instance_id",
            "seq",
            "material_doc_id",
            "start_pos",
            "end_pos",
            "status",
            "eliminated",
            "eliminated_by_instance_id",
            "eliminated_by_field_ident",
            "reported_problem_id",
            "created_at",
            "updated_at"
    );

    private RunUnassignedConstraintVerification() {
    }

    public static String verifyAll(DataSource dataSource) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            return verifyAll(conn);
        }
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            return verifyAll(conn, engineLabel);
        }
    }

    public static String verifyAll(Connection conn) throws Exception {
        String product = conn.getMetaData().getDatabaseProductName();
        String engineLabel = (product == null || product.isBlank()) ? "DB" : product;
        return verifyAll(conn, engineLabel);
    }

    public static String verifyAll(Connection conn, String engineLabel) throws Exception {
        verifyMetadata(conn, engineLabel);

        boolean origAutoCommit = conn.getAutoCommit();
        try {
            conn.setAutoCommit(true);
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            conn.setAutoCommit(false);

            // 准备最小静态入口类型版本与隔离父表行，确保每条外键 DELETE 反向测试均只由目标外键单独拦截
            long entryTypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/recon_chk/entry', 'STATIC')");
            long entryVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '未归属约束测试入口', '测试句。', '9.19',
                        '2026-12-29 08:00:00', 'SELF', 0
                    )
                    """.formatted(entryTypeDefId));

            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (3, 'r03', 'INSTANCE')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (4, 'r04', 'INSTANCE')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (5, 'r05', 'INSTANCE')");

            long exec1Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'RUNNING')
                    """.formatted(entryVerId));
            long execOnlyForFkId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'RUNNING')
                    """.formatted(entryVerId));

            long doc1Id = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 1, 'RAW_DATA', '还原检查未归属物理约束核对素材原文', 17)
                    """.formatted(exec1Id));
            long docOnlyForFkId = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 2, 'RAW_DATA', '仅未归属外键删除保护核对文档', 14)
                    """.formatted(exec1Id));

            long rootInstId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES (
                        'r01', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec1Id, entryVerId));
            long childInstId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        'r03', %d, %d, 'sub', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec1Id, rootInstId, entryVerId));
            long instOnlyForInstanceFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        'r04', %d, %d, 'fk_inst_slot', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec1Id, rootInstId, entryVerId));
            long instOnlyForElimFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        'r05', %d, %d, 'fk_elim_slot', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec1Id, rootInstId, entryVerId));

            long prob1Id = insertUnassignedProblem(conn, exec1Id, 1, childInstId, "上报问题一");
            long probFreeId = insertUnassignedProblem(conn, exec1Id, 2, childInstId, "空闲未绑定上报问题二");
            long probOnlyForFkId = insertUnassignedProblem(conn, exec1Id, 3, childInstId, "仅外键删除保护问题三");

            conn.commit();

            // ==================== 一、三态正向基线与 uk_run_unassigned_inst_seq / 多行 NULL 共存 ====================
            long pending1Id = insertReturningId(conn, """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                        status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident, reported_problem_id
                    ) VALUES (%d, %d, 1, %d, 1, 4, 'PENDING', 0, NULL, NULL, NULL)
                    """.formatted(exec1Id, childInstId, doc1Id));
            long eliminated2Id = insertReturningId(conn, """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                        status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident, reported_problem_id
                    ) VALUES (%d, %d, 2, %d, 5, 8, 'ELIMINATED', 1, %d, 'title', NULL)
                    """.formatted(exec1Id, childInstId, doc1Id, rootInstId));
            // 跨实例同为 seq = 1 且多行 reported_problem_id = NULL 正常共存
            long rootPending1Id = insertReturningId(conn, """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                        status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident, reported_problem_id
                    ) VALUES (%d, %d, 1, %d, 9, 9, 'PENDING', 0, NULL, NULL, NULL)
                    """.formatted(exec1Id, rootInstId, doc1Id));
            long reported3Id = insertReturningId(conn, """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                        status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident, reported_problem_id
                    ) VALUES (%d, %d, 3, %d, 10, 12, 'REPORTED', 0, NULL, NULL, %d)
                    """.formatted(exec1Id, childInstId, doc1Id, prob1Id));
            assertThat(pending1Id).isPositive();
            assertThat(eliminated2Id).isPositive();
            assertThat(rootPending1Id).isPositive();
            assertThat(reported3Id).isPositive();
            conn.commit();

            // 同实例重复 seq = 1 -> 精确命中 uk_run_unassigned_inst_seq
            assertUniqueOrCheckInSavepoint(conn, engineLabel, "uk_run_unassigned_inst_seq", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 1, %d, 13, 15, 'PENDING', 0)
                            """.formatted(exec1Id, childInstId, doc1Id)));

            // ==================== 二、uk_run_unassigned_problem ====================
            // 两条 REPORTED 记录指向同一 reported_problem_id -> 精确命中 uk_run_unassigned_problem
            assertUniqueOrCheckInSavepoint(conn, engineLabel, "uk_run_unassigned_problem", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                                status, eliminated, reported_problem_id
                            ) VALUES (%d, %d, 2, %d, 13, 15, 'REPORTED', 0, %d)
                            """.formatted(exec1Id, rootInstId, doc1Id, prob1Id)));

            // ==================== 三、5 条零级联动作外键（悬空主键拒绝 + 父行物理 DELETE 拦截） ====================
            // 3.1 fk_run_unassigned_execution
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_unassigned_execution", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (999999999, %d, 10, %d, 1, 2, 'PENDING', 0)
                            """.formatted(rootInstId, doc1Id)));
            verifyParentDeleteBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_unassigned_execution",
                    """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                    ) VALUES (%d, %d, 10, %d, 1, 2, 'PENDING', 0)
                    """.formatted(execOnlyForFkId, rootInstId, doc1Id),
                    "run_execution",
                    execOnlyForFkId
            );

            // 3.2 fk_run_unassigned_instance
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_unassigned_instance", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, 999999999, 10, %d, 1, 2, 'PENDING', 0)
                            """.formatted(exec1Id, doc1Id)));
            verifyParentDeleteBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_unassigned_instance",
                    """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                    ) VALUES (%d, %d, 1, %d, 1, 2, 'PENDING', 0)
                    """.formatted(exec1Id, instOnlyForInstanceFkId, doc1Id),
                    "run_instance",
                    instOnlyForInstanceFkId
            );

            // 3.3 fk_run_unassigned_doc
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_unassigned_doc", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 10, 999999999, 1, 2, 'PENDING', 0)
                            """.formatted(exec1Id, rootInstId)));
            verifyParentDeleteBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_unassigned_doc",
                    """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                    ) VALUES (%d, %d, 10, %d, 1, 2, 'PENDING', 0)
                    """.formatted(exec1Id, rootInstId, docOnlyForFkId),
                    "run_material_doc",
                    docOnlyForFkId
            );

            // 3.4 fk_run_unassigned_elim_instance
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_unassigned_elim_instance", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                                status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident
                            ) VALUES (%d, %d, 10, %d, 1, 2, 'ELIMINATED', 1, 999999999, 'title')
                            """.formatted(exec1Id, childInstId, doc1Id)));
            verifyParentDeleteBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_unassigned_elim_instance",
                    """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                        status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident
                    ) VALUES (%d, %d, 10, %d, 1, 2, 'ELIMINATED', 1, %d, 'title')
                    """.formatted(exec1Id, childInstId, doc1Id, instOnlyForElimFkId),
                    "run_instance",
                    instOnlyForElimFkId
            );

            // 3.5 fk_run_unassigned_problem
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_unassigned_problem", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                                status, eliminated, reported_problem_id
                            ) VALUES (%d, %d, 10, %d, 1, 2, 'REPORTED', 0, 999999999)
                            """.formatted(exec1Id, childInstId, doc1Id)));
            verifyParentDeleteBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_unassigned_problem",
                    """
                    INSERT INTO run_unassigned (
                        execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                        status, eliminated, reported_problem_id
                    ) VALUES (%d, %d, 10, %d, 1, 2, 'REPORTED', 0, %d)
                    """.formatted(exec1Id, childInstId, doc1Id, probOnlyForFkId),
                    "run_problem",
                    probOnlyForFkId
            );

            // ==================== 四、chk_run_unassigned_seq ====================
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_unassigned_seq", () ->
                        insertReturningId(conn, """
                                INSERT INTO run_unassigned (
                                    execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                                ) VALUES (%d, %d, %d, %d, 1, 2, 'PENDING', 0)
                                """.formatted(exec1Id, rootInstId, badSeq, doc1Id)));
            }

            // ==================== 五、chk_run_unassigned_range ====================
            int[][] badRanges = new int[][]{
                    {0, 5},
                    {-1, 5},
                    {5, 4}
            };
            for (int[] range : badRanges) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_unassigned_range", () ->
                        insertReturningId(conn, """
                                INSERT INTO run_unassigned (
                                    execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                                ) VALUES (%d, %d, 20, %d, %d, %d, 'PENDING', 0)
                                """.formatted(exec1Id, rootInstId, doc1Id, range[0], range[1])));
            }

            // ==================== 六、chk_run_unassigned_status（13 组单点状态违规） ====================
            String[] statusViolations13 = new String[]{
                    // (1) 非法未知 status = 'UNKNOWN'（其余保持 PENDING 合法取值）
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'UNKNOWN'", "0", "NULL", "NULL", "NULL"),
                    // (2) PENDING 但 eliminated = 1
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'PENDING'", "1", "NULL", "NULL", "NULL"),
                    // (3) PENDING 但携带非空 eliminated_by_instance_id
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'PENDING'", "0", Long.toString(rootInstId), "NULL", "NULL"),
                    // (4) PENDING 但携带非空 eliminated_by_field_ident
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'PENDING'", "0", "NULL", "'title'", "NULL"),
                    // (5) PENDING 但携带非空 reported_problem_id（使用未被占用的 probFreeId 确保唯一键放行）
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'PENDING'", "0", "NULL", "NULL", Long.toString(probFreeId)),
                    // (6) ELIMINATED 但 eliminated = 0
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'ELIMINATED'", "0", Long.toString(rootInstId), "'title'", "NULL"),
                    // (7) ELIMINATED 但 eliminated_by_instance_id IS NULL（验证 IS NOT NULL 显式三值逻辑拦截）
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'ELIMINATED'", "1", "NULL", "'title'", "NULL"),
                    // (8) ELIMINATED 但 eliminated_by_field_ident IS NULL（验证 IS NOT NULL 显式三值逻辑拦截）
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'ELIMINATED'", "1", Long.toString(rootInstId), "NULL", "NULL"),
                    // (9) ELIMINATED 但携带非空 reported_problem_id
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'ELIMINATED'", "1", Long.toString(rootInstId), "'title'", Long.toString(probFreeId)),
                    // (10) REPORTED 但 eliminated = 1
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'REPORTED'", "1", "NULL", "NULL", Long.toString(probFreeId)),
                    // (11) REPORTED 但 reported_problem_id IS NULL（验证 IS NOT NULL 显式三值逻辑拦截）
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'REPORTED'", "0", "NULL", "NULL", "NULL"),
                    // (12) REPORTED 但携带非空 eliminated_by_instance_id
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'REPORTED'", "0", Long.toString(rootInstId), "NULL", Long.toString(probFreeId)),
                    // (13) REPORTED 但携带非空 eliminated_by_field_ident
                    buildStatusInsertSql(exec1Id, childInstId, 100, doc1Id,
                            "'REPORTED'", "0", "NULL", "'title'", Long.toString(probFreeId))
            };
            assertThat(statusViolations13).hasSize(13);
            for (int i = 0; i < statusViolations13.length; i++) {
                String badStatusSql = statusViolations13[i];
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_unassigned_status",
                        () -> insertReturningId(conn, badStatusSql));
            }

            // ==================== 七、8 个业务 NOT NULL 列 + 时间戳列独立单点反例拦截 ====================
            assertNotNullColumnInSavepoint(conn, engineLabel, "execution_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (NULL, %d, 200, %d, 1, 2, 'PENDING', 0)
                            """.formatted(rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "instance_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, NULL, 200, %d, 1, 2, 'PENDING', 0)
                            """.formatted(exec1Id, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "seq", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, NULL, %d, 1, 2, 'PENDING', 0)
                            """.formatted(exec1Id, rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "material_doc_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 200, NULL, 1, 2, 'PENDING', 0)
                            """.formatted(exec1Id, rootInstId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "start_pos", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 200, %d, NULL, 2, 'PENDING', 0)
                            """.formatted(exec1Id, rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "end_pos", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 200, %d, 1, NULL, 'PENDING', 0)
                            """.formatted(exec1Id, rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "status", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 200, %d, 1, 2, NULL, 0)
                            """.formatted(exec1Id, rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "eliminated", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 200, %d, 1, 2, 'PENDING', NULL)
                            """.formatted(exec1Id, rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "created_at", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                                status, eliminated, created_at
                            ) VALUES (%d, %d, 200, %d, 1, 2, 'PENDING', 0, NULL)
                            """.formatted(exec1Id, rootInstId, doc1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "updated_at", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                                status, eliminated, updated_at
                            ) VALUES (%d, %d, 200, %d, 1, 2, 'PENDING', 0, NULL)
                            """.formatted(exec1Id, rootInstId, doc1Id)));

            // ==================== 八、VARCHAR 列宽边界与超限拦截 ====================
            Savepoint exact64Sp = conn.setSavepoint();
            try {
                long exact64Id = insertReturningId(conn, """
                        INSERT INTO run_unassigned (
                            execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                            status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident
                        ) VALUES (%d, %d, 300, %d, 1, 2, 'ELIMINATED', 1, %d, '%s')
                        """.formatted(exec1Id, childInstId, doc1Id, rootInstId, "f".repeat(64)));
                assertThat(exact64Id).isPositive();
            } finally {
                conn.rollback(exact64Sp);
            }

            assertValueTooLongInSavepoint(conn, engineLabel, "eliminated_by_field_ident(65)", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                                status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident
                            ) VALUES (%d, %d, 300, %d, 1, 2, 'ELIMINATED', 1, %d, '%s')
                            """.formatted(exec1Id, childInstId, doc1Id, rootInstId, "f".repeat(65))));
            assertValueTooLongInSavepoint(conn, engineLabel, "status(17)", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_unassigned (
                                execution_id, instance_id, seq, material_doc_id, start_pos, end_pos, status, eliminated
                            ) VALUES (%d, %d, 300, %d, 1, 2, '%s', 0)
                            """.formatted(exec1Id, childInstId, doc1Id, "S".repeat(17))));
        } finally {
            try {
                if (!conn.getAutoCommit()) {
                    conn.rollback();
                }
            } finally {
                conn.setAutoCommit(true);
                try {
                    TypeLibraryTestCleaner.clearAllTypeTables(conn);
                } finally {
                    conn.setAutoCommit(origAutoCommit);
                }
            }
        }

        return engineLabel + " V13 run_unassigned 物理约束反向核对全部通过："
                + "14 列元数据、uk_run_unassigned_inst_seq、uk_run_unassigned_problem（含多行 NULL 共存）、"
                + "5 条零级联外键（含悬空主键拒绝与父行物理 DELETE 硬拦截）、"
                + "chk_run_unassigned_seq、chk_run_unassigned_range、chk_run_unassigned_status（13 组单点状态违规）"
                + "及 8 个业务 NOT NULL 列与列宽边界均精确命中";
    }

    private static void verifyMetadata(Connection conn, String engineLabel) throws SQLException {
        List<ColumnMeta> cols = readColumnMetadata(conn, "run_unassigned");
        assertThat(cols.stream().map(ColumnMeta::name).toList())
                .as(engineLabel + ": run_unassigned 必须精确包含固定顺序的 14 列")
                .containsExactlyElementsOf(EXPECTED_14_COLUMNS);

        Map<String, ColumnMeta> byName = new LinkedHashMap<>();
        for (ColumnMeta col : cols) {
            byName.put(col.name(), col);
        }

        for (String bigIntNotNullCol : List.of("id", "execution_id", "instance_id", "material_doc_id")) {
            ColumnMeta cm = byName.get(bigIntNotNullCol);
            assertThat(cm.typeNameUpper()).as(engineLabel + ": " + bigIntNotNullCol).contains("BIGINT");
            assertThat(cm.nullable()).as(engineLabel + ": " + bigIntNotNullCol + " NOT NULL").isFalse();
        }
        for (String intNotNullCol : List.of("seq", "start_pos", "end_pos")) {
            ColumnMeta cm = byName.get(intNotNullCol);
            assertThat(cm.typeNameUpper()).as(engineLabel + ": " + intNotNullCol).contains("INT");
            assertThat(cm.nullable()).as(engineLabel + ": " + intNotNullCol + " NOT NULL").isFalse();
        }

        ColumnMeta statusCol = byName.get("status");
        assertThat(statusCol.typeNameUpper()).contains("CHAR");
        assertThat(statusCol.columnSize()).isEqualTo(16);
        assertThat(statusCol.nullable()).isFalse();

        ColumnMeta eliminatedCol = byName.get("eliminated");
        assertThat(eliminatedCol.typeNameUpper()).contains("TINYINT");
        assertThat(eliminatedCol.nullable()).isFalse();

        ColumnMeta elimInstCol = byName.get("eliminated_by_instance_id");
        assertThat(elimInstCol.typeNameUpper()).contains("BIGINT");
        assertThat(elimInstCol.nullable()).isTrue();

        ColumnMeta elimFieldCol = byName.get("eliminated_by_field_ident");
        assertThat(elimFieldCol.typeNameUpper()).contains("CHAR");
        assertThat(elimFieldCol.columnSize()).isEqualTo(64);
        assertThat(elimFieldCol.nullable()).isTrue();

        ColumnMeta reportedProbCol = byName.get("reported_problem_id");
        assertThat(reportedProbCol.typeNameUpper()).contains("BIGINT");
        assertThat(reportedProbCol.nullable()).isTrue();

        for (String tsColName : List.of("created_at", "updated_at")) {
            ColumnMeta tsCol = byName.get(tsColName);
            assertThat(tsCol.typeNameUpper()).containsAnyOf("DATETIME", "TIMESTAMP");
            assertThat(tsCol.nullable()).isFalse();
        }

        // 核对 5 条无级联动作外键元数据
        Map<String, ImportedFkMeta> fks = readImportedForeignKeysLower(conn, "run_unassigned");
        assertThat(fks.keySet()).containsExactlyInAnyOrder(
                "fk_run_unassigned_execution",
                "fk_run_unassigned_instance",
                "fk_run_unassigned_doc",
                "fk_run_unassigned_elim_instance",
                "fk_run_unassigned_problem"
        );
        assertFkTargetAndNoCascade(engineLabel, fks.get("fk_run_unassigned_execution"),
                "execution_id", "run_execution", "id");
        assertFkTargetAndNoCascade(engineLabel, fks.get("fk_run_unassigned_instance"),
                "instance_id", "run_instance", "id");
        assertFkTargetAndNoCascade(engineLabel, fks.get("fk_run_unassigned_doc"),
                "material_doc_id", "run_material_doc", "id");
        assertFkTargetAndNoCascade(engineLabel, fks.get("fk_run_unassigned_elim_instance"),
                "eliminated_by_instance_id", "run_instance", "id");
        assertFkTargetAndNoCascade(engineLabel, fks.get("fk_run_unassigned_problem"),
                "reported_problem_id", "run_problem", "id");
    }

    private static void assertFkTargetAndNoCascade(
            String engineLabel,
            ImportedFkMeta fk,
            String expectedFkCol,
            String expectedPkTable,
            String expectedPkCol
    ) {
        assertThat(fk.fkColumn()).as(engineLabel + ": " + fk.name() + " FKCOLUMN").isEqualTo(expectedFkCol);
        assertThat(fk.pkTable()).as(engineLabel + ": " + fk.name() + " PKTABLE").isEqualTo(expectedPkTable);
        assertThat(fk.pkColumn()).as(engineLabel + ": " + fk.name() + " PKCOLUMN").isEqualTo(expectedPkCol);
        assertThat(fk.deleteRule())
                .as(engineLabel + ": " + fk.name() + " 严禁 ON DELETE CASCADE/SET NULL")
                .isNotIn((short) DatabaseMetaData.importedKeyCascade, (short) DatabaseMetaData.importedKeySetNull);
        assertThat(fk.updateRule())
                .as(engineLabel + ": " + fk.name() + " 严禁 ON UPDATE CASCADE/SET NULL")
                .isNotIn((short) DatabaseMetaData.importedKeyCascade, (short) DatabaseMetaData.importedKeySetNull);
    }

    private static String buildStatusInsertSql(
            long execId,
            long instanceId,
            int seq,
            long docId,
            String statusSqlLiteral,
            String eliminatedSqlLiteral,
            String elimInstSqlLiteral,
            String elimFieldSqlLiteral,
            String reportedProbSqlLiteral
    ) {
        return """
                INSERT INTO run_unassigned (
                    execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                    status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident, reported_problem_id
                ) VALUES (%d, %d, %d, %d, 1, 2, %s, %s, %s, %s, %s)
                """.formatted(
                execId,
                instanceId,
                seq,
                docId,
                statusSqlLiteral,
                eliminatedSqlLiteral,
                elimInstSqlLiteral,
                elimFieldSqlLiteral,
                reportedProbSqlLiteral
        );
    }

    private static long insertUnassignedProblem(
            Connection conn,
            long execId,
            int problemNo,
            long instanceId,
            String reason
    ) throws SQLException {
        return insertReturningId(conn, """
                INSERT INTO run_problem (
                    execution_id, problem_no, kind, position_kind, instance_id,
                    found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                    hand_to, outcome, resolved_at
                ) VALUES (
                    %d, %d, 'UNASSIGNED', 'INSTANCE', %d,
                    'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', '未归属信息', '%s',
                    'DESIGN', 'HANDED_TO_DESIGN', '2026-12-29 08:05:00'
                )
                """.formatted(execId, problemNo, instanceId, reason));
    }

    private static void verifyParentDeleteBlockedByForeignKey(
            Connection conn,
            String engineLabel,
            String expectedFkNameLower,
            String insertUnassignedSql,
            String parentTable,
            long isolatedParentId
    ) throws SQLException {
        Savepoint outerSp = conn.setSavepoint();
        try {
            long uaId = insertReturningId(conn, insertUnassignedSql);
            assertThat(uaId).isPositive();

            assertForeignKeyInSavepoint(conn, engineLabel, expectedFkNameLower, () ->
                    executeUpdate(conn, "DELETE FROM " + parentTable + " WHERE id = " + isolatedParentId));

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM " + parentTable + " WHERE id = " + isolatedParentId))
                    .as(engineLabel + ": 被 " + expectedFkNameLower + " 引用的 " + parentTable + " 父行删除被拒后必须保留")
                    .isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_unassigned WHERE id = " + uaId))
                    .isEqualTo(1L);
        } finally {
            conn.rollback(outerSp);
        }
    }

    private static void assertUniqueOrCheckInSavepoint(
            Connection conn,
            String engineLabel,
            String expectedConstraintLower,
            SqlRunnable action
    ) throws SQLException {
        SQLException ex = expectSqlExceptionInSavepoint(conn, action);
        assertThat(DbConstraintClassifier.extractConstraintName(ex))
                .as(engineLabel + ": 预期精确命中约束 " + expectedConstraintLower + "，实际异常: " + ex.getMessage())
                .isEqualTo(Optional.of(expectedConstraintLower));
    }

    private static void assertForeignKeyInSavepoint(
            Connection conn,
            String engineLabel,
            String expectedFkNameLower,
            SqlRunnable action
    ) throws SQLException {
        SQLException ex = expectSqlExceptionInSavepoint(conn, action);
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

    private static void assertNotNullColumnInSavepoint(
            Connection conn,
            String engineLabel,
            String expectedColumnLower,
            SqlRunnable action
    ) throws SQLException {
        SQLException ex = expectSqlExceptionInSavepoint(conn, action);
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

    private static void assertValueTooLongInSavepoint(
            Connection conn,
            String engineLabel,
            String label,
            SqlRunnable action
    ) throws SQLException {
        SQLException ex = expectSqlExceptionInSavepoint(conn, action);
        assertThat(DbConstraintClassifier.isValueTooLong(ex))
                .as(engineLabel + ": " + label + " 超过列宽应触发字符串超长异常，实际 state="
                        + ex.getSQLState() + ", code=" + ex.getErrorCode() + ", msg=" + ex.getMessage())
                .isTrue();
    }

    private static SQLException expectSqlExceptionInSavepoint(Connection conn, SqlRunnable action)
            throws SQLException {
        Savepoint sp = conn.setSavepoint();
        boolean caught = false;
        try {
            action.run();
        } catch (SQLException ex) {
            caught = true;
            conn.rollback(sp);
            return ex;
        }
        conn.rollback(sp);
        if (!caught) {
            fail("预期数据库应抛出约束冲突 SQLException，实际却执行成功");
        }
        return null;
    }

    private record ColumnMeta(
            int ordinal,
            String name,
            String typeNameUpper,
            int columnSize,
            boolean nullable
    ) {
    }

    private record ImportedFkMeta(
            String name,
            String fkColumn,
            String pkTable,
            String pkColumn,
            short updateRule,
            short deleteRule
    ) {
    }

    private static List<ColumnMeta> readColumnMetadata(Connection conn, String tableName) throws SQLException {
        List<ColumnMeta> cols = new ArrayList<>();
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), null, null)) {
            while (rs.next()) {
                String tbl = rs.getString("TABLE_NAME");
                if (tbl != null && tbl.equalsIgnoreCase(tableName)) {
                    String col = rs.getString("COLUMN_NAME");
                    int ordinal = rs.getInt("ORDINAL_POSITION");
                    String typeName = rs.getString("TYPE_NAME");
                    int colSize = rs.getInt("COLUMN_SIZE");
                    int nullableFlag = rs.getInt("NULLABLE");
                    if (col != null) {
                        cols.add(new ColumnMeta(
                                ordinal,
                                col.toLowerCase(Locale.ROOT),
                                typeName == null ? "" : typeName.toUpperCase(Locale.ROOT),
                                colSize,
                                nullableFlag != DatabaseMetaData.columnNoNulls
                        ));
                    }
                }
            }
        }
        cols.sort(Comparator.comparingInt(ColumnMeta::ordinal));
        for (int i = 0; i < cols.size(); i++) {
            assertThat(cols.get(i).ordinal())
                    .as(tableName + " 列 ORDINAL_POSITION 必须从 1 连续递增")
                    .isEqualTo(i + 1);
        }
        return cols;
    }

    private static Map<String, ImportedFkMeta> readImportedForeignKeysLower(Connection conn, String tableName)
            throws SQLException {
        Map<String, ImportedFkMeta> out = new LinkedHashMap<>();
        DatabaseMetaData meta = conn.getMetaData();
        for (String candidateTable : List.of(tableName.toLowerCase(Locale.ROOT), tableName.toUpperCase(Locale.ROOT))) {
            try (ResultSet rs = meta.getImportedKeys(conn.getCatalog(), conn.getSchema(), candidateTable)) {
                while (rs.next()) {
                    String fkName = rs.getString("FK_NAME");
                    String fkTable = rs.getString("FKTABLE_NAME");
                    String fkCol = rs.getString("FKCOLUMN_NAME");
                    String pkTable = rs.getString("PKTABLE_NAME");
                    String pkCol = rs.getString("PKCOLUMN_NAME");
                    short updateRule = rs.getShort("UPDATE_RULE");
                    short deleteRule = rs.getShort("DELETE_RULE");
                    if (fkName != null && fkTable != null && fkTable.equalsIgnoreCase(tableName)) {
                        String key = fkName.toLowerCase(Locale.ROOT);
                        out.putIfAbsent(key, new ImportedFkMeta(
                                key,
                                fkCol == null ? "" : fkCol.toLowerCase(Locale.ROOT),
                                pkTable == null ? "" : pkTable.toLowerCase(Locale.ROOT),
                                pkCol == null ? "" : pkCol.toLowerCase(Locale.ROOT),
                                updateRule,
                                deleteRule
                        ));
                    }
                }
            }
            if (!out.isEmpty()) {
                break;
            }
        }
        return out;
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
}
