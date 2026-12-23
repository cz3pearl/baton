package me.mzj.baton.lang.inst;

import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.model.BuiltinTypes;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 步骤 4.2 {@code V10} 五张运行表（{@code run_instance}、{@code run_instance_material}、
 * {@code run_field_state}、{@code run_field_value}、{@code run_value_source}）全部 39 条命名约束
 * （9 条 {@code UNIQUE}、15 条无级联 {@code FOREIGN KEY}、15 条 {@code CHECK}）与 25 列非主键 {@code NOT NULL}
 * 物理约束双端共享反向核对器（H2 与 {@code @Tag("mysql")} 真实临时库共用，类名不以 {@code Test} 结尾）。
 */
public final class RunInstanceConstraintVerification {

    private RunInstanceConstraintVerification() {
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

        AtomicInteger identCounter = new AtomicInteger(10);

        try (Connection conn = dataSource.getConnection()) {
            // 准备基础静态类型版本与执行记录
            long entryTypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/inst_chk/entry', 'STATIC')");
            long entryVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '实例约束入口', '测试句。', '9.18',
                        '2026-12-21 10:00:00', 'SELF', 0
                    )
                    """.formatted(entryTypeDefId));

            // 单独准备一个无任何字段或执行引用的 FINAL type_version，专门用于隔离验证 fk_run_instance_type_version 物理 DELETE 拦截（V9）
            long childOnlyTypeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/inst_chk/child_v9', 'STATIC')");
            long childOnlyVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '仅被实例引用子版本', '子句。', '9.18',
                        '2026-12-21 10:00:00', 'SELF', 0
                    )
                    """.formatted(childOnlyTypeDefId));

            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'EXECUTION')");
            long exec1Id = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'RUNNING')
                    """.formatted(entryVerId));
            // exec2 仅被 run_instance 引用（不写 run_plan 或 run_material_doc），专门用于隔离验证 fk_run_instance_execution 物理 DELETE 拦截
            long exec2OnlyForInstFkId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r02', 's2', %d, 'RUNNING')
                    """.formatted(entryVerId));

            long doc1Id = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 1, 'RAW_DATA', '首份实例约束测试素材内容', 12)
                    """.formatted(exec1Id));
            long docOnlyForInstMatId = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 2, 'RAW_DATA', '仅实例素材关联的文档', 10)
                    """.formatted(exec1Id));
            long docOnlyForValSrcId = insertReturningId(conn, """
                    INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                    VALUES (%d, 3, 'USER_SUPPLEMENT', '仅提取结果出处关联的文档', 12)
                    """.formatted(exec1Id));

            // ==================== 一、run_instance（2 UNIQUE + 5 FK + 4 CHECK + 6 NOT NULL） ====================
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

            // 1.1 uk_run_instance_ident：重复 ident 被拒
            assertUniqueOrCheck(engineLabel, "uk_run_instance_ident", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES (
                        'r01', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec2OnlyForInstFkId, entryVerId)));

            // 1.2 uk_run_instance_active_list_item：同父同字段同 item_seq 两个 active_marker = 1 被拒；置作废后多行 NULL 与新活跃项放行
            String activeLeaf1Ident = nextRegisteredIdent(conn, identCounter);
            long listLeaf1Id = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'tags', 1,
                        'LIST_ITEM_LEAF', 'PROCESSING', 0, 1
                    )
                    """.formatted(activeLeaf1Ident, exec1Id, root1Id));
            assertThat(listLeaf1Id).isPositive();

            String dupSlotIdent = nextRegisteredIdent(conn, identCounter);
            assertUniqueOrCheck(engineLabel, "uk_run_instance_active_list_item", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'tags', 1,
                        'LIST_ITEM_LEAF', 'PROCESSING', 0, 1
                    )
                    """.formatted(dupSlotIdent, exec1Id, root1Id)));

            // 将旧项置为已作废（active_marker = NULL），再在同槽位插入第二条已作废行（多行 active_marker = NULL 放行）及新活跃行（active_marker = 1 放行）
            executeUpdate(conn, """
                    UPDATE run_instance
                    SET voided = 1, active_marker = NULL, void_reason = '首次作废', voided_at = '2026-12-21 10:05:00'
                    WHERE id = %d
                    """.formatted(listLeaf1Id));
            long secondVoidedSameSlotId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker, void_reason, voided_at
                    ) VALUES (
                        '%s', %d, %d, 'tags', 1,
                        'LIST_ITEM_LEAF', 'PROCESSING', 1, NULL, '二次作废同槽位', '2026-12-21 10:06:00'
                    )
                    """.formatted(dupSlotIdent, exec1Id, root1Id));
            assertThat(secondVoidedSameSlotId).isPositive();

            String rebuiltActiveLeafIdent = nextRegisteredIdent(conn, identCounter);
            long rebuiltActiveLeafId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'tags', 1,
                        'LIST_ITEM_LEAF', 'PROCESSING', 0, 1
                    )
                    """.formatted(rebuiltActiveLeafIdent, exec1Id, root1Id));
            assertThat(rebuiltActiveLeafId).isPositive();

            // 1.3 5 条 FOREIGN KEY（悬空外键写入拦截 + 对被引用父行物理 DELETE 硬拦截）
            // (1) fk_run_instance_ident（G3 物理保护）
            assertForeignKey(engineLabel, "fk_run_instance_ident", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES (
                        'r_unregistered', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec1Id, entryVerId)));
            String identOnlyForFk = nextRegisteredIdent(conn, identCounter);
            insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'fk_ident_slot', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(identOnlyForFk, exec1Id, root1Id, entryVerId));
            assertForeignKey(engineLabel, "fk_run_instance_ident", () -> executeUpdate(conn,
                    "DELETE FROM run_ident WHERE ident = '" + identOnlyForFk + "'"));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_ident WHERE ident = '" + identOnlyForFk + "'")).isEqualTo(1L);

            // (2) fk_run_instance_execution
            String badExecIdent = nextRegisteredIdent(conn, identCounter);
            assertForeignKey(engineLabel, "fk_run_instance_execution", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES (
                        '%s', 999999999, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(badExecIdent, entryVerId)));
            insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES (
                        'r02', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d,
                        'PROCESSING', 0, 1
                    )
                    """.formatted(exec2OnlyForInstFkId, entryVerId));
            assertForeignKey(engineLabel, "fk_run_instance_execution", () -> executeUpdate(conn,
                    "DELETE FROM run_execution WHERE id = " + exec2OnlyForInstFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_execution WHERE id = " + exec2OnlyForInstFkId)).isEqualTo(1L);

            // (3) fk_run_instance_parent
            String badParentIdent = nextRegisteredIdent(conn, identCounter);
            assertForeignKey(engineLabel, "fk_run_instance_parent", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, 999999999, 'sub', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(badParentIdent, exec1Id, entryVerId)));
            long parentOnlyInstId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'parent_holder', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));
            insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'nested_child', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, parentOnlyInstId, entryVerId));
            assertForeignKey(engineLabel, "fk_run_instance_parent", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + parentOnlyInstId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + parentOnlyInstId)).isEqualTo(1L);

            // (4) fk_run_instance_type_version（V9 物理保护）
            String badVerIdent = nextRegisteredIdent(conn, identCounter);
            assertForeignKey(engineLabel, "fk_run_instance_type_version", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'bad_ver', 'COMPOSITE', 'STATIC_OR_BUILTIN', 999999999, 'PROCESSING', 0, 1
                    )
                    """.formatted(badVerIdent, exec1Id, root1Id)));
            insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'v9_ver_child', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, childOnlyVerId));
            assertForeignKey(engineLabel, "fk_run_instance_type_version", () -> executeUpdate(conn,
                    "DELETE FROM type_version WHERE id = " + childOnlyVerId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM type_version WHERE id = " + childOnlyVerId)).isEqualTo(1L);

            // (5) fk_run_instance_voided_by（R2 物理保护）
            String badVoiderIdent = nextRegisteredIdent(conn, identCounter);
            assertForeignKey(engineLabel, "fk_run_instance_voided_by", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status,
                        voided, active_marker, void_reason, voided_by_instance_id, voided_at
                    ) VALUES (
                        '%s', %d, %d, 'bad_voider', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING',
                        1, NULL, '悬空作废者', 999999999, '2026-12-21 10:10:00'
                    )
                    """.formatted(badVoiderIdent, exec1Id, root1Id, entryVerId)));
            long voiderOnlyInstId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'voider_holder', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));
            insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status,
                        voided, active_marker, void_reason, voided_by_instance_id, voided_at
                    ) VALUES (
                        '%s', %d, %d, 'voided_target', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING',
                        1, NULL, '被新实例取代', %d, '2026-12-21 10:10:00'
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId, voiderOnlyInstId));
            assertForeignKey(engineLabel, "fk_run_instance_voided_by", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + voiderOnlyInstId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + voiderOnlyInstId)).isEqualTo(1L);

            // 1.4 4 条 CHECK（含三值逻辑全分支单点反例）
            // (1) chk_run_instance_parent
            String chkInstIdent = nextRegisteredIdent(conn, identCounter);
            String[] badParentSqls = new String[]{
                    // 根实例误带 parent_field_ident
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, NULL, 'orphan_field', NULL, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // 根实例误带 item_seq
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, NULL, NULL, 1, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // COMPOSITE 子实例缺 parent_field_ident (NULL)
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, NULL, NULL, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id, entryVerId),
                    // LIST_ITEM_LEAF 子节点缺 parent_field_ident (NULL)
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, NULL, 1, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id),
                    // 子实例 item_seq = 0 与 -1
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'sub_zero', 0, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id, entryVerId),
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'sub_neg', -1, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id, entryVerId)
            };
            for (String sql : badParentSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_parent", () -> insertReturningId(conn, sql));
            }
            // 根实例设为 LIST_ITEM_LEAF（同时违反 chk_run_instance_parent 与 chk_run_instance_node_type）
            SQLException rootLeafEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, NULL, NULL, NULL, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id)));
            assertThat(DbConstraintClassifier.extractConstraintName(rootLeafEx))
                    .isIn(Optional.of("chk_run_instance_parent"), Optional.of("chk_run_instance_node_type"));

            // (2) chk_run_instance_node_type
            String[] badNodeTypeSqls = new String[]{
                    // COMPOSITE 缺 type_kind (NULL 三值逻辑)
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', NULL, %d, NULL, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // COMPOSITE 未知 type_kind
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'OTHER', %d, NULL, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // STATIC_OR_BUILTIN 缺 type_version_id
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', NULL, NULL, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id),
                    // STATIC_OR_BUILTIN 误带 dynamic_type_id
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 1, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // DYNAMIC 缺 dynamic_type_id
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'DYNAMIC', NULL, NULL, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id),
                    // DYNAMIC 误带 type_version_id
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'DYNAMIC', %d, 1, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // LIST_ITEM_LEAF 缺 item_seq (NULL)
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'tags', NULL, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id),
                    // LIST_ITEM_LEAF 误带 type_kind / type_version_id / dynamic_type_id
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'tags', 99, 'LIST_ITEM_LEAF', 'STATIC_OR_BUILTIN', 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id),
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'tags', 99, 'LIST_ITEM_LEAF', %d, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id, entryVerId),
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, dynamic_type_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'tags', 99, 'LIST_ITEM_LEAF', 1, 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id),
                    // 未知 node_kind
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'tags', 99, 'UNKNOWN_NODE', 'PROCESSING', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, root1Id)
            };
            for (String sql : badNodeTypeSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_node_type", () -> insertReturningId(conn, sql));
            }

            // (3) chk_run_instance_status
            String[] badInstStatusSqls = new String[]{
                    // PROCESSING 带 completed_at
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, completed_at, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', '2026-12-21 11:00:00', 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // COMPLETED 缺 completed_at (NULL)
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, completed_at, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'COMPLETED', NULL, 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // 未知状态
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, completed_at, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PAUSED', NULL, 0, 1)
                    """.formatted(chkInstIdent, exec1Id, entryVerId)
            };
            for (String sql : badInstStatusSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_status", () -> insertReturningId(conn, sql));
            }

            // (4) chk_run_instance_voided（含 voided=0 下 active_marker=NULL 三值逻辑零逃逸）
            String[] badVoidedSqls = new String[]{
                    // voided = 0 但 active_marker = NULL
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, NULL)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // voided = 0 但 active_marker = 0
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 0)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // voided = 0 误带 void_reason / voided_by_instance_id / voided_at
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, void_reason
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, '误带原因')
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, voided_by_instance_id
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, %d)
                    """.formatted(chkInstIdent, exec1Id, entryVerId, root1Id),
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, voided_at
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // voided = 1 但 active_marker = 1
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, void_reason, voided_at
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 1, 1, '原因', '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // voided = 1 缺 void_reason 或缺 voided_at
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, void_reason, voided_at
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 1, NULL, NULL, '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, void_reason, voided_at
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 1, NULL, '原因', NULL)
                    """.formatted(chkInstIdent, exec1Id, entryVerId),
                    // voided = 2
                    """
                    INSERT INTO run_instance (
                        ident, execution_id, node_kind, type_kind, type_version_id,
                        status, voided, active_marker, void_reason, voided_at
                    ) VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 2, NULL, '原因', '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId)
            };
            for (String sql : badVoidedSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_voided", () -> insertReturningId(conn, sql));
            }

            // 1.5 run_instance 6 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "ident", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker, created_at)
                    VALUES (NULL, %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, '2026-12-21 11:00:00')
                    """.formatted(exec1Id, entryVerId)));
            assertNotNullColumn(engineLabel, "execution_id", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker, created_at)
                    VALUES ('%s', NULL, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, entryVerId)));
            assertNotNullColumn(engineLabel, "node_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker, created_at)
                    VALUES ('%s', %d, NULL, 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId)));
            assertNotNullColumn(engineLabel, "status", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker, created_at)
                    VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, NULL, 0, 1, '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId)));
            assertNotNullColumn(engineLabel, "voided", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker, created_at)
                    VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', NULL, 1, '2026-12-21 11:00:00')
                    """.formatted(chkInstIdent, exec1Id, entryVerId)));
            assertNotNullColumn(engineLabel, "created_at", () -> insertReturningId(conn, """
                    INSERT INTO run_instance (ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker, created_at)
                    VALUES ('%s', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1, NULL)
                    """.formatted(chkInstIdent, exec1Id, entryVerId)));

            // ==================== 二、run_instance_material（1 UNIQUE + 2 FK + 3 CHECK + 5 NOT NULL） ====================
            long instOnlyForMatId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'mat_holder', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));

            long instMat1Id = insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, start_pos, end_pos, source_kind)
                    VALUES (%d, 1, %d, NULL, NULL, 'INHERITED')
                    """.formatted(instOnlyForMatId, docOnlyForInstMatId));
            assertThat(instMat1Id).isPositive();
            long instMat2SliceId = insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, start_pos, end_pos, source_kind)
                    VALUES (%d, 2, %d, 3, 3, 'LOOKBACK')
                    """.formatted(instOnlyForMatId, doc1Id));
            assertThat(instMat2SliceId).isPositive();

            // 2.1 uk_run_instance_material_seq
            assertUniqueOrCheck(engineLabel, "uk_run_instance_material_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind)
                    VALUES (%d, 1, %d, 'USER_SUPPLEMENT')
                    """.formatted(instOnlyForMatId, doc1Id)));

            // 2.2 fk_run_instance_material_instance & fk_run_instance_material_doc（含物理 DELETE 拦截）
            assertForeignKey(engineLabel, "fk_run_instance_material_instance", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind)
                    VALUES (999999999, 1, %d, 'INHERITED')
                    """.formatted(doc1Id)));
            assertForeignKey(engineLabel, "fk_run_instance_material_instance", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + instOnlyForMatId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + instOnlyForMatId)).isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_instance_material_doc", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind)
                    VALUES (%d, 3, 999999999, 'INHERITED')
                    """.formatted(instOnlyForMatId)));
            assertForeignKey(engineLabel, "fk_run_instance_material_doc", () -> executeUpdate(conn,
                    "DELETE FROM run_material_doc WHERE id = " + docOnlyForInstMatId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_material_doc WHERE id = " + docOnlyForInstMatId)).isEqualTo(1L);

            // 2.3 3 条 CHECK
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_material_seq", () -> insertReturningId(conn, """
                        INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind)
                        VALUES (%d, %d, %d, 'INHERITED')
                        """.formatted(instOnlyForMatId, badSeq, doc1Id)));
            }
            String[] badMatRanges = new String[]{"1, NULL", "NULL, 5", "0, 5", "6, 5"};
            for (String rangePair : badMatRanges) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_material_range", () -> insertReturningId(conn, """
                        INSERT INTO run_instance_material (instance_id, seq, material_doc_id, start_pos, end_pos, source_kind)
                        VALUES (%d, 10, %d, %s, 'INHERITED')
                        """.formatted(instOnlyForMatId, doc1Id, rangePair)));
            }
            for (String badSrc : new String[]{"ORIGINAL", "UNKNOWN"}) {
                assertUniqueOrCheck(engineLabel, "chk_run_instance_material_source", () -> insertReturningId(conn, """
                        INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind)
                        VALUES (%d, 10, %d, '%s')
                        """.formatted(instOnlyForMatId, doc1Id, badSrc)));
            }

            // 2.4 run_instance_material 5 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "instance_id", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind, created_at)
                    VALUES (NULL, 20, %d, 'INHERITED', '2026-12-21 11:00:00')
                    """.formatted(doc1Id)));
            assertNotNullColumn(engineLabel, "seq", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind, created_at)
                    VALUES (%d, NULL, %d, 'INHERITED', '2026-12-21 11:00:00')
                    """.formatted(instOnlyForMatId, doc1Id)));
            assertNotNullColumn(engineLabel, "material_doc_id", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind, created_at)
                    VALUES (%d, 20, NULL, 'INHERITED', '2026-12-21 11:00:00')
                    """.formatted(instOnlyForMatId)));
            assertNotNullColumn(engineLabel, "source_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind, created_at)
                    VALUES (%d, 20, %d, NULL, '2026-12-21 11:00:00')
                    """.formatted(instOnlyForMatId, doc1Id)));
            assertNotNullColumn(engineLabel, "created_at", () -> insertReturningId(conn, """
                    INSERT INTO run_instance_material (instance_id, seq, material_doc_id, source_kind, created_at)
                    VALUES (%d, 20, %d, 'INHERITED', NULL)
                    """.formatted(instOnlyForMatId, doc1Id)));

            // ==================== 三、run_field_state（2 UNIQUE + 1 FK + 2 CHECK + 5 NOT NULL） ====================
            final long validProblemId = resolveValidBlockedProblemIdIfTablePresent(conn, exec1Id, root1Id);

            long instOnlyForFsId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES (
                        '%s', %d, %d, 'fs_holder', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1
                    )
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));

            long fsOnlyId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 1, 'title', 'PENDING')
                    """.formatted(instOnlyForFsId));
            assertThat(fsOnlyId).isPositive();

            // 正向核对 BLOCKED 与 MISSING_TEMP 合法行均可落库
            long fsRoot1Id = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 1, 'f_lit', 'CONFIRMED')
                    """.formatted(root1Id));
            long fsRoot2Id = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                    VALUES (%d, 2, 'f_blocked', 'BLOCKED', %d)
                    """.formatted(root1Id, validProblemId));
            long fsRoot3Id = insertReturningId(conn, """
                    INSERT INTO run_field_state (
                        instance_id, field_seq, field_ident, status, missing_provided_by, missing_provide_when
                    ) VALUES (%d, 3, 'f_missing', 'MISSING_TEMP', '财务部', '月底结账后')
                    """.formatted(root1Id));
            assertThat(fsRoot1Id).isPositive();
            assertThat(fsRoot2Id).isPositive();
            assertThat(fsRoot3Id).isPositive();

            // 3.1 uk_run_field_state_seq & uk_run_field_state_ident
            assertUniqueOrCheck(engineLabel, "uk_run_field_state_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 1, 'other_ident', 'PENDING')
                    """.formatted(instOnlyForFsId)));
            assertUniqueOrCheck(engineLabel, "uk_run_field_state_ident", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 2, 'title', 'PENDING')
                    """.formatted(instOnlyForFsId)));

            // 3.2 fk_run_field_state_instance（含物理 DELETE 拦截）
            assertForeignKey(engineLabel, "fk_run_field_state_instance", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (999999999, 1, 'title', 'PENDING')
                    """));
            assertForeignKey(engineLabel, "fk_run_field_state_instance", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + instOnlyForFsId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + instOnlyForFsId)).isEqualTo(1L);

            // 3.3 chk_run_field_state_seq & chk_run_field_state_status（含三值逻辑全分支）
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_state_seq", () -> insertReturningId(conn, """
                        INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                        VALUES (%d, %d, 'bad_seq_f', 'PENDING')
                        """.formatted(root1Id, badSeq)));
            }
            for (String plainStatus : new String[]{"PENDING", "CONFIRMED", "AWAITING_GUIDE"}) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_state_status", () -> insertReturningId(conn, """
                        INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                        VALUES (%d, 10, 'chk_f', '%s', %d)
                        """.formatted(root1Id, plainStatus, validProblemId)));
                assertUniqueOrCheck(engineLabel, "chk_run_field_state_status", () -> insertReturningId(conn, """
                        INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, missing_provided_by)
                        VALUES (%d, 10, 'chk_f', '%s', '甲')
                        """.formatted(root1Id, plainStatus)));
                assertUniqueOrCheck(engineLabel, "chk_run_field_state_status", () -> insertReturningId(conn, """
                        INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, missing_provide_when)
                        VALUES (%d, 10, 'chk_f', '%s', '明日')
                        """.formatted(root1Id, plainStatus)));
            }
            String[] badFieldStateStatusSqls = new String[]{
                    // BLOCKED 缺 blocked_by_problem_id (NULL) 或误带暂缺列
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                    VALUES (%d, 10, 'chk_f', 'BLOCKED', NULL)
                    """.formatted(root1Id),
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id, missing_provided_by)
                    VALUES (%d, 10, 'chk_f', 'BLOCKED', %d, '甲')
                    """.formatted(root1Id, validProblemId),
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id, missing_provide_when)
                    VALUES (%d, 10, 'chk_f', 'BLOCKED', %d, '明日')
                    """.formatted(root1Id, validProblemId),
                    // MISSING_TEMP 单缺或全缺暂缺列，或误带 blocked_by_problem_id
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, missing_provided_by, missing_provide_when)
                    VALUES (%d, 10, 'chk_f', 'MISSING_TEMP', NULL, '明日')
                    """.formatted(root1Id),
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, missing_provided_by, missing_provide_when)
                    VALUES (%d, 10, 'chk_f', 'MISSING_TEMP', '甲', NULL)
                    """.formatted(root1Id),
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, missing_provided_by, missing_provide_when)
                    VALUES (%d, 10, 'chk_f', 'MISSING_TEMP', NULL, NULL)
                    """.formatted(root1Id),
                    """
                    INSERT INTO run_field_state (
                        instance_id, field_seq, field_ident, status, blocked_by_problem_id, missing_provided_by, missing_provide_when
                    ) VALUES (%d, 10, 'chk_f', 'MISSING_TEMP', %d, '甲', '明日')
                    """.formatted(root1Id, validProblemId),
                    // 未知状态
                    """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 10, 'chk_f', 'SKIPPED')
                    """.formatted(root1Id)
            };
            for (String sql : badFieldStateStatusSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_state_status", () -> insertReturningId(conn, sql));
            }

            // 3.4 run_field_state 5 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "instance_id", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, updated_at)
                    VALUES (NULL, 20, 'nn_f', 'PENDING', '2026-12-21 11:00:00')
                    """));
            assertNotNullColumn(engineLabel, "field_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, updated_at)
                    VALUES (%d, NULL, 'nn_f', 'PENDING', '2026-12-21 11:00:00')
                    """.formatted(root1Id)));
            assertNotNullColumn(engineLabel, "field_ident", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, updated_at)
                    VALUES (%d, 20, NULL, 'PENDING', '2026-12-21 11:00:00')
                    """.formatted(root1Id)));
            assertNotNullColumn(engineLabel, "status", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, updated_at)
                    VALUES (%d, 20, 'nn_f', NULL, '2026-12-21 11:00:00')
                    """.formatted(root1Id)));
            assertNotNullColumn(engineLabel, "updated_at", () -> insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, updated_at)
                    VALUES (%d, 20, 'nn_f', 'PENDING', NULL)
                    """.formatted(root1Id)));

            // ==================== 四、run_field_value（3 UNIQUE + 4 FK + 4 CHECK + 6 NOT NULL） ====================
            long fsOnlyForFvFkId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 4, 'f_fv_fk', 'CONFIRMED')
                    """.formatted(root1Id));
            long leafOnlyForListItemFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'lit_list', 1, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id));
            long childOnlyForChildFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'single_comp', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));
            long leafOnlyForRefFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'ref_target_list', 1, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id));
            long unboundInstA = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'unbound_a', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));
            long unboundLeafB = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                        node_kind, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'unbound_b', 1, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id));

            // 两条单值字面量行（list_item_instance_id 与 child_instance_id 均为 NULL，验证多行 NULL 在单列唯一键下放行）
            long fvLitNull1 = insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 1, NULL, 'LITERAL', '文本一', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsRoot1Id));
            long fvLitNull2 = insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 1, NULL, 'LITERAL', '文本二', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOnlyForFvFkId));
            assertThat(fvLitNull1).isPositive();
            assertThat(fvLitNull2).isPositive();

            long fsListId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 5, 'lit_list', 'CONFIRMED')
                    """.formatted(root1Id));
            long fvListItem1 = insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 1, %d, 'LITERAL', '列表项一', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsListId, leafOnlyForListItemFkId));
            assertThat(fvListItem1).isPositive();

            long fsCompId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 6, 'single_comp', 'CONFIRMED')
                    """.formatted(root1Id));
            long fvComp1 = insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, child_instance_id, source_kind, item_status
                    ) VALUES (%d, 1, NULL, 'COMPOSITE', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsCompId, childOnlyForChildFkId));
            assertThat(fvComp1).isPositive();

            long fsRefId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 7, 'single_ref', 'CONFIRMED')
                    """.formatted(root1Id));
            long fvRef1 = insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, ref_instance_id, source_kind, item_status
                    ) VALUES (%d, 1, NULL, 'REF', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsRefId, leafOnlyForRefFkId));
            assertThat(fvRef1).isPositive();

            // 4.1 3 条 UNIQUE
            assertUniqueOrCheck(engineLabel, "uk_run_field_value_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 1, 'LITERAL', '重复序号', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsRoot1Id)));
            assertUniqueOrCheck(engineLabel, "uk_run_field_value_list_item", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 2, %d, 'LITERAL', '重复绑定同一列表项', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsListId, leafOnlyForListItemFkId)));
            long fsOtherCompId = insertReturningId(conn, """
                    INSERT INTO run_field_state (instance_id, field_seq, field_ident, status)
                    VALUES (%d, 8, 'other_comp', 'CONFIRMED')
                    """.formatted(root1Id));
            assertUniqueOrCheck(engineLabel, "uk_run_field_value_child", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, child_instance_id, source_kind, item_status
                    ) VALUES (%d, 1, 'COMPOSITE', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, childOnlyForChildFkId)));

            // 4.2 4 条 FOREIGN KEY（悬空外键拦截 + 物理 DELETE 硬拦截）
            assertForeignKey(engineLabel, "fk_run_field_value_field_state", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status
                    ) VALUES (999999999, 1, 'LITERAL', '悬空字段状态', 'ORIGINAL', 'CONFIRMED')
                    """));
            assertForeignKey(engineLabel, "fk_run_field_value_field_state", () -> executeUpdate(conn,
                    "DELETE FROM run_field_state WHERE id = " + fsOnlyForFvFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_field_state WHERE id = " + fsOnlyForFvFkId)).isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_field_value_list_item", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, list_item_instance_id, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 9, 999999999, 'LITERAL', '悬空列表项节点', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsListId)));
            assertForeignKey(engineLabel, "fk_run_field_value_list_item", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + leafOnlyForListItemFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + leafOnlyForListItemFkId)).isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_field_value_child", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, child_instance_id, source_kind, item_status
                    ) VALUES (%d, 1, 'COMPOSITE', 999999999, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId)));
            assertForeignKey(engineLabel, "fk_run_field_value_child", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + childOnlyForChildFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + childOnlyForChildFkId)).isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_field_value_ref", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, ref_instance_id, source_kind, item_status
                    ) VALUES (%d, 9, 'REF', 999999999, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsRefId)));
            assertForeignKey(engineLabel, "fk_run_field_value_ref", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + leafOnlyForRefFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + leafOnlyForRefFkId)).isEqualTo(1L);

            // 4.3 4 条 CHECK
            // (1) chk_run_field_value_seq
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_seq", () -> insertReturningId(conn, """
                        INSERT INTO run_field_value (
                            field_state_id, item_seq, value_kind, literal_value, source_kind, item_status
                        ) VALUES (%d, %d, 'LITERAL', '非法序号', 'ORIGINAL', 'CONFIRMED')
                        """.formatted(fsOtherCompId, badSeq)));
            }

            // (2) chk_run_field_value_payload（四种 value_kind 载荷互斥、自指、出处配对及未知 value_kind 全分支）
            String[] badPayloadSqls = new String[]{
                    // LITERAL 缺 literal_value 或混带 child / ref
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status)
                    VALUES (%d, 10, 'LITERAL', NULL, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'LITERAL', '混带子实例', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'LITERAL', '混带引用', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundLeafB),
                    // COMPOSITE 缺 child_instance_id、混带 literal / ref、或 list_item_instance_id <> child_instance_id
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'COMPOSITE', NULL, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'COMPOSITE', '混带文字', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, child_instance_id, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'COMPOSITE', %d, %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA, unboundLeafB),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, list_item_instance_id, value_kind, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, %d, 'COMPOSITE', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundLeafB, unboundInstA),
                    // REF 缺 ref_instance_id、混带 literal / child、配 DEFINITION 出处、或 list_item_instance_id = ref_instance_id 自指
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'REF', NULL, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'REF', '混带文字', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundLeafB),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, child_instance_id, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'REF', %d, %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA, unboundLeafB),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'REF', %d, 'DEFINITION', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundLeafB),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, list_item_instance_id, value_kind, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, %d, 'REF', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundLeafB, unboundLeafB),
                    // DEF_DATA 缺 child_instance_id、带 list_item_instance_id、混带 literal / ref、或非 DEFINITION 出处
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'DEF_DATA', NULL, 'DEFINITION', 'CONFIRMED')
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, list_item_instance_id, value_kind, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, %d, 'DEF_DATA', %d, 'DEFINITION', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA, unboundInstA),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'DEF_DATA', '混带文字', %d, 'DEFINITION', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, child_instance_id, ref_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'DEF_DATA', %d, %d, 'DEFINITION', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA, unboundLeafB),
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, child_instance_id, source_kind, item_status)
                    VALUES (%d, 10, 'DEF_DATA', %d, 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId, unboundInstA),
                    // 未知 value_kind
                    """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status)
                    VALUES (%d, 10, 'JSON_OBJ', '{}', 'ORIGINAL', 'CONFIRMED')
                    """.formatted(fsOtherCompId)
            };
            for (String sql : badPayloadSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_payload", () -> insertReturningId(conn, sql));
            }

            // (3) chk_run_field_value_source
            for (String badSrc : new String[]{"INHERITED", "UNKNOWN"}) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_source", () -> insertReturningId(conn, """
                        INSERT INTO run_field_value (
                            field_state_id, item_seq, value_kind, literal_value, source_kind, item_status
                        ) VALUES (%d, 11, 'LITERAL', '合法载荷测试非法出处', '%s', 'CONFIRMED')
                        """.formatted(fsOtherCompId, badSrc)));
            }

            // (4) chk_run_field_value_status
            for (String plainItemStatus : new String[]{"PENDING", "CONFIRMED", "AWAITING_GUIDE"}) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_status", () -> insertReturningId(conn, """
                        INSERT INTO run_field_value (
                            field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, blocked_by_problem_id
                        ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', '%s', %d)
                        """.formatted(fsOtherCompId, plainItemStatus, validProblemId)));
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_status", () -> insertReturningId(conn, """
                        INSERT INTO run_field_value (
                            field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, missing_provided_by
                        ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', '%s', '甲')
                        """.formatted(fsOtherCompId, plainItemStatus)));
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_status", () -> insertReturningId(conn, """
                        INSERT INTO run_field_value (
                            field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, missing_provide_when
                        ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', '%s', '明日')
                        """.formatted(fsOtherCompId, plainItemStatus)));
            }
            String[] badItemStatusSqls = new String[]{
                    """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, blocked_by_problem_id
                    ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', 'BLOCKED', NULL)
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, blocked_by_problem_id, missing_provided_by
                    ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', 'BLOCKED', %d, '甲')
                    """.formatted(fsOtherCompId, validProblemId),
                    """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, missing_provided_by, missing_provide_when
                    ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', 'MISSING_TEMP', NULL, '明日')
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, missing_provided_by, missing_provide_when
                    ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', 'MISSING_TEMP', '甲', NULL)
                    """.formatted(fsOtherCompId),
                    """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind,
                        item_status, blocked_by_problem_id, missing_provided_by, missing_provide_when
                    ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', 'MISSING_TEMP', %d, '甲', '明日')
                    """.formatted(fsOtherCompId, validProblemId),
                    """
                    INSERT INTO run_field_value (
                        field_state_id, item_seq, value_kind, literal_value, source_kind, item_status
                    ) VALUES (%d, 12, 'LITERAL', '值', 'ORIGINAL', 'SKIPPED')
                    """.formatted(fsOtherCompId)
            };
            for (String sql : badItemStatusSqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_field_value_status", () -> insertReturningId(conn, sql));
            }

            // 4.4 run_field_value 6 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "field_state_id", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, created_at)
                    VALUES (NULL, 20, 'LITERAL', '值', 'ORIGINAL', 'CONFIRMED', '2026-12-21 11:00:00')
                    """));
            assertNotNullColumn(engineLabel, "item_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, created_at)
                    VALUES (%d, NULL, 'LITERAL', '值', 'ORIGINAL', 'CONFIRMED', '2026-12-21 11:00:00')
                    """.formatted(fsOtherCompId)));
            assertNotNullColumn(engineLabel, "value_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, created_at)
                    VALUES (%d, 20, NULL, '值', 'ORIGINAL', 'CONFIRMED', '2026-12-21 11:00:00')
                    """.formatted(fsOtherCompId)));
            assertNotNullColumn(engineLabel, "source_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, created_at)
                    VALUES (%d, 20, 'LITERAL', '值', NULL, 'CONFIRMED', '2026-12-21 11:00:00')
                    """.formatted(fsOtherCompId)));
            assertNotNullColumn(engineLabel, "item_status", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, created_at)
                    VALUES (%d, 20, 'LITERAL', '值', 'ORIGINAL', NULL, '2026-12-21 11:00:00')
                    """.formatted(fsOtherCompId)));
            assertNotNullColumn(engineLabel, "created_at", () -> insertReturningId(conn, """
                    INSERT INTO run_field_value (field_state_id, item_seq, value_kind, literal_value, source_kind, item_status, created_at)
                    VALUES (%d, 20, 'LITERAL', '值', 'ORIGINAL', 'CONFIRMED', NULL)
                    """.formatted(fsOtherCompId)));

            // ==================== 五、run_value_source（1 UNIQUE + 3 FK + 2 CHECK + 3 NOT NULL） ====================
            long instOnlyForBasisFkId = insertReturningId(conn, """
                    INSERT INTO run_instance (
                        ident, execution_id, parent_instance_id, parent_field_ident,
                        node_kind, type_kind, type_version_id, status, voided, active_marker
                    ) VALUES ('%s', %d, %d, 'basis_holder', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                    """.formatted(nextRegisteredIdent(conn, identCounter), exec1Id, root1Id, entryVerId));

            long vsBasisInstId = insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id, basis_field_ident)
                    VALUES (%d, 1, 'BASIS_POSITION', %d, NULL)
                    """.formatted(fvLitNull1, instOnlyForBasisFkId));
            long vsBasisFieldId = insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id, basis_field_ident)
                    VALUES (%d, 2, 'BASIS_POSITION', %d, 'title')
                    """.formatted(fvLitNull1, root1Id));
            long vsMatWholeId = insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 3, 'MATERIAL', %d, NULL, NULL)
                    """.formatted(fvLitNull1, docOnlyForValSrcId));
            long vsMatSliceId = insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 4, 'MATERIAL', %d, 1, 5)
                    """.formatted(fvLitNull1, doc1Id));
            assertThat(vsBasisInstId).isPositive();
            assertThat(vsBasisFieldId).isPositive();
            assertThat(vsMatWholeId).isPositive();
            assertThat(vsMatSliceId).isPositive();

            // 5.1 uk_run_value_source_seq
            assertUniqueOrCheck(engineLabel, "uk_run_value_source_seq", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (%d, 1, 'MATERIAL', %d)
                    """.formatted(fvLitNull1, doc1Id)));

            // 5.2 3 条 FOREIGN KEY（悬空外键拦截 + 物理 DELETE 硬拦截）
            assertForeignKey(engineLabel, "fk_run_value_source_field_value", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (999999999, 1, 'MATERIAL', %d)
                    """.formatted(doc1Id)));
            assertForeignKey(engineLabel, "fk_run_value_source_field_value", () -> executeUpdate(conn,
                    "DELETE FROM run_field_value WHERE id = " + fvLitNull1));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_field_value WHERE id = " + fvLitNull1)).isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_value_source_doc", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (%d, 5, 'MATERIAL', 999999999)
                    """.formatted(fvLitNull1)));
            assertForeignKey(engineLabel, "fk_run_value_source_doc", () -> executeUpdate(conn,
                    "DELETE FROM run_material_doc WHERE id = " + docOnlyForValSrcId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_material_doc WHERE id = " + docOnlyForValSrcId)).isEqualTo(1L);

            assertForeignKey(engineLabel, "fk_run_value_source_basis_instance", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id)
                    VALUES (%d, 5, 'BASIS_POSITION', 999999999)
                    """.formatted(fvLitNull1)));
            assertForeignKey(engineLabel, "fk_run_value_source_basis_instance", () -> executeUpdate(conn,
                    "DELETE FROM run_instance WHERE id = " + instOnlyForBasisFkId));
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM run_instance WHERE id = " + instOnlyForBasisFkId)).isEqualTo(1L);

            // 5.3 2 条 CHECK
            for (int badSeq : new int[]{0, -1}) {
                assertUniqueOrCheck(engineLabel, "chk_run_value_source_seq", () -> insertReturningId(conn, """
                        INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                        VALUES (%d, %d, 'MATERIAL', %d)
                        """.formatted(fvLitNull1, badSeq, doc1Id)));
            }
            String[] badEntrySqls = new String[]{
                    // MATERIAL 缺 material_doc_id、混带 basis_*、或单侧/越界片段范围
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (%d, 10, 'MATERIAL', NULL)
                    """.formatted(fvLitNull1),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, basis_instance_id)
                    VALUES (%d, 10, 'MATERIAL', %d, %d)
                    """.formatted(fvLitNull1, doc1Id, root1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, basis_field_ident)
                    VALUES (%d, 10, 'MATERIAL', %d, 'title')
                    """.formatted(fvLitNull1, doc1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 10, 'MATERIAL', %d, 1, NULL)
                    """.formatted(fvLitNull1, doc1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 10, 'MATERIAL', %d, NULL, 5)
                    """.formatted(fvLitNull1, doc1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 10, 'MATERIAL', %d, 0, 5)
                    """.formatted(fvLitNull1, doc1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos)
                    VALUES (%d, 10, 'MATERIAL', %d, 6, 5)
                    """.formatted(fvLitNull1, doc1Id),
                    // BASIS_POSITION 缺 basis_instance_id 或混带素材列
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id)
                    VALUES (%d, 10, 'BASIS_POSITION', NULL)
                    """.formatted(fvLitNull1),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id, material_doc_id)
                    VALUES (%d, 10, 'BASIS_POSITION', %d, %d)
                    """.formatted(fvLitNull1, root1Id, doc1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id, start_pos)
                    VALUES (%d, 10, 'BASIS_POSITION', %d, 1)
                    """.formatted(fvLitNull1, root1Id),
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, basis_instance_id, end_pos)
                    VALUES (%d, 10, 'BASIS_POSITION', %d, 5)
                    """.formatted(fvLitNull1, root1Id),
                    // 未知 entry_kind
                    """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (%d, 10, 'QUOTE', %d)
                    """.formatted(fvLitNull1, doc1Id)
            };
            for (String sql : badEntrySqls) {
                assertUniqueOrCheck(engineLabel, "chk_run_value_source_entry", () -> insertReturningId(conn, sql));
            }

            // 5.4 run_value_source 3 列非主键 NOT NULL
            assertNotNullColumn(engineLabel, "field_value_id", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (NULL, 20, 'MATERIAL', %d)
                    """.formatted(doc1Id)));
            assertNotNullColumn(engineLabel, "seq", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (%d, NULL, 'MATERIAL', %d)
                    """.formatted(fvLitNull1, doc1Id)));
            assertNotNullColumn(engineLabel, "entry_kind", () -> insertReturningId(conn, """
                    INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                    VALUES (%d, 20, NULL, %d)
                    """.formatted(fvLitNull1, doc1Id)));
        } finally {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            }
        }

        return engineLabel + " V10 五张运行表物理约束反向核对全部通过：9 条 UNIQUE、15 条无级联 FOREIGN KEY（含悬空外键拦截与被引用父行物理 DELETE 拦截）、"
                + "15 条 CHECK（含三值逻辑全分支）及 25 列非主键 NOT NULL 约束均精确命中";
    }

    private static long resolveValidBlockedProblemIdIfTablePresent(Connection conn, long exec1Id, long root1Id)
            throws SQLException {
        if (!hasTable(conn, "run_problem")) {
            return 1L;
        }
        long problemId = insertReturningId(conn, """
                INSERT INTO run_problem (
                    execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                    found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                    hand_to, outcome, resolved_at
                ) VALUES (
                    %d, 1, 'DEFINITION_FAILED', 'INSTANCE', %d, 'f_blocked',
                    'VERIFICATION', '动态定义静态检查', 'AI_OR_MECHANICAL', '测试受阻', '实例表状态约束核对预置问题',
                    'DESIGN', 'HANDED_TO_DESIGN', '2026-12-21 10:02:00'
                )
                """.formatted(exec1Id, root1Id));
        assertThat(problemId).isPositive();
        return problemId;
    }

    private static boolean hasTable(Connection conn, String expectedTableLower) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(conn.getCatalog(), conn.getSchema(), null, new String[]{"TABLE"})) {
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                if (name != null && expectedTableLower.equalsIgnoreCase(name)) {
                    return true;
                }
            }
        }
        return false;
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
