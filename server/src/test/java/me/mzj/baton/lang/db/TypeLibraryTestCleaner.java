package me.mzj.baton.lang.db;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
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
