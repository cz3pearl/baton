package me.mzj.baton.lang.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 仅用于测试（如 {@code @Tag("mysql")} 临时检查库及约束反向测试）：
 * 按 {@code docs/design/db-schema.md} 二、2 第 9 条的外键安全删除顺序清空全部 {@code type_*} 表。
 */
public final class TypeLibraryTestCleaner {

    private TypeLibraryTestCleaner() {
    }

    public static void clearAllTypeTables(Connection conn) throws SQLException {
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
}
