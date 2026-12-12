package me.mzj.baton.lang.cases;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 读取并执行类路径中的 {@code /db/migration/V5__type_library_schema.sql} 建表脚本，
 * 以及按外键逆序清空 10 张 {@code type_*} 表（供 H2 临时沙盒与 MySQL 标签测试共用）。
 */
public final class TypeLibrarySchemaRunner {

    private static final String V5_RESOURCE = "/db/migration/V5__type_library_schema.sql";
    private static final List<String> V5_STATEMENTS = loadStatements();

    private TypeLibrarySchemaRunner() {
    }

    public static void executeV5Schema(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            for (String sql : V5_STATEMENTS) {
                stmt.execute(sql);
            }
        }
    }

    /**
     * 按 {@code docs/design/db-schema.md} 二、2 第 9 条的外键安全删除顺序清空全部 {@code type_*} 表。
     */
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

    private static List<String> loadStatements() {
        InputStream in = TypeLibrarySchemaRunner.class.getResourceAsStream(V5_RESOURCE);
        if (in == null) {
            throw new IllegalStateException("类路径中找不到建表迁移脚本: " + V5_RESOURCE);
        }
        StringBuilder current = new StringBuilder();
        List<String> statements = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                current.append(line).append('\n');
                if (trimmed.endsWith(";")) {
                    String sql = current.toString().trim();
                    if (sql.endsWith(";")) {
                        sql = sql.substring(0, sql.length() - 1).trim();
                    }
                    if (!sql.isEmpty()) {
                        statements.add(sql);
                    }
                    current.setLength(0);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取建表迁移脚本失败: " + V5_RESOURCE, ex);
        }
        if (statements.isEmpty()) {
            throw new IllegalStateException("建表迁移脚本中未解析出任何 SQL 语句: " + V5_RESOURCE);
        }
        return List.copyOf(statements);
    }
}
