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
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 步骤 6.2 {@code V14} 人工注解表（{@code run_annotation}、{@code run_annotation_evidence}）与父表同执行复合唯一键
 * 物理约束双端共享反向核对器（H2 与 {@code @Tag("mysql")} 真实临时库共用，类名不以 {@code Test} 结尾）：
 * <ol>
 *   <li>{@link DatabaseMetaData} 元数据核对：{@code run_annotation} 精确 14 列（无 {@code updated_at}，
 *       {@code asking_field_ident} 128、{@code impact_status} 24）、{@code run_annotation_evidence} 精确 7 列，
 *       3 张父表与 2 张新表的唯一键索引列顺序，以及 7 + 2 条无级联动作（复合）外键定义；</li>
 *   <li>3 张父表 {@code (id, execution_id)} 复合唯一约束（{@code uk_run_material_doc_id_exec}、
 *       {@code uk_run_instance_id_exec}、{@code uk_run_problem_id_exec}）：重复 {@code (id, execution_id)} 插入被拒，
 *       且被引用父行尝试跨执行篡改 {@code execution_id} 被同执行复合外键硬拦截；</li>
 *   <li>{@code run_annotation} 主键与 3 条 {@code UNIQUE}（{@code uk_run_annotation_id_exec}、
 *       {@code uk_run_annotation_exec_no}、{@code uk_run_annotation_exec_doc}）：重复键精确拦截，跨执行同序号与同执行多轮同问题正常共存；</li>
 *   <li>{@code run_annotation} 7 条零级联动作外键：悬空主键拒绝、跨执行串单拒绝（后 6 条带 {@code , execution_id}）、
 *       以及被引用父表行物理 {@code DELETE} 硬拦截；</li>
 *   <li>{@code run_annotation} 3 条 {@code CHECK}（{@code chk_run_annotation_no}、{@code chk_run_annotation_impact} 8 组单点违规、
 *       {@code chk_run_annotation_regen_pair} 3 组单点违规）以及 9 个非主键 {@code NOT NULL} 列和列宽边界/超限拦截；</li>
 *   <li>{@code run_annotation_evidence} 主键、{@code uk_run_annotation_ev_seq}、2 条带 {@code , execution_id} 零级联复合外键
 *       （悬空拒绝、跨执行拒绝、父行 {@code DELETE} 硬拦截）、2 条 {@code CHECK}（{@code chk_run_annotation_ev_seq}、
 *       {@code chk_run_annotation_ev_range}）与 6 个非主键 {@code NOT NULL} 列拦截；</li>
 *   <li>{@link TypeLibraryTestCleaner} 对 {@code DEFAULT_LOCAL}、{@code NO_PROPAGATE}、{@code PROPAGATED}（含
 *       {@code run_annotation_evidence}）三态数据零外键冲突完整清空。</li>
 * </ol>
 */
public final class RunAnnotationConstraintVerification {

    public static final List<String> EXPECTED_ANNOTATION_14_COLUMNS = List.of(
            "id",
            "execution_id",
            "annotation_no",
            "asking_instance_id",
            "asking_field_ident",
            "problem_id",
            "material_doc_id",
            "question_text",
            "impact_status",
            "target_instance_id",
            "impact_reason",
            "regen_start_instance_id",
            "new_start_instance_id",
            "created_at"
    );

    public static final List<String> EXPECTED_EVIDENCE_7_COLUMNS = List.of(
            "id",
            "annotation_id",
            "execution_id",
            "seq",
            "material_doc_id",
            "start_pos",
            "end_pos"
    );

    private RunAnnotationConstraintVerification() {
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

            long entryTypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/guide_chk/entry', 'STATIC')");
            long entryVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '人工注解约束测试入口', '测试句。', '9.20',
                        '2026-12-30 09:00:00', 'SELF', 0
                    )
                    """.formatted(entryTypeDefId));

            // 预置全局标识（r01: exec1，r02: exec2，r03..r13: 各类隔离实例）
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");
            for (int seq = 3; seq <= 14; seq++) {
                String ident = String.format(Locale.ROOT, "r%02d", seq);
                insertReturningId(conn,
                        "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (%d, '%s', 'INSTANCE')"
                                .formatted(seq, ident));
            }

            long exec1Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'RUNNING')
                    """.formatted(entryVerId));
            long exec2Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'RUNNING')
                    """.formatted(entryVerId));

            // exec1 下的素材文档（d1 原始数据，d2..d8 用户补充与外键删除隔离文档）
            long exec1RawDocId = insertMaterialDoc(conn, exec1Id, 1, "RAW_DATA", "原始素材正文", 6);
            long exec1SuppDoc1Id = insertMaterialDoc(conn, exec1Id, 2, "USER_SUPPLEMENT", "用户补充回答一", 7);
            long exec1SuppDoc2Id = insertMaterialDoc(conn, exec1Id, 3, "USER_SUPPLEMENT", "用户补充回答二", 7);
            long exec1SuppDoc3Id = insertMaterialDoc(conn, exec1Id, 4, "USER_SUPPLEMENT", "用户补充回答三带两段依据片段", 14);
            long exec1FreeDocId = insertMaterialDoc(conn, exec1Id, 5, "USER_SUPPLEMENT", "空闲未绑定补充文档五", 10);
            long docOnlyForAnnFkId = insertMaterialDoc(conn, exec1Id, 6, "USER_SUPPLEMENT", "仅注解文档外键删除保护", 11);
            long docOnlyForEvFkId = insertMaterialDoc(conn, exec1Id, 7, "USER_SUPPLEMENT", "仅依据片段文档外键删除保护", 13);
            long docForEvAnnParentId = insertMaterialDoc(conn, exec1Id, 8, "USER_SUPPLEMENT", "仅依据父注解绑定文档", 10);

            // exec2 下的素材文档（供跨执行串单拦截与跨执行同序号共存验证）
            long exec2SuppDoc1Id = insertMaterialDoc(conn, exec2Id, 1, "USER_SUPPLEMENT", "执行二用户补充回答一", 10);

            // exec1 下的实例（含根、子、重建新节点及各外键 DELETE 单独隔离节点）
            long exec1RootOldId = insertCompositeInstance(conn, "r01", exec1Id, null, null, entryVerId, true);
            long exec1RootNewId = insertCompositeInstance(conn, "r03", exec1Id, null, null, entryVerId, false);
            long exec1ChildOldId = insertCompositeInstance(conn, "r04", exec1Id, exec1RootOldId, "sub", entryVerId, true);
            long exec1ChildNewId = insertCompositeInstance(conn, "r05", exec1Id, exec1RootNewId, "sub", entryVerId, false);
            long exec1ChildActiveId = insertCompositeInstance(conn, "r06", exec1Id, exec1RootNewId, "other", entryVerId, false);
            long instOnlyForAskingFkId = insertCompositeInstance(conn, "r07", exec1Id, exec1RootNewId, "fk_ask", entryVerId, false);
            long instOnlyForTargetFkId = insertCompositeInstance(conn, "r08", exec1Id, exec1RootNewId, "fk_tgt", entryVerId, false);
            long instOnlyForRegenStartFkId = insertCompositeInstance(conn, "r09", exec1Id, exec1RootNewId, "fk_rgs", entryVerId, true);
            long instOnlyForNewStartFkId = insertCompositeInstance(conn, "r10", exec1Id, exec1RootNewId, "fk_nws", entryVerId, false);

            // exec2 下的实例
            long exec2RootId = insertCompositeInstance(conn, "r02", exec2Id, null, null, entryVerId, false);

            // exec1 与 exec2 下的问题记录
            long exec1Prob1Id = insertAwaitingGuideProblem(conn, exec1Id, 1, exec1ChildOldId, "name", "子项名称缺失");
            long exec1Prob2Id = insertAwaitingGuideProblem(conn, exec1Id, 2, exec1ChildActiveId, "code", "编码不清楚");
            long probOnlyForFkId = insertAwaitingGuideProblem(conn, exec1Id, 3, exec1ChildActiveId, "tag", "仅问题外键删除保护");
            long exec2Prob1Id = insertAwaitingGuideProblem(conn, exec2Id, 1, exec2RootId, "name", "执行二名称缺失");

            assertThat(exec1RawDocId).isPositive();
            conn.commit();

            // ==================== 一、3 张父表 (id, execution_id) 复合唯一约束反向核对 ====================
            assertDuplicateKeyInSavepoint(conn, engineLabel, "uk_run_material_doc_id_exec(dup id+exec)", () ->
                    executeUpdate(conn, """
                            INSERT INTO run_material_doc (id, execution_id, doc_no, source_kind, content, char_count)
                            VALUES (%d, %d, 99, 'RAW_DATA', '重复主键执行对', 7)
                            """.formatted(exec1RawDocId, exec1Id)));
            assertDuplicateKeyInSavepoint(conn, engineLabel, "uk_run_instance_id_exec(dup id+exec)", () ->
                    executeUpdate(conn, """
                            INSERT INTO run_instance (
                                id, ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker
                            ) VALUES (%d, 'r11', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                            """.formatted(exec1RootNewId, exec1Id, entryVerId)));
            assertDuplicateKeyInSavepoint(conn, engineLabel, "uk_run_problem_id_exec(dup id+exec)", () ->
                    executeUpdate(conn, """
                            INSERT INTO run_problem (
                                id, execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                                found_at_kind, found_at_text, judgment_kind, conclusion, reason, hand_to
                            ) VALUES (
                                %d, %d, 99, 'MISSING', 'INSTANCE', %d, 'name',
                                'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '未找到', '重复问题主键执行对', 'USER'
                            )
                            """.formatted(exec1Prob1Id, exec1Id, exec1RootNewId)));

            // ==================== 二、三态正向基线与跨执行同序号 / 同问题多轮注解共存 ====================
            // 1) DEFAULT_LOCAL（带 regen_start / new_start 成对非空）
            long annDefaultLocalId = insertReturningId(conn, """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        target_instance_id, impact_reason, regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 1, %d, 'name',
                        %d, %d, '请补充子项名称？', 'DEFAULT_LOCAL',
                        NULL, NULL, %d, %d
                    )
                    """.formatted(exec1Id, exec1ChildOldId, exec1Prob1Id, exec1SuppDoc1Id,
                    exec1ChildOldId, exec1ChildNewId));

            // 2) NO_PROPAGATE（同时验证同一 problem_id 跨轮次二次回答合法、且仅判定不重建时 regen 对同时为 NULL 合法）
            long annNoPropagateId = insertReturningId(conn, """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        target_instance_id, impact_reason, regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 2, %d, 'code',
                        %d, %d, '请确认当前子项编码？', 'NO_PROPAGATE',
                        NULL, '仅补充当前子项局部编码，不影响上层实例', NULL, NULL
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob1Id, exec1SuppDoc2Id));

            // 3) PROPAGATED（携带严格上层 target_instance_id、impact_reason、regen 成对实例与 2 条 evidence）
            long annPropagatedId = insertReturningId(conn, """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        target_instance_id, impact_reason, regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 3, %d, 'code',
                        %d, %d, '该编码调整是否同步变更顶层范围？', 'PROPAGATED',
                        %d, '用户补充指出顶层整体范围一并调整', %d, %d
                    )
                    """.formatted(exec1Id, exec1ChildOldId, exec1Prob2Id, exec1SuppDoc3Id,
                    exec1RootOldId, exec1RootOldId, exec1RootNewId));

            long ev1Id = insertReturningId(conn, """
                    INSERT INTO run_annotation_evidence (
                        annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                    ) VALUES (%d, %d, 1, %d, 1, 6)
                    """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id));
            // start_pos == end_pos 单字符闭区间合法
            long ev2Id = insertReturningId(conn, """
                    INSERT INTO run_annotation_evidence (
                        annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                    ) VALUES (%d, %d, 2, %d, 8, 8)
                    """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id));

            // 4) 跨执行（exec2）同为 annotation_no = 1 正常共存
            long exec2Ann1Id = insertReturningId(conn, """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status
                    ) VALUES (
                        %d, 1, %d, 'name',
                        %d, %d, '执行二请补充名称？', 'DEFAULT_LOCAL'
                    )
                    """.formatted(exec2Id, exec2RootId, exec2Prob1Id, exec2SuppDoc1Id));

            assertThat(annDefaultLocalId).isPositive();
            assertThat(annNoPropagateId).isPositive();
            assertThat(annPropagatedId).isPositive();
            assertThat(ev1Id).isPositive();
            assertThat(ev2Id).isPositive();
            assertThat(exec2Ann1Id).isPositive();
            conn.commit();

            // ==================== 三、run_annotation 主键与 3 条 UNIQUE 约束反向核对 ====================
            // 3.1 主键 / uk_run_annotation_id_exec：重复 (id, execution_id) 被拒绝
            assertDuplicateKeyInSavepoint(conn, engineLabel, "uk_run_annotation_id_exec(dup id+exec)", () ->
                    executeUpdate(conn, """
                            INSERT INTO run_annotation (
                                id, execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, %d, 99, %d, 'name',
                                %d, %d, '重复注解主键', 'DEFAULT_LOCAL'
                            )
                            """.formatted(annDefaultLocalId, exec1Id, exec1ChildActiveId,
                            exec1Prob2Id, exec1FreeDocId)));

            // 3.2 uk_run_annotation_exec_no：同执行重复 annotation_no = 1（使用未占用文档确保单点触发）
            assertUniqueOrCheckInSavepoint(conn, engineLabel, "uk_run_annotation_exec_no", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 1, %d, 'name',
                                %d, %d, '重复注解序号', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));

            // 3.3 uk_run_annotation_exec_doc：同执行复用已被占用的补充文档 exec1SuppDoc1Id（新序号 10 确保单点触发）
            assertUniqueOrCheckInSavepoint(conn, engineLabel, "uk_run_annotation_exec_doc", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 10, %d, 'name',
                                %d, %d, '重复绑定同一用户补充文档', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1SuppDoc1Id)));

            // ==================== 四、run_annotation 7 条无级联外键（悬空拒绝 + 跨执行串单拒绝 + 父行 DELETE/UPDATE 拦截） ====================
            // 4.1 fk_run_annotation_execution：悬空 execution_id 拒绝 + 删除被引用 run_execution 父行被外键拒绝
            assertAnyForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_execution(dangling)", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                999999999, 10, %d, 'name',
                                %d, %d, '悬空执行ID', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertAnyForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_execution(delete parent)", () ->
                    executeUpdate(conn, "DELETE FROM run_execution WHERE id = " + exec1Id));

            // 4.2 fk_run_annotation_asking_inst：悬空 ID + 跨执行 exec2 实例串单 + 隔离父行 DELETE 与篡改 execution_id 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_asking_inst", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 11, 999999999, 'name',
                                %d, %d, '悬空提问实例', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1Prob2Id, exec1FreeDocId)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_asking_inst", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 11, %d, 'name',
                                %d, %d, '跨执行提问实例串单', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec2RootId, exec1Prob2Id, exec1FreeDocId)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_asking_inst",
                    "run_annotation",
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status
                    ) VALUES (
                        %d, 11, %d, 'name',
                        %d, %d, '提问实例删除保护', 'DEFAULT_LOCAL'
                    )
                    """.formatted(exec1Id, instOnlyForAskingFkId, exec1Prob2Id, exec1FreeDocId),
                    "run_instance",
                    instOnlyForAskingFkId,
                    exec2Id
            );

            // 4.3 fk_run_annotation_problem：悬空 ID + 跨执行 exec2 问题串单 + 隔离父行 DELETE 与篡改 execution_id 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_problem", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 12, %d, 'name',
                                999999999, %d, '悬空问题ID', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1FreeDocId)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_problem", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 12, %d, 'name',
                                %d, %d, '跨执行问题串单', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec2Prob1Id, exec1FreeDocId)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_problem",
                    "run_annotation",
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status
                    ) VALUES (
                        %d, 12, %d, 'name',
                        %d, %d, '问题父行删除保护', 'DEFAULT_LOCAL'
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, probOnlyForFkId, exec1FreeDocId),
                    "run_problem",
                    probOnlyForFkId,
                    exec2Id
            );

            // 4.4 fk_run_annotation_doc：悬空 ID + 跨执行 exec2 文档串单 + 隔离父行 DELETE 与篡改 execution_id 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_doc", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 13, %d, 'name',
                                %d, 999999999, '悬空文档ID', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_doc", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (
                                %d, 13, %d, 'name',
                                %d, %d, '跨执行补充文档串单', 'DEFAULT_LOCAL'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec2SuppDoc1Id)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_doc",
                    "run_annotation",
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status
                    ) VALUES (
                        %d, 13, %d, 'name',
                        %d, %d, '补充文档父行删除保护', 'DEFAULT_LOCAL'
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, docOnlyForAnnFkId),
                    "run_material_doc",
                    docOnlyForAnnFkId,
                    exec2Id
            );

            // 4.5 fk_run_annotation_target_inst：悬空 ID + 跨执行 exec2 实例串单 + 隔离父行 DELETE 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_target_inst", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status,
                                target_instance_id, impact_reason
                            ) VALUES (
                                %d, 14, %d, 'name',
                                %d, %d, '悬空传递终点', 'PROPAGATED',
                                999999999, '测试终点外键'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_target_inst", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status,
                                target_instance_id, impact_reason
                            ) VALUES (
                                %d, 14, %d, 'name',
                                %d, %d, '跨执行传递终点串单', 'PROPAGATED',
                                %d, '跨执行终点必须被复合外键拒绝'
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, exec2RootId)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_target_inst",
                    "run_annotation",
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        target_instance_id, impact_reason
                    ) VALUES (
                        %d, 14, %d, 'name',
                        %d, %d, '传递终点父行删除保护', 'PROPAGATED',
                        %d, '保护传递终点实例'
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, instOnlyForTargetFkId),
                    "run_instance",
                    instOnlyForTargetFkId,
                    exec2Id
            );

            // 4.6 fk_run_annotation_regen_start：悬空 ID + 跨执行 exec2 实例串单 + 隔离父行 DELETE 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_regen_start", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status,
                                regen_start_instance_id, new_start_instance_id
                            ) VALUES (
                                %d, 15, %d, 'name',
                                %d, %d, '悬空重建原起点', 'DEFAULT_LOCAL',
                                999999999, %d
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, exec1ChildNewId)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_regen_start", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status,
                                regen_start_instance_id, new_start_instance_id
                            ) VALUES (
                                %d, 15, %d, 'name',
                                %d, %d, '跨执行重建原起点串单', 'DEFAULT_LOCAL',
                                %d, %d
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            exec2RootId, exec1ChildNewId)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_regen_start",
                    "run_annotation",
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 15, %d, 'name',
                        %d, %d, '重建原起点父行删除保护', 'DEFAULT_LOCAL',
                        %d, %d
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            instOnlyForRegenStartFkId, exec1ChildNewId),
                    "run_instance",
                    instOnlyForRegenStartFkId,
                    exec2Id
            );

            // 4.7 fk_run_annotation_new_start：悬空 ID + 跨执行 exec2 实例串单 + 隔离父行 DELETE 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_new_start", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status,
                                regen_start_instance_id, new_start_instance_id
                            ) VALUES (
                                %d, 16, %d, 'name',
                                %d, %d, '悬空重建新起点', 'DEFAULT_LOCAL',
                                %d, 999999999
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, exec1ChildOldId)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_new_start", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status,
                                regen_start_instance_id, new_start_instance_id
                            ) VALUES (
                                %d, 16, %d, 'name',
                                %d, %d, '跨执行重建新起点串单', 'DEFAULT_LOCAL',
                                %d, %d
                            )
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            exec1ChildOldId, exec2RootId)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_new_start",
                    "run_annotation",
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 16, %d, 'name',
                        %d, %d, '重建新起点父行删除保护', 'DEFAULT_LOCAL',
                        %d, %d
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            exec1ChildOldId, instOnlyForNewStartFkId),
                    "run_instance",
                    instOnlyForNewStartFkId,
                    exec2Id
            );

            // ==================== 五、run_annotation 3 条 CHECK 约束反向核对 ====================
            // 5.1 chk_run_annotation_no（annotation_no <= 0）
            for (int badNo : new int[]{0, -1}) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_annotation_no", () ->
                        insertReturningId(conn, """
                                INSERT INTO run_annotation (
                                    execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                    problem_id, material_doc_id, question_text, impact_status
                                ) VALUES (
                                    %d, %d, %d, 'name',
                                    %d, %d, '非法序号', 'DEFAULT_LOCAL'
                                )
                                """.formatted(exec1Id, badNo, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            }

            // 5.2 chk_run_annotation_impact（8 组单点状态与列空值/自传递违规）
            String[] impactViolations8 = new String[]{
                    // (1) 非法未知 impact_status
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'UNKNOWN'", "NULL", "NULL"),
                    // (2) DEFAULT_LOCAL 但携带非空 target_instance_id
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'DEFAULT_LOCAL'", Long.toString(exec1RootNewId), "NULL"),
                    // (3) DEFAULT_LOCAL 但携带非空 impact_reason
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'DEFAULT_LOCAL'", "NULL", "'不应出现的理由'"),
                    // (4) NO_PROPAGATE 但携带非空 target_instance_id
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'NO_PROPAGATE'", Long.toString(exec1RootNewId), "'不传递理由'"),
                    // (5) NO_PROPAGATE 但 impact_reason IS NULL
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'NO_PROPAGATE'", "NULL", "NULL"),
                    // (6) PROPAGATED 但 target_instance_id IS NULL
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'PROPAGATED'", "NULL", "'缺少终点实例'"),
                    // (7) PROPAGATED 但 impact_reason IS NULL
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'PROPAGATED'", Long.toString(exec1RootNewId), "NULL"),
                    // (8) PROPAGATED 但 target_instance_id = asking_instance_id（严禁自传递）
                    buildImpactInsertSql(exec1Id, 30, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            "'PROPAGATED'", Long.toString(exec1ChildActiveId), "'终点等于提问实例自身'")
            };
            assertThat(impactViolations8).hasSize(8);
            for (String badImpactSql : impactViolations8) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_annotation_impact", () ->
                        insertReturningId(conn, badImpactSql));
            }

            // 5.3 chk_run_annotation_regen_pair（3 组单点成对与相等违规）
            String[] regenPairViolations3 = new String[]{
                    // (1) regen_start 非空而 new_start 为 NULL
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 31, %d, 'name', %d, %d, '仅填原起点', 'DEFAULT_LOCAL', %d, NULL
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, exec1ChildOldId),
                    // (2) regen_start 为 NULL 而 new_start 非空
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 31, %d, 'name', %d, %d, '仅填新起点', 'DEFAULT_LOCAL', NULL, %d
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, exec1ChildNewId),
                    // (3) regen_start == new_start
                    """
                    INSERT INTO run_annotation (
                        execution_id, annotation_no, asking_instance_id, asking_field_ident,
                        problem_id, material_doc_id, question_text, impact_status,
                        regen_start_instance_id, new_start_instance_id
                    ) VALUES (
                        %d, 31, %d, 'name', %d, %d, '原新起点相同', 'DEFAULT_LOCAL', %d, %d
                    )
                    """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId,
                            exec1ChildNewId, exec1ChildNewId)
            };
            assertThat(regenPairViolations3).hasSize(3);
            for (String badRegenSql : regenPairViolations3) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_annotation_regen_pair", () ->
                        insertReturningId(conn, badRegenSql));
            }

            // ==================== 六、run_annotation 9 个非主键 NOT NULL 列与 VARCHAR 列宽核对 ====================
            assertNotNullColumnInSavepoint(conn, engineLabel, "execution_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (NULL, 40, %d, 'name', %d, %d, '问？', 'DEFAULT_LOCAL')
                            """.formatted(exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "annotation_no", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, NULL, %d, 'name', %d, %d, '问？', 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "asking_instance_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 40, NULL, 'name', %d, %d, '问？', 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1Prob2Id, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "asking_field_ident", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 40, %d, NULL, %d, %d, '问？', 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "problem_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 40, %d, 'name', NULL, %d, '问？', 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1ChildActiveId, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "material_doc_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 40, %d, 'name', %d, NULL, '问？', 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "question_text", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 40, %d, 'name', %d, %d, NULL, 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "impact_status", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 40, %d, 'name', %d, %d, '问？', NULL)
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "created_at", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status, created_at
                            ) VALUES (%d, 40, %d, 'name', %d, %d, '问？', 'DEFAULT_LOCAL', NULL)
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId)));

            // asking_field_ident VARCHAR(128) 上限通过，129 字符超限拒绝；impact_status VARCHAR(24) 25 字符超限拒绝
            Savepoint exact128Sp = conn.setSavepoint();
            try {
                long exact128Id = insertReturningId(conn, """
                        INSERT INTO run_annotation (
                            execution_id, annotation_no, asking_instance_id, asking_field_ident,
                            problem_id, material_doc_id, question_text, impact_status
                        ) VALUES (%d, 50, %d, '%s', %d, %d, '满列宽128字段名', 'DEFAULT_LOCAL')
                        """.formatted(exec1Id, exec1ChildActiveId, "f".repeat(128), exec1Prob2Id, exec1FreeDocId));
                assertThat(exact128Id).isPositive();
            } finally {
                conn.rollback(exact128Sp);
            }
            assertValueTooLongInSavepoint(conn, engineLabel, "asking_field_ident(129)", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 50, %d, '%s', %d, %d, '超宽129字段名', 'DEFAULT_LOCAL')
                            """.formatted(exec1Id, exec1ChildActiveId, "f".repeat(129), exec1Prob2Id, exec1FreeDocId)));
            assertValueTooLongInSavepoint(conn, engineLabel, "impact_status(25)", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation (
                                execution_id, annotation_no, asking_instance_id, asking_field_ident,
                                problem_id, material_doc_id, question_text, impact_status
                            ) VALUES (%d, 50, %d, 'name', %d, %d, '超宽状态码', '%s')
                            """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, exec1FreeDocId, "S".repeat(25))));

            // ==================== 七、run_annotation_evidence 主键 + 5 条命名约束 + 6 个 NOT NULL 列 ====================
            // 7.1 主键重复拦截 & uk_run_annotation_ev_seq 同注解重复 seq = 1 拦截（不同注解同 seq = 1 允许共存）
            assertDuplicateKeyInSavepoint(conn, engineLabel, "run_annotation_evidence.PRIMARY", () ->
                    executeUpdate(conn, """
                            INSERT INTO run_annotation_evidence (
                                id, annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, %d, 99, %d, 1, 2)
                            """.formatted(ev1Id, annPropagatedId, exec1Id, exec1SuppDoc3Id)));
            assertUniqueOrCheckInSavepoint(conn, engineLabel, "uk_run_annotation_ev_seq", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 1, %d, 2, 4)
                            """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id)));
            Savepoint otherAnnSeq1Sp = conn.setSavepoint();
            try {
                long otherEvId = insertReturningId(conn, """
                        INSERT INTO run_annotation_evidence (
                            annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                        ) VALUES (%d, %d, 1, %d, 1, 3)
                        """.formatted(exec2Ann1Id, exec2Id, exec2SuppDoc1Id));
                assertThat(otherEvId).isPositive();
            } finally {
                conn.rollback(otherAnnSeq1Sp);
            }

            // 7.2 fk_run_annotation_ev_ann：悬空注解 ID + 跨执行 (annPropagatedId in exec1, exec2Id) + 父注解 DELETE 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_ev_ann", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (999999999, %d, 10, %d, 1, 2)
                            """.formatted(exec1Id, exec1SuppDoc3Id)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_ev_ann", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 10, %d, 1, 2)
                            """.formatted(annPropagatedId, exec2Id, exec2SuppDoc1Id)));
            Savepoint evAnnDelSp = conn.setSavepoint();
            try {
                long isolatedAnnId = insertReturningId(conn, """
                        INSERT INTO run_annotation (
                            execution_id, annotation_no, asking_instance_id, asking_field_ident,
                            problem_id, material_doc_id, question_text, impact_status,
                            target_instance_id, impact_reason
                        ) VALUES (
                            %d, 60, %d, 'code', %d, %d, '隔离父注解删除核对', 'PROPAGATED', %d, '上浮理由'
                        )
                        """.formatted(exec1Id, exec1ChildActiveId, exec1Prob2Id, docForEvAnnParentId, exec1RootNewId));
                long isolatedEvId = insertReturningId(conn, """
                        INSERT INTO run_annotation_evidence (
                            annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                        ) VALUES (%d, %d, 1, %d, 1, 4)
                        """.formatted(isolatedAnnId, exec1Id, docForEvAnnParentId));
                assertThat(isolatedEvId).isPositive();

                assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_ev_ann", () ->
                        executeUpdate(conn, "DELETE FROM run_annotation WHERE id = " + isolatedAnnId));
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_annotation WHERE id = " + isolatedAnnId))
                        .isEqualTo(1L);
            } finally {
                conn.rollback(evAnnDelSp);
            }

            // 7.3 fk_run_annotation_ev_doc：悬空文档 ID + 跨执行 (exec2SuppDoc1Id, exec1Id) + 隔离父文档 DELETE 拦截
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_ev_doc", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 10, 999999999, 1, 2)
                            """.formatted(annPropagatedId, exec1Id)));
            assertForeignKeyInSavepoint(conn, engineLabel, "fk_run_annotation_ev_doc", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 10, %d, 1, 2)
                            """.formatted(annPropagatedId, exec1Id, exec2SuppDoc1Id)));
            verifyParentDeleteAndExecUpdateBlockedByForeignKey(
                    conn,
                    engineLabel,
                    "fk_run_annotation_ev_doc",
                    "run_annotation_evidence",
                    """
                    INSERT INTO run_annotation_evidence (
                        annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                    ) VALUES (%d, %d, 10, %d, 1, 4)
                    """.formatted(annPropagatedId, exec1Id, docOnlyForEvFkId),
                    "run_material_doc",
                    docOnlyForEvFkId,
                    exec2Id
            );

            // 7.4 chk_run_annotation_ev_seq 与 chk_run_annotation_ev_range
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_annotation_ev_seq", () ->
                        insertReturningId(conn, """
                                INSERT INTO run_annotation_evidence (
                                    annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                                ) VALUES (%d, %d, %d, %d, 1, 2)
                                """.formatted(annPropagatedId, exec1Id, badSeq, exec1SuppDoc3Id)));
            }
            int[][] badRanges = new int[][]{
                    {0, 4},
                    {-1, 4},
                    {6, 5}
            };
            for (int[] badRange : badRanges) {
                assertUniqueOrCheckInSavepoint(conn, engineLabel, "chk_run_annotation_ev_range", () ->
                        insertReturningId(conn, """
                                INSERT INTO run_annotation_evidence (
                                    annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                                ) VALUES (%d, %d, 20, %d, %d, %d)
                                """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id, badRange[0], badRange[1])));
            }

            // 7.5 6 个非主键 NOT NULL 列单点反例拦截
            assertNotNullColumnInSavepoint(conn, engineLabel, "annotation_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (NULL, %d, 30, %d, 1, 2)
                            """.formatted(exec1Id, exec1SuppDoc3Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "execution_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, NULL, 30, %d, 1, 2)
                            """.formatted(annPropagatedId, exec1SuppDoc3Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "seq", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, NULL, %d, 1, 2)
                            """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "material_doc_id", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 30, NULL, 1, 2)
                            """.formatted(annPropagatedId, exec1Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "start_pos", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 30, %d, NULL, 2)
                            """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id)));
            assertNotNullColumnInSavepoint(conn, engineLabel, "end_pos", () ->
                    insertReturningId(conn, """
                            INSERT INTO run_annotation_evidence (
                                annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                            ) VALUES (%d, %d, 30, %d, 1, NULL)
                            """.formatted(annPropagatedId, exec1Id, exec1SuppDoc3Id)));

            // ==================== 八、TypeLibraryTestCleaner 三态数据零外键冲突清理验证 ====================
            conn.commit();
            conn.setAutoCommit(true);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_annotation")).isEqualTo(4L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_annotation_evidence")).isEqualTo(2L);

            TypeLibraryTestCleaner.clearRunTablesIfPresent(conn);
            for (String clearedRunTable : List.of(
                    "run_annotation_evidence", "run_annotation", "run_unassigned",
                    "run_problem", "run_instance", "run_material_doc", "run_execution", "run_ident")) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM " + clearedRunTable))
                        .as(engineLabel + ": clearRunTablesIfPresent 后 " + clearedRunTable + " 必须为 0 行")
                        .isZero();
            }
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM type_def")).isEqualTo(1L);

            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM type_def")).isZero();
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

        return engineLabel + " V14 run_annotation 物理约束反向核对全部通过："
                + "3 张父表 (id, execution_id) 复合唯一键、run_annotation（14 列无 updated_at + 13 条命名约束 + 9 个 NOT NULL 列 + 列宽）、"
                + "run_annotation_evidence（7 列 + 5 条命名约束 + 6 个 NOT NULL 列）、同执行复合外键跨执行串单与无级联父行删除保护、"
                + "以及 TypeLibraryTestCleaner 三态清理均精确命中";
    }

    private static void verifyMetadata(Connection conn, String engineLabel) throws SQLException {
        // 1. 核对 3 张父表与 2 张新表的唯一索引元数据
        assertThat(readUniqueIndexesLower(conn, "run_material_doc"))
                .as(engineLabel + ": run_material_doc 唯一键 uk_run_material_doc_id_exec")
                .containsEntry("uk_run_material_doc_id_exec", List.of("id", "execution_id"));
        assertThat(readUniqueIndexesLower(conn, "run_instance"))
                .as(engineLabel + ": run_instance 唯一键 uk_run_instance_id_exec")
                .containsEntry("uk_run_instance_id_exec", List.of("id", "execution_id"));
        assertThat(readUniqueIndexesLower(conn, "run_problem"))
                .as(engineLabel + ": run_problem 唯一键 uk_run_problem_id_exec")
                .containsEntry("uk_run_problem_id_exec", List.of("id", "execution_id"));

        Map<String, List<String>> annUniqueIdx = readUniqueIndexesLower(conn, "run_annotation");
        assertThat(annUniqueIdx)
                .as(engineLabel + ": run_annotation 3 条 UNIQUE 键列顺序")
                .containsEntry("uk_run_annotation_id_exec", List.of("id", "execution_id"))
                .containsEntry("uk_run_annotation_exec_no", List.of("execution_id", "annotation_no"))
                .containsEntry("uk_run_annotation_exec_doc", List.of("execution_id", "material_doc_id"));

        Map<String, List<String>> evUniqueIdx = readUniqueIndexesLower(conn, "run_annotation_evidence");
        assertThat(evUniqueIdx)
                .as(engineLabel + ": run_annotation_evidence uk_run_annotation_ev_seq")
                .containsEntry("uk_run_annotation_ev_seq", List.of("annotation_id", "seq"));

        // 2. 核对 run_annotation 14 列顺序、类型、列宽与可空性（无 updated_at）
        List<ColumnMeta> annCols = readColumnMetadata(conn, "run_annotation");
        assertThat(annCols.stream().map(ColumnMeta::name).toList())
                .as(engineLabel + ": run_annotation 必须精确包含固定顺序的 14 列且无 updated_at")
                .containsExactlyElementsOf(EXPECTED_ANNOTATION_14_COLUMNS)
                .doesNotContain("updated_at");

        Map<String, ColumnMeta> annByName = new LinkedHashMap<>();
        for (ColumnMeta col : annCols) {
            annByName.put(col.name(), col);
        }
        for (String bigIntNotNullCol : List.of(
                "id", "execution_id", "asking_instance_id", "problem_id", "material_doc_id")) {
            ColumnMeta cm = annByName.get(bigIntNotNullCol);
            assertThat(cm.typeNameUpper()).as(engineLabel + ": " + bigIntNotNullCol).contains("BIGINT");
            assertThat(cm.nullable()).as(engineLabel + ": " + bigIntNotNullCol + " NOT NULL").isFalse();
        }
        ColumnMeta annNoCol = annByName.get("annotation_no");
        assertThat(annNoCol.typeNameUpper()).contains("INT");
        assertThat(annNoCol.nullable()).isFalse();

        ColumnMeta askingFieldCol = annByName.get("asking_field_ident");
        assertThat(askingFieldCol.typeNameUpper()).contains("CHAR");
        assertThat(askingFieldCol.columnSize()).isEqualTo(128);
        assertThat(askingFieldCol.nullable()).isFalse();

        ColumnMeta questionCol = annByName.get("question_text");
        assertThat(questionCol.typeNameUpper()).containsAnyOf("TEXT", "CLOB", "CHAR");
        assertThat(questionCol.nullable()).isFalse();

        ColumnMeta impactStatusCol = annByName.get("impact_status");
        assertThat(impactStatusCol.typeNameUpper()).contains("CHAR");
        assertThat(impactStatusCol.columnSize()).isEqualTo(24);
        assertThat(impactStatusCol.nullable()).isFalse();

        for (String bigIntNullCol : List.of(
                "target_instance_id", "regen_start_instance_id", "new_start_instance_id")) {
            ColumnMeta cm = annByName.get(bigIntNullCol);
            assertThat(cm.typeNameUpper()).as(engineLabel + ": " + bigIntNullCol).contains("BIGINT");
            assertThat(cm.nullable()).as(engineLabel + ": " + bigIntNullCol + " NULL").isTrue();
        }
        ColumnMeta reasonCol = annByName.get("impact_reason");
        assertThat(reasonCol.typeNameUpper()).containsAnyOf("TEXT", "CLOB", "CHAR");
        assertThat(reasonCol.nullable()).isTrue();

        ColumnMeta createdAtCol = annByName.get("created_at");
        assertThat(createdAtCol.typeNameUpper()).containsAnyOf("DATETIME", "TIMESTAMP");
        assertThat(createdAtCol.nullable()).isFalse();

        // 3. 核对 run_annotation_evidence 7 列顺序、类型与可空性
        List<ColumnMeta> evCols = readColumnMetadata(conn, "run_annotation_evidence");
        assertThat(evCols.stream().map(ColumnMeta::name).toList())
                .as(engineLabel + ": run_annotation_evidence 必须精确包含固定顺序的 7 列")
                .containsExactlyElementsOf(EXPECTED_EVIDENCE_7_COLUMNS);

        Map<String, ColumnMeta> evByName = new LinkedHashMap<>();
        for (ColumnMeta col : evCols) {
            evByName.put(col.name(), col);
        }
        for (String bigIntNotNullCol : List.of("id", "annotation_id", "execution_id", "material_doc_id")) {
            ColumnMeta cm = evByName.get(bigIntNotNullCol);
            assertThat(cm.typeNameUpper()).as(engineLabel + ": ev." + bigIntNotNullCol).contains("BIGINT");
            assertThat(cm.nullable()).isFalse();
        }
        for (String intNotNullCol : List.of("seq", "start_pos", "end_pos")) {
            ColumnMeta cm = evByName.get(intNotNullCol);
            assertThat(cm.typeNameUpper()).as(engineLabel + ": ev." + intNotNullCol).contains("INT");
            assertThat(cm.nullable()).isFalse();
        }

        // 4. 核对 run_annotation 7 条无级联外键与 run_annotation_evidence 2 条无级联外键元数据
        Map<String, CompositeImportedFkMeta> annFks = readImportedForeignKeysLower(conn, "run_annotation");
        assertThat(annFks.keySet()).containsExactlyInAnyOrder(
                "fk_run_annotation_execution",
                "fk_run_annotation_asking_inst",
                "fk_run_annotation_problem",
                "fk_run_annotation_doc",
                "fk_run_annotation_target_inst",
                "fk_run_annotation_regen_start",
                "fk_run_annotation_new_start"
        );
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_execution"),
                List.of("execution_id"), "run_execution", List.of("id"));
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_asking_inst"),
                List.of("asking_instance_id", "execution_id"), "run_instance", List.of("id", "execution_id"));
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_problem"),
                List.of("problem_id", "execution_id"), "run_problem", List.of("id", "execution_id"));
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_doc"),
                List.of("material_doc_id", "execution_id"), "run_material_doc", List.of("id", "execution_id"));
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_target_inst"),
                List.of("target_instance_id", "execution_id"), "run_instance", List.of("id", "execution_id"));
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_regen_start"),
                List.of("regen_start_instance_id", "execution_id"), "run_instance", List.of("id", "execution_id"));
        assertCompositeFkAndNoCascade(engineLabel, annFks.get("fk_run_annotation_new_start"),
                List.of("new_start_instance_id", "execution_id"), "run_instance", List.of("id", "execution_id"));

        Map<String, CompositeImportedFkMeta> evFks = readImportedForeignKeysLower(conn, "run_annotation_evidence");
        assertThat(evFks.keySet()).containsExactlyInAnyOrder(
                "fk_run_annotation_ev_ann",
                "fk_run_annotation_ev_doc"
        );
        assertCompositeFkAndNoCascade(engineLabel, evFks.get("fk_run_annotation_ev_ann"),
                List.of("annotation_id", "execution_id"), "run_annotation", List.of("id", "execution_id"));
        assertCompositeFkAndNoCascade(engineLabel, evFks.get("fk_run_annotation_ev_doc"),
                List.of("material_doc_id", "execution_id"), "run_material_doc", List.of("id", "execution_id"));
    }

    private static void assertCompositeFkAndNoCascade(
            String engineLabel,
            CompositeImportedFkMeta fk,
            List<String> expectedFkCols,
            String expectedPkTable,
            List<String> expectedPkCols
    ) {
        assertThat(fk.fkColumns()).as(engineLabel + ": " + fk.name() + " FKCOLUMNS")
                .containsExactlyElementsOf(expectedFkCols);
        assertThat(fk.pkTable()).as(engineLabel + ": " + fk.name() + " PKTABLE")
                .isEqualTo(expectedPkTable);
        assertThat(fk.pkColumns()).as(engineLabel + ": " + fk.name() + " PKCOLUMNS")
                .containsExactlyElementsOf(expectedPkCols);
        assertThat(fk.deleteRule())
                .as(engineLabel + ": " + fk.name() + " 严禁 ON DELETE CASCADE/SET NULL")
                .isNotIn((short) DatabaseMetaData.importedKeyCascade, (short) DatabaseMetaData.importedKeySetNull);
        assertThat(fk.updateRule())
                .as(engineLabel + ": " + fk.name() + " 严禁 ON UPDATE CASCADE/SET NULL")
                .isNotIn((short) DatabaseMetaData.importedKeyCascade, (short) DatabaseMetaData.importedKeySetNull);
    }

    private static long insertMaterialDoc(
            Connection conn,
            long execId,
            int docNo,
            String sourceKind,
            String content,
            int charCount
    ) throws SQLException {
        return insertReturningId(conn, """
                INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                VALUES (%d, %d, '%s', '%s', %d)
                """.formatted(execId, docNo, sourceKind, content, charCount));
    }

    private static long insertCompositeInstance(
            Connection conn,
            String ident,
            long execId,
            Long parentId,
            String parentField,
            long verId,
            boolean voided
    ) throws SQLException {
        String parentSql = parentId == null ? "NULL" : Long.toString(parentId);
        String fieldSql = parentField == null ? "NULL" : "'" + parentField + "'";
        String voidedFlag = voided ? "1" : "0";
        String activeMarker = voided ? "NULL" : "1";
        String voidReason = voided ? "'测试预置已作废节点'" : "NULL";
        String voidedAt = voided ? "'2026-12-30 09:05:00'" : "NULL";
        return insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident,
                    node_kind, type_kind, type_version_id, status, voided, active_marker, void_reason, voided_at
                ) VALUES (
                    '%s', %d, %s, %s,
                    'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', %s, %s, %s, %s
                )
                """.formatted(ident, execId, parentSql, fieldSql, verId, voidedFlag, activeMarker, voidReason, voidedAt));
    }

    private static long insertAwaitingGuideProblem(
            Connection conn,
            long execId,
            int problemNo,
            long instanceId,
            String fieldIdent,
            String reason
    ) throws SQLException {
        return insertReturningId(conn, """
                INSERT INTO run_problem (
                    execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                    found_at_kind, found_at_text, judgment_kind, conclusion, reason, hand_to
                ) VALUES (
                    %d, %d, 'MISSING', 'INSTANCE', %d, '%s',
                    'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '未找到', '%s', 'USER'
                )
                """.formatted(execId, problemNo, instanceId, fieldIdent, reason));
    }

    private static String buildImpactInsertSql(
            long execId,
            int annotationNo,
            long askingInstId,
            long problemId,
            long docId,
            String impactStatusSqlLiteral,
            String targetInstSqlLiteral,
            String impactReasonSqlLiteral
    ) {
        return """
                INSERT INTO run_annotation (
                    execution_id, annotation_no, asking_instance_id, asking_field_ident,
                    problem_id, material_doc_id, question_text, impact_status,
                    target_instance_id, impact_reason
                ) VALUES (
                    %d, %d, %d, 'name', %d, %d, '状态约束单点反例', %s, %s, %s
                )
                """.formatted(
                execId,
                annotationNo,
                askingInstId,
                problemId,
                docId,
                impactStatusSqlLiteral,
                targetInstSqlLiteral,
                impactReasonSqlLiteral
        );
    }

    private static void verifyParentDeleteAndExecUpdateBlockedByForeignKey(
            Connection conn,
            String engineLabel,
            String expectedFkNameLower,
            String childTable,
            String insertChildSql,
            String parentTable,
            long isolatedParentId,
            long otherExecId
    ) throws SQLException {
        Savepoint outerSp = conn.setSavepoint();
        try {
            long childId = insertReturningId(conn, insertChildSql);
            assertThat(childId).isPositive();

            // 1) 直接 DELETE 被引用父行 -> 无 ON DELETE 级联，被目标外键精确拦截
            assertForeignKeyInSavepoint(conn, engineLabel, expectedFkNameLower, () ->
                    executeUpdate(conn, "DELETE FROM " + parentTable + " WHERE id = " + isolatedParentId));

            // 2) 直接 UPDATE 被引用父行的 execution_id -> 无 ON UPDATE 级联，被同执行复合外键精确拦截
            assertAnyForeignKeyInSavepoint(conn, engineLabel, expectedFkNameLower + "(update exec_id)", () ->
                    executeUpdate(conn, "UPDATE " + parentTable
                            + " SET execution_id = " + otherExecId
                            + " WHERE id = " + isolatedParentId));

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM " + parentTable + " WHERE id = " + isolatedParentId))
                    .as(engineLabel + ": 被 " + expectedFkNameLower + " 引用的 " + parentTable + " 父行必须保留")
                    .isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM " + childTable + " WHERE id = " + childId))
                    .isEqualTo(1L);
        } finally {
            conn.rollback(outerSp);
        }
    }

    private static void assertDuplicateKeyInSavepoint(
            Connection conn,
            String engineLabel,
            String label,
            SqlRunnable action
    ) throws SQLException {
        SQLException ex = expectSqlExceptionInSavepoint(conn, action);
        boolean isH2Unique = "23505".equals(ex.getSQLState());
        boolean isMySqlUnique = "23000".equals(ex.getSQLState()) && ex.getErrorCode() == 1062;
        assertThat(isH2Unique || isMySqlUnique)
                .as(engineLabel + ": " + label + " 应触发主键/唯一键冲突 (H2 23505 或 MySQL 23000/1062)，实际 state="
                        + ex.getSQLState() + ", code=" + ex.getErrorCode() + ", msg=" + ex.getMessage())
                .isTrue();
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

    private static void assertAnyForeignKeyInSavepoint(
            Connection conn,
            String engineLabel,
            String label,
            SqlRunnable action
    ) throws SQLException {
        SQLException ex = expectSqlExceptionInSavepoint(conn, action);
        assertThat(DbConstraintClassifier.extractConstraintName(ex))
                .as(engineLabel + ": 外键冲突不应被误分类为 UNIQUE/CHECK (" + label + ")")
                .isEmpty();
        boolean isH2Fk = "23506".equals(ex.getSQLState()) || "23503".equals(ex.getSQLState());
        boolean isMySqlFk = "23000".equals(ex.getSQLState())
                && (ex.getErrorCode() == 1451 || ex.getErrorCode() == 1452);
        assertThat(isH2Fk || isMySqlFk)
                .as(engineLabel + ": " + label + " 应返回外键异常 H2 23506/23503 或 MySQL 1451/1452，实际 state="
                        + ex.getSQLState() + ", code=" + ex.getErrorCode() + ", msg=" + ex.getMessage())
                .isTrue();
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

    private record CompositeImportedFkMeta(
            String name,
            List<String> fkColumns,
            String pkTable,
            List<String> pkColumns,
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

    private static Map<String, List<String>> readUniqueIndexesLower(Connection conn, String tableName)
            throws SQLException {
        Map<String, TreeMap<Integer, String>> orderedColsByIndex = new LinkedHashMap<>();
        DatabaseMetaData meta = conn.getMetaData();
        for (String candidateTable : List.of(tableName.toLowerCase(Locale.ROOT), tableName.toUpperCase(Locale.ROOT))) {
            try (ResultSet rs = meta.getIndexInfo(conn.getCatalog(), conn.getSchema(), candidateTable, true, false)) {
                while (rs.next()) {
                    short type = rs.getShort("TYPE");
                    if (type == DatabaseMetaData.tableIndexStatistic) {
                        continue;
                    }
                    boolean nonUnique = rs.getBoolean("NON_UNIQUE");
                    if (nonUnique) {
                        continue;
                    }
                    String rawIdxName = rs.getString("INDEX_NAME");
                    String colName = rs.getString("COLUMN_NAME");
                    int ordinal = rs.getInt("ORDINAL_POSITION");
                    if (rawIdxName != null && colName != null && ordinal > 0) {
                        String normalizedIdxName = rawIdxName.toLowerCase(Locale.ROOT)
                                .replaceFirst("_index_[a-z0-9]+$", "");
                        orderedColsByIndex
                                .computeIfAbsent(normalizedIdxName, k -> new TreeMap<>())
                                .put(ordinal, colName.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (!orderedColsByIndex.isEmpty()) {
                break;
            }
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, TreeMap<Integer, String>> e : orderedColsByIndex.entrySet()) {
            out.put(e.getKey(), List.copyOf(e.getValue().values()));
        }
        return out;
    }

    private static Map<String, CompositeImportedFkMeta> readImportedForeignKeysLower(
            Connection conn,
            String tableName
    ) throws SQLException {
        record RawFkPart(int seq, String fkCol, String pkTable, String pkCol, short updateRule, short deleteRule) {
        }
        Map<String, TreeMap<Integer, RawFkPart>> partsByFk = new LinkedHashMap<>();
        DatabaseMetaData meta = conn.getMetaData();
        for (String candidateTable : List.of(tableName.toLowerCase(Locale.ROOT), tableName.toUpperCase(Locale.ROOT))) {
            try (ResultSet rs = meta.getImportedKeys(conn.getCatalog(), conn.getSchema(), candidateTable)) {
                while (rs.next()) {
                    String fkName = rs.getString("FK_NAME");
                    String fkTable = rs.getString("FKTABLE_NAME");
                    String fkCol = rs.getString("FKCOLUMN_NAME");
                    String pkTable = rs.getString("PKTABLE_NAME");
                    String pkCol = rs.getString("PKCOLUMN_NAME");
                    int keySeq = rs.getInt("KEY_SEQ");
                    short updateRule = rs.getShort("UPDATE_RULE");
                    short deleteRule = rs.getShort("DELETE_RULE");
                    if (fkName != null && fkTable != null && fkTable.equalsIgnoreCase(tableName)) {
                        String key = fkName.toLowerCase(Locale.ROOT);
                        partsByFk.computeIfAbsent(key, k -> new TreeMap<>())
                                .put(keySeq, new RawFkPart(
                                        keySeq,
                                        fkCol == null ? "" : fkCol.toLowerCase(Locale.ROOT),
                                        pkTable == null ? "" : pkTable.toLowerCase(Locale.ROOT),
                                        pkCol == null ? "" : pkCol.toLowerCase(Locale.ROOT),
                                        updateRule,
                                        deleteRule
                                ));
                    }
                }
            }
            if (!partsByFk.isEmpty()) {
                break;
            }
        }
        Map<String, CompositeImportedFkMeta> out = new LinkedHashMap<>();
        for (Map.Entry<String, TreeMap<Integer, RawFkPart>> entry : partsByFk.entrySet()) {
            List<String> fkCols = new ArrayList<>();
            List<String> pkCols = new ArrayList<>();
            String pkTable = "";
            short updateRule = DatabaseMetaData.importedKeyNoAction;
            short deleteRule = DatabaseMetaData.importedKeyNoAction;
            for (RawFkPart part : entry.getValue().values()) {
                fkCols.add(part.fkCol());
                pkCols.add(part.pkCol());
                pkTable = part.pkTable();
                updateRule = part.updateRule();
                deleteRule = part.deleteRule();
            }
            out.put(entry.getKey(), new CompositeImportedFkMeta(
                    entry.getKey(),
                    List.copyOf(fkCols),
                    pkTable,
                    List.copyOf(pkCols),
                    updateRule,
                    deleteRule
            ));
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
