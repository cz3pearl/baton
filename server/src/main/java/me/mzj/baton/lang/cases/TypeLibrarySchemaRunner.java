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
 * 读取并执行类路径中的 {@code /db/migration/V1__baseline_schema.sql}、
 * {@code /db/migration/V5__type_library_schema.sql}、
 * {@code /db/migration/V7__run_ident_and_execution_schema.sql}、
 * {@code /db/migration/V8__run_plan_schema.sql}、
 * {@code /db/migration/V9__run_material_doc_schema.sql}、
 * {@code /db/migration/V10__run_instance_schema.sql}、
 * {@code /db/migration/V11__run_problem_schema.sql}、
 * {@code /db/migration/V12__ai_call_framework_schema.sql}、
 * {@code /db/migration/V13__run_unassigned_schema.sql} 与
 * {@code /db/migration/V14__run_annotation_schema.sql} 建表脚本（供 H2 内存沙盒与测试建表共用）。
 */
public final class TypeLibrarySchemaRunner {

    public static final String V14_MIGRATION_PATH = "/db/migration/V14__run_annotation_schema.sql";

    private static final String V1_RESOURCE = "/db/migration/V1__baseline_schema.sql";
    private static final String V5_RESOURCE = "/db/migration/V5__type_library_schema.sql";
    private static final String V7_RESOURCE = "/db/migration/V7__run_ident_and_execution_schema.sql";
    private static final String V8_RESOURCE = "/db/migration/V8__run_plan_schema.sql";
    private static final String V9_RESOURCE = "/db/migration/V9__run_material_doc_schema.sql";
    private static final String V10_RESOURCE = "/db/migration/V10__run_instance_schema.sql";
    private static final String V11_RESOURCE = "/db/migration/V11__run_problem_schema.sql";
    private static final String V12_RESOURCE = "/db/migration/V12__ai_call_framework_schema.sql";
    private static final String V13_RESOURCE = "/db/migration/V13__run_unassigned_schema.sql";
    private static final List<String> V1_STATEMENTS = loadStatements(V1_RESOURCE);
    private static final List<String> V5_STATEMENTS = loadStatements(V5_RESOURCE);
    private static final List<String> V7_STATEMENTS = loadStatements(V7_RESOURCE);
    private static final List<String> V8_STATEMENTS = loadStatements(V8_RESOURCE);
    private static final List<String> V9_STATEMENTS = loadStatements(V9_RESOURCE);
    private static final List<String> V10_STATEMENTS = loadStatements(V10_RESOURCE);
    private static final List<String> V11_STATEMENTS = loadStatements(V11_RESOURCE);
    private static final List<String> V12_STATEMENTS = loadStatements(V12_RESOURCE);
    private static final List<String> V13_STATEMENTS = loadStatements(V13_RESOURCE);
    private static final List<String> V14_STATEMENTS = loadStatements(V14_MIGRATION_PATH);

    private TypeLibrarySchemaRunner() {
    }

    public static void executeV1Schema(Connection conn) throws SQLException {
        executeStatements(conn, V1_STATEMENTS);
    }

    public static void executeV5Schema(Connection conn) throws SQLException {
        executeStatements(conn, V5_STATEMENTS);
    }

    public static void executeV7Schema(Connection conn) throws SQLException {
        executeStatements(conn, V7_STATEMENTS);
    }

    public static void executeV8Schema(Connection conn) throws SQLException {
        executeStatements(conn, V8_STATEMENTS);
    }

    public static void executeV9Schema(Connection conn) throws SQLException {
        executeStatements(conn, V9_STATEMENTS);
    }

    public static void executeV10Schema(Connection conn) throws SQLException {
        executeStatements(conn, V10_STATEMENTS);
    }

    public static void executeV11Schema(Connection conn) throws SQLException {
        executeStatements(conn, V11_STATEMENTS);
    }

    public static void executeV12Schema(Connection conn) throws SQLException {
        executeStatements(conn, V12_STATEMENTS);
    }

    public static void executeV13Schema(Connection conn) throws SQLException {
        executeStatements(conn, V13_STATEMENTS);
    }

    public static void executeV14Schema(Connection conn) throws SQLException {
        executeStatements(conn, V14_STATEMENTS);
    }

    public static void executeV5AndV7Schema(Connection conn) throws SQLException {
        executeV5Schema(conn);
        executeV7Schema(conn);
    }

    public static void executeV5V7AndV8Schema(Connection conn) throws SQLException {
        executeV5Schema(conn);
        executeV7Schema(conn);
        executeV8Schema(conn);
    }

    public static void executeV5V7V8AndV9Schema(Connection conn) throws SQLException {
        executeV5Schema(conn);
        executeV7Schema(conn);
        executeV8Schema(conn);
        executeV9Schema(conn);
    }

    public static void executeV5V7V8V9AndV10Schema(Connection conn) throws SQLException {
        executeV5Schema(conn);
        executeV7Schema(conn);
        executeV8Schema(conn);
        executeV9Schema(conn);
        executeV10Schema(conn);
    }

    public static void executeV5V7V8V9V10AndV11Schema(Connection conn) throws SQLException {
        executeV5Schema(conn);
        executeV7Schema(conn);
        executeV8Schema(conn);
        executeV9Schema(conn);
        executeV10Schema(conn);
        executeV11Schema(conn);
    }

    public static void executeV1V5V7V8V9V10V11AndV12Schema(Connection conn) throws SQLException {
        executeV1Schema(conn);
        executeV5Schema(conn);
        executeV7Schema(conn);
        executeV8Schema(conn);
        executeV9Schema(conn);
        executeV10Schema(conn);
        executeV11Schema(conn);
        executeV12Schema(conn);
    }

    public static void executeV1V5V7V8V9V10V11V12AndV13Schema(Connection conn) throws SQLException {
        executeV1V5V7V8V9V10V11AndV12Schema(conn);
        executeV13Schema(conn);
    }

    public static void executeV1V5V7V8V9V10V11V12V13AndV14Schema(Connection conn) throws SQLException {
        executeV1V5V7V8V9V10V11V12AndV13Schema(conn);
        executeV14Schema(conn);
    }

    private static void executeStatements(Connection conn, List<String> statements) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            for (String sql : statements) {
                stmt.execute(sql);
            }
        }
    }

    private static List<String> loadStatements(String resourcePath) {
        InputStream in = TypeLibrarySchemaRunner.class.getResourceAsStream(resourcePath);
        if (in == null) {
            throw new IllegalStateException("类路径中找不到建表迁移脚本: " + resourcePath);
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
            throw new IllegalStateException("读取建表迁移脚本失败: " + resourcePath, ex);
        }
        if (statements.isEmpty()) {
            throw new IllegalStateException("建表迁移脚本中未解析出任何 SQL 语句: " + resourcePath);
        }
        return List.copyOf(statements);
    }
}
