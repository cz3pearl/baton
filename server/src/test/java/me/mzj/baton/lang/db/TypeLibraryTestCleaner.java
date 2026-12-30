package me.mzj.baton.lang.db;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 仅用于测试（如 {@code @Tag("mysql")} 临时检查库及约束反向测试）：
 * 先按外键安全顺序清空已存在的 {@code run_*} 表，再按 {@code docs/design/db-schema.md} 二、2 第 9 条清空全部 {@code type_*} 表。
 */
public final class TypeLibraryTestCleaner {

    private TypeLibraryTestCleaner() {
    }

    public static void clearRunTablesIfPresent(Connection conn) throws SQLException {
        Set<String> tables = queryExistingTableNamesLower(conn);
        try (Statement stmt = conn.createStatement()) {
            if (tables.contains("ai_call_log")) {
                stmt.executeUpdate("DELETE FROM ai_call_log");
            }
            if (tables.contains("ai_cache")) {
                stmt.executeUpdate("DELETE FROM ai_cache");
            }
            if (tables.contains("run_annotation_evidence")) {
                stmt.executeUpdate("DELETE FROM run_annotation_evidence");
            }
            if (tables.contains("run_annotation")) {
                stmt.executeUpdate("DELETE FROM run_annotation");
            }
            if (tables.contains("run_unassigned")) {
                stmt.executeUpdate("DELETE FROM run_unassigned");
            }
            if (tables.contains("run_value_source")) {
                stmt.executeUpdate("DELETE FROM run_value_source");
            }
            if (tables.contains("run_field_value")) {
                stmt.executeUpdate("DELETE FROM run_field_value");
            }
            if (tables.contains("run_field_state")) {
                stmt.executeUpdate("DELETE FROM run_field_state");
            }
            if (tables.contains("run_problem_step")) {
                stmt.executeUpdate("DELETE FROM run_problem_step");
            }
            if (tables.contains("run_problem_material")) {
                stmt.executeUpdate("DELETE FROM run_problem_material");
            }
            if (tables.contains("run_problem")) {
                stmt.executeUpdate("UPDATE run_problem SET cause_problem_id = NULL "
                        + "WHERE cause_problem_id IS NOT NULL");
                stmt.executeUpdate("DELETE FROM run_problem");
            }
            if (tables.contains("run_instance_material")) {
                stmt.executeUpdate("DELETE FROM run_instance_material");
            }
            if (tables.contains("run_instance")) {
                clearRunInstanceRows(conn, stmt);
            }
            if (tables.contains("run_material_doc")) {
                stmt.executeUpdate("UPDATE run_material_doc SET replaces_doc_id = NULL "
                        + "WHERE replaces_doc_id IS NOT NULL");
                stmt.executeUpdate("DELETE FROM run_material_doc");
            }
            if (tables.contains("run_plan")) {
                stmt.executeUpdate("DELETE FROM run_plan");
            }
            if (tables.contains("run_execution")) {
                stmt.executeUpdate("UPDATE run_execution SET upstream_execution_id = NULL, superseded_by_id = NULL "
                        + "WHERE upstream_execution_id IS NOT NULL OR superseded_by_id IS NOT NULL");
                stmt.executeUpdate("DELETE FROM run_execution");
            }
            if (tables.contains("run_ident")) {
                stmt.executeUpdate("DELETE FROM run_ident");
            }
        }
    }

    private static void clearRunInstanceRows(Connection conn, Statement stmt) throws SQLException {
        // 第一步：解除 fk_run_instance_voided_by 自引用外键（voided = 1 时 voided_by_instance_id 允许为 NULL）
        stmt.executeUpdate("UPDATE run_instance SET voided_by_instance_id = NULL WHERE voided_by_instance_id IS NOT NULL");

        // 第二步：将剩余行的 (id, parent_instance_id, node_kind) 读入 Java 内存，按入度为 0 的叶子到根分层逐批按主键删除
        Map<Long, Long> parentById = new LinkedHashMap<>();
        Map<Long, String> nodeKindById = new LinkedHashMap<>();
        try (ResultSet rs = stmt.executeQuery("SELECT id, parent_instance_id, node_kind FROM run_instance")) {
            while (rs.next()) {
                long id = rs.getLong(1);
                long rawParent = rs.getLong(2);
                Long parentId = rs.wasNull() ? null : rawParent;
                String nodeKind = rs.getString(3);
                parentById.put(id, parentId);
                nodeKindById.put(id, nodeKind);
            }
        }

        if (!parentById.isEmpty()) {
            try (PreparedStatement deletePs = conn.prepareStatement("DELETE FROM run_instance WHERE id = ?");
                 PreparedStatement breakCyclePs = conn.prepareStatement(
                         "UPDATE run_instance SET parent_instance_id = NULL, parent_field_ident = NULL, item_seq = NULL WHERE id = ?")) {
                while (!parentById.isEmpty()) {
                    Set<Long> referencedParents = new HashSet<>();
                    for (Long parentId : parentById.values()) {
                        if (parentId != null && parentById.containsKey(parentId)) {
                            referencedParents.add(parentId);
                        }
                    }
                    List<Long> leafIds = new ArrayList<>();
                    for (Long id : parentById.keySet()) {
                        if (!referencedParents.contains(id)) {
                            leafIds.add(id);
                        }
                    }
                    if (!leafIds.isEmpty()) {
                        for (Long leafId : leafIds) {
                            deletePs.setLong(1, leafId);
                            deletePs.executeUpdate();
                            parentById.remove(leafId);
                            nodeKindById.remove(leafId);
                        }
                    } else {
                        Long cycleCompositeId = null;
                        for (Map.Entry<Long, String> entry : nodeKindById.entrySet()) {
                            if ("COMPOSITE".equals(entry.getValue())) {
                                cycleCompositeId = entry.getKey();
                                break;
                            }
                        }
                        if (cycleCompositeId == null) {
                            throw new IllegalStateException(
                                    "run_instance 存在非 COMPOSITE 父链环，无法在不违反检查约束的前提下断环: " + parentById
                            );
                        }
                        breakCyclePs.setLong(1, cycleCompositeId);
                        breakCyclePs.executeUpdate();
                        parentById.put(cycleCompositeId, null);
                    }
                }
            }
        }

        // 第三步：兜底确认清空
        stmt.executeUpdate("DELETE FROM run_instance");
    }

    public static void clearAllTypeTables(Connection conn) throws SQLException {
        clearRunTablesIfPresent(conn);
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM type_literal_ref");
            stmt.executeUpdate("DELETE FROM type_field_arg");
            stmt.executeUpdate("DELETE FROM type_field_check");
            stmt.executeUpdate("DELETE FROM type_check");
            stmt.executeUpdate("DELETE FROM type_version_cause");
            // 先将同版本自指/后置引用字段外键置空，再整表删除 type_field（兼容所有数据库外键检查时机）
            stmt.executeUpdate("UPDATE type_field SET value_mode = 'TYPE', type_ref_kind = 'DYNAMIC', "
                    + "type_path = '_', ref_field_id = NULL, ref_param_id = NULL WHERE value_mode = 'REF'");
            stmt.executeUpdate("DELETE FROM type_field");
            stmt.executeUpdate("DELETE FROM type_param");
            stmt.executeUpdate("DELETE FROM type_version");
            stmt.executeUpdate("DELETE FROM type_design");
            stmt.executeUpdate("DELETE FROM type_def");
        }
    }

    /**
     * 按外键逆序（{@code ai_call_log} → {@code ai_cache} → {@code ai_model_instance} → {@code ai_provider_config}）
     * 清空已存在的四张 AI 表。仅用于独立临时检查库或内存沙盒测试；{@link #clearRunTablesIfPresent(Connection)}
     * 与 {@link #clearAllTypeTables(Connection)} 不调用本方法，以保护 {@code @SpringBootTest} 共享库中的 {@code V2} 模型种子。
     */
    public static void clearAiModelTablesIfPresent(Connection conn) throws SQLException {
        Set<String> tables = queryExistingTableNamesLower(conn);
        try (Statement stmt = conn.createStatement()) {
            if (tables.contains("ai_call_log")) {
                stmt.executeUpdate("DELETE FROM ai_call_log");
            }
            if (tables.contains("ai_cache")) {
                stmt.executeUpdate("DELETE FROM ai_cache");
            }
            if (tables.contains("ai_model_instance")) {
                stmt.executeUpdate("DELETE FROM ai_model_instance");
            }
            if (tables.contains("ai_provider_config")) {
                stmt.executeUpdate("DELETE FROM ai_provider_config");
            }
        }
    }

    private static Set<String> queryExistingTableNamesLower(Connection conn) throws SQLException {
        Set<String> out = new HashSet<>();
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = conn.getCatalog();
        String schema = conn.getSchema();
        try (ResultSet rs = meta.getTables(catalog, schema, null, new String[]{"TABLE"})) {
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                if (name != null) {
                    out.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }
}
