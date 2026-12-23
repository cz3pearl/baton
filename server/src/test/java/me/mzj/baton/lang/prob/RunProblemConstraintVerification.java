package me.mzj.baton.lang.prob;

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
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 步骤 4.4 {@code V11} 三张问题运行表（{@code run_problem}、{@code run_problem_material}、{@code run_problem_step}）
 * 与两条受阻字段补加外键（{@code fk_run_field_state_blocked_problem}、{@code fk_run_field_value_blocked_problem}）
 * 全部 21 条命名约束（3 条 {@code UNIQUE}、8 条无级联 {@code FOREIGN KEY}、10 条 {@code CHECK}）与 17 列非主键
 * {@code NOT NULL} 物理约束双端共享反向核对器（H2 与 {@code @Tag("mysql")} 真实临时库共用，类名不以 {@code Test} 结尾）。
 */
public final class RunProblemConstraintVerification {

    private static final List<String> FILLING_11_KINDS = List.of(
            "MISSING",
            "SOURCE_INVALID",
            "UNCLEAR",
            "CONTRADICTION",
            "OMISSION",
            "INCOMPLETE_LIST",
            "DEFINITION_FAILED",
            "DUPLICATE",
            "NON_CONVERGENT",
            "UNASSIGNED",
            "UNDER_DISPATCHED"
    );

    private static final List<String> LINK_3_KINDS = List.of(
            "VERSION_UNAVAILABLE",
            "VERSION_CONFLICT",
            "INPUT_MISMATCH"
    );

    private RunProblemConstraintVerification() {
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        AtomicInteger identCounter = new AtomicInteger(10);
        AtomicInteger problemNoCounter = new AtomicInteger(100);

        try (Connection conn = dataSource.getConnection()) {
            // 准备静态入口类型版本、三条执行记录、两份素材文档与实例
            long entryTypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/prob_chk/entry', 'STATIC')");
            long entryVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '问题约束入口', '测试句。', '9.18',
                        '2026-12-21 10:00:00', 'SELF', 0
                    )
                    """.formatted(entryTypeDefId));

            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (3, 'r03', 'EXECUTION')");

            long exec1Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'RUNNING')
                    """.formatted(entryVerId));
            long exec2Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'RUNNING')
                    """.formatted(entryVerId));
            // execOnlyForProbFkId 仅被 run_problem 引用（不挂素材、实例或计划），专门用于隔离验证 fk_run_problem_execution 物理 DELETE 硬拦截
            long execOnlyForProbFkId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r03', 's3', %d, 'CREATED')
                    """.formatted(entryVerId));

            long doc1Id = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 1, 'RAW_DATA', '问题记录约束测试素材一', 11)
                    """.formatted(exec1Id));
            // docOnlyForProbMatFkId 仅被 run_problem_material 引用，专门用于隔离验证 fk_run_problem_material_doc 物理 DELETE 硬拦截
            long docOnlyForProbMatFkId = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 2, 'RAW_DATA', '仅问题素材引用的文档二', 11)
                    """.formatted(exec1Id));

            long root1Id = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES (
                        'r01', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec1Id, entryVerId));
            assertThat(root1Id).isPositive();

            // instOnlyForProbFkId 仅被 run_problem.instance_id 引用，专门用于隔离验证 fk_run_problem_instance 物理 DELETE 硬拦截
            long instOnlyForProbFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'prob_fk_only_slot', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));

            // ==================== 一、run_problem（1 UNIQUE + 3 FK + 6 CHECK + 8 NOT NULL） ====================

            // 1.1 uk_run_problem_no：同执行重复 problem_no 被拒，跨执行同 problem_no = 1 放行
            long prob1Exec1Id = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, 1, 'MISSING', 'INSTANCE', %d, 'title',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '未找到', '素材中未提及标题'
                    )
                    """.formatted(exec1Id, root1Id));
            assertThat(prob1Exec1Id).isPositive();

            long prob1Exec2Id = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, 1, 'VERSION_UNAVAILABLE', 'DEF', 'def/prob_chk/missing@1',
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '版本不存在', '未定稿',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:01:00'
                    )
                    """.formatted(exec2Id));
            assertThat(prob1Exec2Id).isPositive();

            assertUniqueOrCheck(engineLabel, "uk_run_problem_no", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, 1, 'UNCLEAR', 'INSTANCE', %d, 'note',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '不清楚', '重复 problem_no'
                    )
                    """.formatted(exec1Id, root1Id)));

            // 1.2 3 条 FOREIGN KEY（悬空外键写入拦截 + 对被引用父行物理 DELETE 硬拦截）
            // (1) fk_run_problem_execution
            assertForeignKey(engineLabel, "fk_run_problem_execution", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        999999999, 1, 'VERSION_UNAVAILABLE', 'DEF', 'def/prob_chk/entry@1',
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '悬空执行', '外键核对',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:02:00'
                    )
                    """));
            insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, 1, 'VERSION_UNAVAILABLE', 'DEF', 'def/prob_chk/entry@1',
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '执行删除保护', '外键核对',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:02:00'
                    )
                    """.formatted(execOnlyForProbFkId));
            assertForeignKey(engineLabel, "fk_run_problem_execution", () -> executeUpdate(conn,
                    "DELETE FROM run_execution WHERE id = " + execOnlyForProbFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_execution WHERE id = " + execOnlyForProbFkId))
                    .isEqualTo(1L);

            // (2) fk_run_problem_instance
            assertForeignKey(engineLabel, "fk_run_problem_instance", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', 999999999, 'title',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '悬空实例', '外键核对'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet())));
            insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'OMISSION', 'INSTANCE', %d,
                        'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', '实例删除保护', '外键核对'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), instOnlyForProbFkId));
            assertForeignKey(engineLabel, "fk_run_problem_instance", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + instOnlyForProbFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + instOnlyForProbFkId))
                    .isEqualTo(1L);

            // (3) fk_run_problem_cause
            assertForeignKey(engineLabel, "fk_run_problem_cause", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, cause_problem_id
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d, 'title',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '悬空起因', '外键核对', 999999999
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));
            long causeParentOnlyProbId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'DEFINITION_FAILED', 'INSTANCE', %d, 'dyn_def',
                        'VERIFICATION', '动态定义静态检查', 'AI_OR_MECHANICAL', '定义失败', '素材缺失转为缺失问题',
                        'CONVERTED', '2026-12-21 10:03:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));
            insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, cause_problem_id,
                        hand_to
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d, 'dyn_def',
                        'VERIFICATION', '动态定义静态检查', 'AI_OR_MECHANICAL', '转为缺失', '起因保护测试', %d,
                        'USER'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id, causeParentOnlyProbId));
            assertForeignKey(engineLabel, "fk_run_problem_cause", () -> executeUpdate(conn,
                    "DELETE FROM run_problem WHERE id = " + causeParentOnlyProbId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem WHERE id = " + causeParentOnlyProbId))
                    .isEqualTo(1L);

            // 1.3 6 条 CHECK（含枚举全集与三值逻辑 NULL 分支单点反例）
            // (1) chk_run_problem_no
            for (int badProblemNo : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_no", () -> insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason
                        ) VALUES (
                            %d, %d, 'MISSING', 'INSTANCE', %d,
                            'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '非法序号', '序号小于1'
                        )
                        """.formatted(exec1Id, badProblemNo, root1Id)));
            }

            // (2) chk_run_problem_kind（正向覆盖全部 14 种代码值 + 单点未知种类反例）
            for (String fillingKind : FILLING_11_KINDS) {
                long pid = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason
                        ) VALUES (
                            %d, %d, '%s', 'INSTANCE', %d, 'f_kind',
                            'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '正向种类', '11种填写期种类核对'
                        )
                        """.formatted(exec1Id, problemNoCounter.incrementAndGet(), fillingKind, root1Id));
                assertThat(pid).isPositive();
            }
            for (String linkKind : LINK_3_KINDS) {
                String handTo = "INPUT_MISMATCH".equals(linkKind) ? "UPSTREAM" : "DESIGN";
                long pid = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, def_position_text,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                            hand_to, outcome, resolved_at
                        ) VALUES (
                            %d, %d, '%s', 'DEF', 'def/prob_chk/entry@1',
                            'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '正向链接种类', '3种链接期种类核对',
                            '%s', 'EXECUTION_NOT_STARTED', '2026-12-21 10:04:00'
                        )
                        """.formatted(exec1Id, problemNoCounter.incrementAndGet(), linkKind, handTo));
                assertThat(pid).isPositive();
            }
            assertUniqueOrCheck(engineLabel, "chk_run_problem_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNKNOWN_KIND', 'INSTANCE', %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '非法种类', '单点违反 chk_run_problem_kind'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));

            // (3) chk_run_problem_position（覆盖 INSTANCE 与 DEF 互斥载荷、链接/填写种类边界及未知 position_kind）
            String[] badPositionSqls = new String[]{
                    // INSTANCE 缺 instance_id (NULL)
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', NULL, NULL,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '缺实例外键', '位置反例'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet()),
                    // INSTANCE 误带 def_position_text
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d, 'def/prob_chk/entry@1',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '误带定义位置', '位置反例'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // INSTANCE 配链接期 3 种 kind
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'VERSION_UNAVAILABLE', 'INSTANCE', %d,
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '链接种类配实例位置', '位置反例',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:05:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'VERSION_CONFLICT', 'INSTANCE', %d,
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '链接种类配实例位置', '位置反例',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:05:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'INPUT_MISMATCH', 'INSTANCE', %d,
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '链接种类配实例位置', '位置反例',
                        'UPSTREAM', 'EXECUTION_NOT_STARTED', '2026-12-21 10:05:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // DEF 缺 def_position_text (NULL)
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'VERSION_UNAVAILABLE', 'DEF', NULL,
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '缺定义位置', '位置反例',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:05:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet()),
                    // DEF 误带 instance_id
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'VERSION_UNAVAILABLE', 'DEF', %d, 'def/prob_chk/entry@1',
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '误带实例外键', '位置反例',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:05:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // DEF 误带 field_ident
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, field_ident, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'VERSION_UNAVAILABLE', 'DEF', 'title', 'def/prob_chk/entry@1',
                        'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '误带字段标识符', '位置反例',
                        'DESIGN', 'EXECUTION_NOT_STARTED', '2026-12-21 10:05:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet()),
                    // DEF 配填写期 kind
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, def_position_text,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'MISSING', 'DEF', 'def/prob_chk/entry@1#title',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '填写期种类配定义位置', '位置反例'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet()),
                    // 未知 position_kind
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'MISSING', 'MATERIAL', %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '未知位置类别', '位置反例'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)
            };
            for (String sql : badPositionSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_position", () -> insertReturningId(conn, sql));
            }

            // (4) chk_run_problem_found_at（正向 CHECK def/ 与 dyn/ 两分支 + 全单点反例）
            long foundDefCheckId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, found_check_text,
                        judgment_kind, expr_text, expr_result
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d, 'age',
                        'CHECK', 'def/prob_chk/entry@1#age/字段校验1', NULL,
                        'SYSTEM_EXPR', '{age} 不高于 150', '不成立'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));
            long foundDynCheckId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, found_check_text,
                        judgment_kind, expr_text, expr_result
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d, 'dyn_v',
                        'CHECK', 'dyn/s1[r01]/val_def#类型校验1', '{value} 不等于 "禁止"',
                        'SYSTEM_EXPR', '{value} 不等于 "禁止"', '不清楚'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));
            assertThat(foundDefCheckId).isPositive();
            assertThat(foundDynCheckId).isPositive();

            String[] badFoundAtSqls = new String[]{
                    // CHECK + dyn/... 缺 found_check_text (NULL)
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, found_check_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d,
                        'CHECK', 'dyn/s1[r01]/val_def#类型校验1', NULL, 'AI_OR_MECHANICAL', '否', '动态缺原文'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // CHECK + def/... 误带 found_check_text
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, found_check_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d,
                        'CHECK', 'def/prob_chk/entry@1#类型校验1', '{v} 不为空', 'AI_OR_MECHANICAL', '否', '静态误带原文'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // CHECK 非 def/ 或 dyn/ 前缀（无 found_check_text 与有 found_check_text）
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, found_check_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d,
                        'CHECK', 'inst/s1[r01]/f', NULL, 'AI_OR_MECHANICAL', '否', '非def/dyn前缀'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, found_check_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d,
                        'CHECK', 'src/d1', '{v} 不为空', 'AI_OR_MECHANICAL', '否', '非def/dyn前缀带原文'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // VERIFICATION 误带 found_check_text
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, found_check_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d,
                        'VERIFICATION', '类型检查', '冗余原文', 'AI_OR_MECHANICAL', '否', '核验误带原文'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // 未知 found_at_kind
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, found_check_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'UNCLEAR', 'INSTANCE', %d,
                        'STAGE_RULE', '类型检查', NULL, 'AI_OR_MECHANICAL', '否', '未知发现于类别'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)
            };
            for (String sql : badFoundAtSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_found_at", () -> insertReturningId(conn, sql));
            }

            // (5) chk_run_problem_judgment（正向覆盖 SYSTEM_EXPR 全部 4 种结果 + 单点反例）
            for (String exprRes : new String[]{"不成立", "不清楚", "因空不成立", "类型不相容"}) {
                long pid = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id,
                            found_at_kind, found_at_text, judgment_kind, expr_text, expr_result
                        ) VALUES (
                            %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                            'CHECK', 'def/prob_chk/entry@1#类型校验1', 'SYSTEM_EXPR', '{a} 等于 {b}', '%s'
                        )
                        """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id, exprRes));
                assertThat(pid).isPositive();
            }
            String[] badJudgmentSqls = new String[]{
                    // SYSTEM_EXPR 缺 expr_text 或缺 expr_result
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_text, expr_result
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'CHECK', 'def/prob_chk/entry@1#类型校验1', 'SYSTEM_EXPR', NULL, '不成立'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_text, expr_result
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'CHECK', 'def/prob_chk/entry@1#类型校验1', 'SYSTEM_EXPR', '{a} 等于 1', NULL
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // SYSTEM_EXPR 非法 expr_result
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_text, expr_result
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'CHECK', 'def/prob_chk/entry@1#类型校验1', 'SYSTEM_EXPR', '{a} 等于 1', '成立'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // SYSTEM_EXPR 混带 conclusion 或 reason
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_text, expr_result, conclusion
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'CHECK', 'def/prob_chk/entry@1#类型校验1', 'SYSTEM_EXPR', '{a} 等于 1', '不成立', '混带结论'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_text, expr_result, reason
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'CHECK', 'def/prob_chk/entry@1#类型校验1', 'SYSTEM_EXPR', '{a} 等于 1', '不成立', '混带理由'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // AI_OR_MECHANICAL 缺 conclusion 或缺 reason
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', NULL, '有理由无结论'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', '有结论无理由', NULL
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // AI_OR_MECHANICAL 混带 expr_text 或 expr_result
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_text, conclusion, reason
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', '{a} 等于 1', '否', '混带表达式'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, expr_result, conclusion, reason
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', '不成立', '否', '混带计算结果'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id),
                    // 未知 judgment_kind
                    """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'CONTRADICTION', 'INSTANCE', %d,
                        'VERIFICATION', '还原检查', 'HUMAN', '否', '未知判断来源'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)
            };
            for (String sql : badJudgmentSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_judgment", () -> insertReturningId(conn, sql));
            }

            // (6) chk_run_problem_lifecycle（正向完整覆盖全部 9 种合法组合 + 各单点非法分支）
            String[][] validLifecycle9 = new String[][]{
                    {"INSTANCE", "MISSING", "NULL", "NULL", "NULL"},
                    {"INSTANCE", "MISSING", "'USER'", "NULL", "NULL"},
                    {"INSTANCE", "MISSING", "NULL", "'RESOLVED_AUTO'", "'2026-12-21 10:20:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "NULL", "'CONVERTED'", "'2026-12-21 10:20:00'"},
                    {"INSTANCE", "MISSING", "'USER'", "'RESOLVED_USER'", "'2026-12-21 10:20:00'"},
                    {"INSTANCE", "MISSING", "'USER'", "'MISSING_TEMP'", "'2026-12-21 10:20:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'DESIGN'", "'HANDED_TO_DESIGN'", "'2026-12-21 10:20:00'"},
                    {"DEF", "VERSION_UNAVAILABLE", "'DESIGN'", "'EXECUTION_NOT_STARTED'", "'2026-12-21 10:20:00'"},
                    {"DEF", "INPUT_MISMATCH", "'UPSTREAM'", "'EXECUTION_NOT_STARTED'", "'2026-12-21 10:20:00'"}
            };
            assertThat(validLifecycle9).hasDimensions(9, 5);
            for (String[] lc : validLifecycle9) {
                boolean isDef = "DEF".equals(lc[0]);
                String instLiteral = isDef ? "NULL" : Long.toString(root1Id);
                String defLiteral = isDef ? "'def/prob_chk/entry@1'" : "NULL";
                long pid = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id, def_position_text,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                            hand_to, outcome, resolved_at
                        ) VALUES (
                            %d, %d, '%s', '%s', %s, %s,
                            'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '正向生命周期', '9种合法组合核对',
                            %s, %s, %s
                        )
                        """.formatted(
                        exec1Id, problemNoCounter.incrementAndGet(), lc[1], lc[0], instLiteral, defLiteral,
                        lc[2], lc[3], lc[4]));
                assertThat(pid).isPositive();
            }

            String[][] badLifecycleCases = new String[][]{
                    // outcome IS NULL 误带 resolved_at，或 hand_to 非 NULL/'USER'
                    {"INSTANCE", "MISSING", "NULL", "NULL", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "MISSING", "'USER'", "NULL", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'DESIGN'", "NULL", "NULL"},
                    {"INSTANCE", "DEFINITION_FAILED", "'UPSTREAM'", "NULL", "NULL"},
                    {"INSTANCE", "MISSING", "'OTHER'", "NULL", "NULL"},
                    // outcome IS NOT NULL 缺 resolved_at (NULL)
                    {"INSTANCE", "MISSING", "NULL", "'RESOLVED_AUTO'", "NULL"},
                    {"INSTANCE", "DEFINITION_FAILED", "NULL", "'CONVERTED'", "NULL"},
                    {"INSTANCE", "MISSING", "'USER'", "'RESOLVED_USER'", "NULL"},
                    {"INSTANCE", "MISSING", "'USER'", "'MISSING_TEMP'", "NULL"},
                    {"INSTANCE", "DEFINITION_FAILED", "'DESIGN'", "'HANDED_TO_DESIGN'", "NULL"},
                    {"DEF", "VERSION_UNAVAILABLE", "'DESIGN'", "'EXECUTION_NOT_STARTED'", "NULL"},
                    // RESOLVED_AUTO / CONVERTED 误带 hand_to
                    {"INSTANCE", "MISSING", "'USER'", "'RESOLVED_AUTO'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "MISSING", "'DESIGN'", "'RESOLVED_AUTO'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'USER'", "'CONVERTED'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'DESIGN'", "'CONVERTED'", "'2026-12-21 10:30:00'"},
                    // RESOLVED_USER / MISSING_TEMP 缺 hand_to (NULL 三值逻辑) 或非 'USER'
                    {"INSTANCE", "MISSING", "NULL", "'RESOLVED_USER'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "MISSING", "'DESIGN'", "'RESOLVED_USER'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "MISSING", "NULL", "'MISSING_TEMP'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "MISSING", "'DESIGN'", "'MISSING_TEMP'", "'2026-12-21 10:30:00'"},
                    // HANDED_TO_DESIGN 缺 hand_to (NULL) 或非 'DESIGN'
                    {"INSTANCE", "DEFINITION_FAILED", "NULL", "'HANDED_TO_DESIGN'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'USER'", "'HANDED_TO_DESIGN'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'UPSTREAM'", "'HANDED_TO_DESIGN'", "'2026-12-21 10:30:00'"},
                    // EXECUTION_NOT_STARTED 缺 hand_to (NULL) 或配 'USER' / 未知值
                    {"DEF", "VERSION_UNAVAILABLE", "NULL", "'EXECUTION_NOT_STARTED'", "'2026-12-21 10:30:00'"},
                    {"DEF", "VERSION_UNAVAILABLE", "'USER'", "'EXECUTION_NOT_STARTED'", "'2026-12-21 10:30:00'"},
                    {"DEF", "VERSION_UNAVAILABLE", "'OTHER'", "'EXECUTION_NOT_STARTED'", "'2026-12-21 10:30:00'"},
                    // 未知 outcome
                    {"INSTANCE", "MISSING", "NULL", "'VOIDED'", "'2026-12-21 10:30:00'"},
                    {"INSTANCE", "DEFINITION_FAILED", "'DESIGN'", "'VOIDED'", "'2026-12-21 10:30:00'"}
            };
            for (String[] lc : badLifecycleCases) {
                boolean isDef = "DEF".equals(lc[0]);
                String instLiteral = isDef ? "NULL" : Long.toString(root1Id);
                String defLiteral = isDef ? "'def/prob_chk/entry@1'" : "NULL";
                String sql = """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id, def_position_text,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                            hand_to, outcome, resolved_at
                        ) VALUES (
                            %d, %d, '%s', '%s', %s, %s,
                            'VERIFICATION', '链接校验', 'AI_OR_MECHANICAL', '非法生命周期', '单点违反 chk_run_problem_lifecycle',
                            %s, %s, %s
                        )
                        """.formatted(
                        exec1Id, problemNoCounter.incrementAndGet(), lc[1], lc[0], instLiteral, defLiteral,
                        lc[2], lc[3], lc[4]);
                assertUniqueOrCheck(engineLabel, "chk_run_problem_lifecycle", () -> insertReturningId(conn, sql));
            }

            // 1.4 run_problem 8 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "execution_id", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        NULL, %d, 'MISSING', 'INSTANCE', %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(problemNoCounter.incrementAndGet(), root1Id)));
            assertNotNullColumn(engineLabel, "problem_no", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, NULL, 'MISSING', 'INSTANCE', %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(exec1Id, root1Id)));
            assertNotNullColumn(engineLabel, "kind", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, %d, NULL, 'INSTANCE', %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));
            assertNotNullColumn(engineLabel, "position_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, %d, 'MISSING', NULL, %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));
            assertNotNullColumn(engineLabel, "found_at_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d,
                        NULL, '抽取查找', 'AI_OR_MECHANICAL', '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));
            assertNotNullColumn(engineLabel, "found_at_text", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d,
                        'VERIFICATION', NULL, 'AI_OR_MECHANICAL', '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));
            assertNotNullColumn(engineLabel, "judgment_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d,
                        'VERIFICATION', '抽取查找', NULL, '结论', '理由', '2026-12-21 11:00:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));
            assertNotNullColumn(engineLabel, "created_at", () -> insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason, created_at
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d,
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '结论', '理由', NULL
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id)));

            // ==================== 二、run_problem_material（1 UNIQUE + 2 FK + 3 CHECK + 4 NOT NULL） ====================
            long probOnlyForMatFkId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'DUPLICATE', 'INSTANCE', %d, 'items',
                        'VERIFICATION', '列全核验', 'AI_OR_MECHANICAL', '存在重复项', '候选项一与二重复'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));

            // 正向：整份文档、切片（start==end 与 start<end），以及同问题不同 role 同 seq = 1 放行
            long pmCand1Id = insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 'CANDIDATE_SOURCE', 1, %d, NULL, NULL)
                    """.formatted(probOnlyForMatFkId, docOnlyForProbMatFkId));
            long pmCand2Id = insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 'CANDIDATE_SOURCE', 2, %d, 1, 1)
                    """.formatted(probOnlyForMatFkId, doc1Id));
            long pmEvid1Id = insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 'JUDGMENT_EVIDENCE', 1, %d, 2, 6)
                    """.formatted(probOnlyForMatFkId, doc1Id));
            assertThat(pmCand1Id).isPositive();
            assertThat(pmCand2Id).isPositive();
            assertThat(pmEvid1Id).isPositive();

            // 2.1 uk_run_problem_material_seq：同问题同 role 重复 seq 被拒
            assertUniqueOrCheck(engineLabel, "uk_run_problem_material_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (%d, 'CANDIDATE_SOURCE', 1, %d)
                    """.formatted(probOnlyForMatFkId, doc1Id)));

            // 2.2 2 条 FOREIGN KEY（悬空外键写入拦截 + 对被引用父行物理 DELETE 硬拦截）
            assertForeignKey(engineLabel, "fk_run_problem_material_problem", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (999999999, 'CANDIDATE_SOURCE', 1, %d)
                    """.formatted(doc1Id)));
            assertForeignKey(engineLabel, "fk_run_problem_material_problem", () -> executeUpdate(conn,
                    "DELETE FROM run_problem WHERE id = " + probOnlyForMatFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem WHERE id = " + probOnlyForMatFkId))
                    .isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_problem_material_doc", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (%d, 'CANDIDATE_SOURCE', 3, 999999999)
                    """.formatted(probOnlyForMatFkId)));
            assertForeignKey(engineLabel, "fk_run_problem_material_doc", () -> executeUpdate(conn,
                    "DELETE FROM run_material_doc WHERE id = " + docOnlyForProbMatFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_material_doc WHERE id = " + docOnlyForProbMatFkId))
                    .isEqualTo(1L);

            // 2.3 3 条 CHECK
            for (String badRole : new String[]{"SOURCE", "EVIDENCE", "OTHER"}) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_material_role", () -> insertReturningId(conn, """
                        INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                        VALUES (%d, '%s', 10, %d)
                        """.formatted(probOnlyForMatFkId, badRole, doc1Id)));
            }
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_material_seq", () -> insertReturningId(conn, """
                        INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                        VALUES (%d, 'CANDIDATE_SOURCE', %d, %d)
                        """.formatted(probOnlyForMatFkId, badSeq, doc1Id)));
            }
            for (String badRange : new String[]{"1, NULL", "NULL, 5", "0, 5", "6, 5"}) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_material_range", () -> insertReturningId(conn, """
                        INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id, start_pos, end_pos)
                        VALUES (%d, 'JUDGMENT_EVIDENCE', 10, %d, %s)
                        """.formatted(probOnlyForMatFkId, doc1Id, badRange)));
            }

            // 2.4 run_problem_material 4 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "problem_id", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (NULL, 'CANDIDATE_SOURCE', 20, %d)
                    """.formatted(doc1Id)));
            assertNotNullColumn(engineLabel, "role", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (%d, NULL, 20, %d)
                    """.formatted(probOnlyForMatFkId, doc1Id)));
            assertNotNullColumn(engineLabel, "seq", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (%d, 'CANDIDATE_SOURCE', NULL, %d)
                    """.formatted(probOnlyForMatFkId, doc1Id)));
            assertNotNullColumn(engineLabel, "material_doc_id", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                    VALUES (%d, 'CANDIDATE_SOURCE', 20, NULL)
                    """.formatted(probOnlyForMatFkId)));

            // ==================== 三、run_problem_step（1 UNIQUE + 1 FK + 1 CHECK + 5 NOT NULL） ====================
            long probOnlyForStepFkId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason
                    ) VALUES (
                        %d, %d, 'MISSING', 'INSTANCE', %d, 'summary',
                        'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '未找到', '准备追加经过步骤'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));

            long step1Id = insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result)
                    VALUES (%d, 1, '回查', '上层素材中未找到对应内容')
                    """.formatted(probOnlyForStepFkId));
            long step2Id = insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result)
                    VALUES (%d, 2, '推断', '缺少足够依据无法推断')
                    """.formatted(probOnlyForStepFkId));
            assertThat(step1Id).isPositive();
            assertThat(step2Id).isPositive();

            // 3.1 uk_run_problem_step_no
            assertUniqueOrCheck(engineLabel, "uk_run_problem_step_no", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result)
                    VALUES (%d, 1, '重复步骤', '应被唯一键拒绝')
                    """.formatted(probOnlyForStepFkId)));

            // 3.2 fk_run_problem_step_problem（悬空外键写入拦截 + 对被引用父行物理 DELETE 硬拦截）
            assertForeignKey(engineLabel, "fk_run_problem_step_problem", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result)
                    VALUES (999999999, 1, '悬空问题', '外键拦截')
                    """));
            assertForeignKey(engineLabel, "fk_run_problem_step_problem", () -> executeUpdate(conn,
                    "DELETE FROM run_problem WHERE id = " + probOnlyForStepFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem WHERE id = " + probOnlyForStepFkId))
                    .isEqualTo(1L);

            // 3.3 chk_run_problem_step_no
            for (int badStepNo : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_problem_step_no", () -> insertReturningId(conn, """
                        INSERT INTO run_problem_step (problem_id, step_no, action, result)
                        VALUES (%d, %d, '非法步号', '应被CHECK拦截')
                        """.formatted(probOnlyForStepFkId, badStepNo)));
            }

            // 3.4 run_problem_step 5 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "problem_id", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result, created_at)
                    VALUES (NULL, 10, '动作', '结果', '2026-12-21 11:00:00')
                    """));
            assertNotNullColumn(engineLabel, "step_no", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result, created_at)
                    VALUES (%d, NULL, '动作', '结果', '2026-12-21 11:00:00')
                    """.formatted(probOnlyForStepFkId)));
            assertNotNullColumn(engineLabel, "action", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result, created_at)
                    VALUES (%d, 10, NULL, '结果', '2026-12-21 11:00:00')
                    """.formatted(probOnlyForStepFkId)));
            assertNotNullColumn(engineLabel, "result", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result, created_at)
                    VALUES (%d, 10, '动作', NULL, '2026-12-21 11:00:00')
                    """.formatted(probOnlyForStepFkId)));
            assertNotNullColumn(engineLabel, "created_at", () -> insertReturningId(conn, """
                    INSERT INTO run_problem_step (problem_id, step_no, action, result, created_at)
                    VALUES (%d, 10, '动作', '结果', NULL)
                    """.formatted(probOnlyForStepFkId)));

            // ==================== 四、ALTER TABLE 补加两条受阻字段外键（2 FK） ====================
            long probOnlyForFsBlockedFkId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'DEFINITION_FAILED', 'INSTANCE', %d, 'blocked_fs_field',
                        'VERIFICATION', '动态定义静态检查', 'AI_OR_MECHANICAL', '定义原因', '仅被 run_field_state 引用',
                        'DESIGN', 'HANDED_TO_DESIGN', '2026-12-21 10:40:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));

            long probOnlyForFvBlockedFkId = insertReturningId(conn, """
                    INSERT INTO run_problem (
                        execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                        found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                        hand_to, outcome, resolved_at
                    ) VALUES (
                        %d, %d, 'NON_CONVERGENT', 'INSTANCE', %d, 'blocked_fv_field',
                        'VERIFICATION', '收敛核验', 'AI_OR_MECHANICAL', '不收敛', '仅被 run_field_value 引用',
                        'DESIGN', 'HANDED_TO_DESIGN', '2026-12-21 10:41:00'
                    )
                    """.formatted(exec1Id, problemNoCounter.incrementAndGet(), root1Id));

            // 4.1 fk_run_field_state_blocked_problem（正向写入 + 悬空外键拦截 + 对 run_problem 父行物理 DELETE 硬拦截）
            long blockedFsId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                    VALUES (%d, 1, 'blocked_fs_field', 'BLOCKED', %d)
                    """.formatted(root1Id, probOnlyForFsBlockedFkId));
            assertThat(blockedFsId).isPositive();

            assertForeignKey(engineLabel, "fk_run_field_state_blocked_problem", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                    VALUES (%d, 2, 'dangling_fs_field', 'BLOCKED', 999999999)
                    """.formatted(root1Id)));
            assertForeignKey(engineLabel, "fk_run_field_state_blocked_problem", () -> executeUpdate(conn,
                    "DELETE FROM run_problem WHERE id = " + probOnlyForFsBlockedFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem WHERE id = " + probOnlyForFsBlockedFkId))
                    .isEqualTo(1L);

            // 4.2 fk_run_field_value_blocked_problem（正向写入 + 悬空外键拦截 + 对 run_problem 父行物理 DELETE 硬拦截）
            long hostFsForFvFkId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 3, 'blocked_fv_field', 'PENDING')
                    """.formatted(root1Id));
            long blockedFvId = insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, blocked_by_problem_id
                    ) VALUES (%d, 1, 'LITERAL', '受阻项值', 'ORIGINAL', 'BLOCKED', %d)
                    """.formatted(hostFsForFvFkId, probOnlyForFvBlockedFkId));
            assertThat(blockedFvId).isPositive();

            assertForeignKey(engineLabel, "fk_run_field_value_blocked_problem", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, blocked_by_problem_id
                    ) VALUES (%d, 2, 'LITERAL', '悬空受阻项', 'ORIGINAL', 'BLOCKED', 999999999)
                    """.formatted(hostFsForFvFkId)));
            assertForeignKey(engineLabel, "fk_run_field_value_blocked_problem", () -> executeUpdate(conn,
                    "DELETE FROM run_problem WHERE id = " + probOnlyForFvBlockedFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_problem WHERE id = " + probOnlyForFvBlockedFkId))
                    .isEqualTo(1L);
        } finally {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            }
        }

        return engineLabel + " V11 问题记录三表与受阻外键物理约束反向核对全部通过：3 条 UNIQUE、8 条无级联 FOREIGN KEY"
                + "（含悬空外键写入拦截与被引用父行物理 DELETE 硬拦截）、10 条 CHECK（含 chk_run_problem_lifecycle 全部 9 种合法组合"
                + "与三值逻辑单点反例）及 17 列非主键 NOT NULL 约束均精确命中";
    }

    private static String nextRegisteredIdent(Connection conn, AtomicInteger counter) throws SQLException {
        int n = counter.incrementAndGet();
        String ident = "r" + n;
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (" + n + ", '" + ident + "', 'INSTANCE')");
        return ident;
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
