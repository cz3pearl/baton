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
 * 读取并执行类路径中的 {@code /db/migration/V5__type_library_schema.sql} 建表脚本（供 H2 内存沙盒与测试建表共用）。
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
