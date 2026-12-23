package me.mzj.baton.lang.db;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 计划第 4.1 步 {@code V9__run_material_doc_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态核对：{@code V9} 磁盘文件与类路径资源逐字节一致；注释不写死任何带版本号的规范或计划文件名；
 *       剥除 {@code --} 注释后与 {@code docs/tests/README.md} 第三节第 8 小节（二）第 1 条 SQL 代码块逐字一致；
 *       仅含唯一一条 {@code CREATE TABLE run_material_doc}，剥离单引号字面量后不含
 *       {@code DROP }、{@code ALTER }、{@code INSERT }、{@code UPDATE }、{@code DELETE }、{@code TRUNCATE }、
 *       {@code ON DELETE}、{@code ON UPDATE}、{@code UPDATED_AT}；</li>
 *   <li>运行态核对：Spring Boot + Flyway 自动执行版本 {@code 9} 成功（{@code success = TRUE}），
 *       {@code run_material_doc}（精确 8 列，无 {@code updated_at}）、{@code run_plan}、{@code run_execution}、
 *       {@code run_ident} 初始行数为 {@code 0}，既有 10 张 {@code type_*} 表种子行数与 7 张基线/旧概念表数据完好无损。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class RunMaterialDocMigrationTest {

    private static final String V9_REL =
            "server/src/main/resources/db/migration/V9__run_material_doc_schema.sql";
    private static final String V9_CLASSPATH =
            "/db/migration/V9__run_material_doc_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Test
    void v9MigrationDdlMatchesReadmeContractAndContainsOnlySafeImmutableCreateTableStatement() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        Path v9DiskPath = repoRoot.resolve(V9_REL);
        byte[] v9DiskBytes = Files.readAllBytes(v9DiskPath);
        byte[] v9ClasspathBytes = readClasspathResource(V9_CLASSPATH);
        assertThat(v9DiskBytes).isEqualTo(v9ClasspathBytes);

        String v9Raw = new String(v9DiskBytes, StandardCharsets.UTF_8);

        // 原文不得写死任何带版本号的规范或计划文件名
        assertThat(v9Raw.toLowerCase(Locale.ROOT))
                .doesNotContain("meta-logic-v")
                .doesNotContain("implementation-plan-v");

        String v9Stripped = stripLineComments(v9Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme41Sql = extractReadmeStep41SqlBlock(readmeRaw).trim();
        assertThat(v9Stripped)
                .as("V9 建表 DDL 必须与 docs/tests/README.md 第三节第 8 小节（二）第 1 条 SQL 代码块逐字一致")
                .isEqualTo(readme41Sql);

        Pattern createPattern = Pattern.compile("(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher matcher = createPattern.matcher(v9Stripped);
        List<String> createdTables = new ArrayList<>();
        while (matcher.find()) {
            createdTables.add(matcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly("run_material_doc");

        String upperNoStrings = v9Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings)
                .doesNotContain("DROP ")
                .doesNotContain("ALTER ")
                .doesNotContain("INSERT ")
                .doesNotContain("UPDATE ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ")
                .doesNotContain("ON DELETE")
                .doesNotContain("ON UPDATE")
                .doesNotContain("UPDATED_AT");
        assertThat(upperNoStrings)
                .contains("UK_RUN_MATERIAL_DOC_NO")
                .contains("UK_RUN_MATERIAL_DOC_REPLACES")
                .contains("FK_RUN_MATERIAL_DOC_EXECUTION")
                .contains("FK_RUN_MATERIAL_DOC_REPLACES")
                .contains("CHK_RUN_MATERIAL_DOC_NO")
                .contains("CHK_RUN_MATERIAL_DOC_CHAR_COUNT")
                .contains("CHK_RUN_MATERIAL_DOC_SOURCE")
                .contains("CONTENT LONGTEXT NOT NULL");
    }

    @Test
    void flywayAppliesV9CleanlyAndPreservesAllExistingRunTypeAndLegacyTables() throws Exception {
        Integer v9Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '9' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v9Success).isEqualTo(1);

        assertThat(readTableColumnNamesLower("run_material_doc")).containsExactly(
                "id",
                "execution_id",
                "doc_no",
                "source_kind",
                "content",
                "char_count",
                "replaces_doc_id",
                "created_at"
        );

        assertThat(countRows("run_material_doc")).isZero();
        assertThat(countRows("run_plan")).isZero();
        assertThat(countRows("run_execution")).isZero();
        assertThat(countRows("run_ident")).isZero();

        // 10 张 type_* 表种子行数完好无损
        assertThat(countRows("type_design")).isZero();
        assertThat(countRows("type_def")).isEqualTo(14);
        assertThat(countRows("type_version")).isEqualTo(14);
        assertThat(countRows("type_version_cause")).isZero();
        assertThat(countRows("type_param")).isZero();
        assertThat(countRows("type_field")).isEqualTo(34);
        assertThat(countRows("type_field_arg")).isZero();
        assertThat(countRows("type_check")).isEqualTo(10);
        assertThat(countRows("type_field_check")).isEqualTo(15);
        assertThat(countRows("type_literal_ref")).isZero();

        // 7 张基线/旧概念表数据完好无损
        assertThat(countRows("ai_provider_config")).isPositive();
        assertThat(countRows("ai_model_instance")).isPositive();
        assertThat(countRows("requirement")).isPositive();
        assertThat(countRows("ai_call_log")).isZero();
        assertThat(countRows("concept_definition")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_version")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_element")).isGreaterThanOrEqualTo(9);
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private List<String> readTableColumnNamesLower(String tableName) throws Exception {
        List<String> columns = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), null, null)) {
                while (rs.next()) {
                    String tbl = rs.getString("TABLE_NAME");
                    if (tbl != null && tbl.equalsIgnoreCase(tableName)) {
                        String col = rs.getString("COLUMN_NAME");
                        if (col != null) {
                            columns.add(col.toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }
        return columns;
    }

    private static byte[] readClasspathResource(String path) throws Exception {
        try (InputStream in = RunMaterialDocMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep41SqlBlock(String readme) {
        String sectionAnchor = "### 8. 运行底座（计划 4.1–4.6）";
        int sectionPos = readme.indexOf(sectionAnchor);
        assertThat(sectionPos).as("README 应包含第三节第 8 小节").isGreaterThanOrEqualTo(0);

        String subSectionAnchor = "#### （二）阶段 4 运行表精确 DDL";
        int subSectionPos = readme.indexOf(subSectionAnchor, sectionPos);
        assertThat(subSectionPos).as("README 应包含三、8（二）小节").isGreaterThan(sectionPos);

        String stepAnchor = "1. **步骤 `4.1` 建表：`run_material_doc`";
        int anchorPos = readme.indexOf(stepAnchor, subSectionPos);
        assertThat(anchorPos).as("README 应包含三、8（二）第 1 条步骤 4.1 建表小节").isGreaterThan(subSectionPos);

        String fenceStart = "```sql\n";
        int start = readme.indexOf(fenceStart, anchorPos);
        assertThat(start).isGreaterThan(anchorPos);
        start += fenceStart.length();
        int end = readme.indexOf("\n```", start);
        assertThat(end).isGreaterThan(start);
        return readme.substring(start, end);
    }

    private static String stripLineComments(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\n")) {
            if (!line.trim().startsWith("--")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
