package me.mzj.baton.lang.db;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 计划第 3.1 步 {@code V7__run_ident_and_execution_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态核对：{@code V7} 建表 DDL 与 {@code docs/tests/README.md} 三、7（一）第 1 条逐字一致；
 *       仅新建 {@code run_ident} 与 {@code run_execution} 两表，无 {@code DROP}/{@code ALTER}/数据修改，
 *       外键均不带 {@code ON DELETE}/{@code ON UPDATE} 级联动作，{@code chk_run_execution_status} 显式包含 {@code outcome IS NOT NULL}；</li>
 *   <li>运行态核对：Spring Boot + Flyway 自动执行版本 {@code 7} 成功，两张新表初始行数为 {@code 0}，
 *       既有 10 张 {@code type_*} 表与 7 张基线旧表完好无损。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class RunExecutionMigrationTest {

    private static final String V7_REL =
            "server/src/main/resources/db/migration/V7__run_ident_and_execution_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void v7MigrationDdlMatchesReadmeContractAndContainsOnlySafeCreateTableStatements() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        String v7Raw = Files.readString(repoRoot.resolve(V7_REL), StandardCharsets.UTF_8);
        byte[] v7ClasspathBytes = readClasspathResource("/db/migration/V7__run_ident_and_execution_schema.sql");
        assertThat(v7Raw.getBytes(StandardCharsets.UTF_8)).isEqualTo(v7ClasspathBytes);

        String v7Stripped = stripLineComments(v7Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme31Sql = extractReadmeStep31SqlBlock(readmeRaw).trim();
        assertThat(v7Stripped)
                .as("V7 建表 DDL 必须与 docs/tests/README.md 三、7（一）第 1 条逐字一致")
                .isEqualTo(readme31Sql);

        Pattern createPattern = Pattern.compile("(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher matcher = createPattern.matcher(v7Stripped);
        List<String> createdTables = new ArrayList<>();
        while (matcher.find()) {
            createdTables.add(matcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly("run_ident", "run_execution");

        // 剥离单引号字符串字面量（如 COMMENT '...'）后核对 SQL 关键字与外键无级联动作
        String upperNoStrings = v7Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings)
                .doesNotContain("DROP ")
                .doesNotContain("ALTER ")
                .doesNotContain("INSERT ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ")
                .doesNotContain("ON DELETE");
        assertThat(upperNoStrings.replace("DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP", ""))
                .as("所有外键均不得带 ON UPDATE 级联动作")
                .doesNotContain("ON UPDATE");

        // 确认 chk_run_execution_status 的两个 ENDED 分支均显式包含 outcome IS NOT NULL 防三值逻辑逃逸
        int firstIdx = upperNoStrings.indexOf("OUTCOME IS NOT NULL");
        assertThat(firstIdx).isGreaterThan(0);
        int secondIdx = upperNoStrings.indexOf("OUTCOME IS NOT NULL", firstIdx + 1);
        assertThat(secondIdx).isGreaterThan(firstIdx);
    }

    @Test
    void flywayAppliesV7CleanlyAndPreservesAllExistingTypeAndLegacyTables() {
        Integer v7Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '7' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v7Success).isEqualTo(1);

        assertThat(countRows("run_ident")).isZero();
        assertThat(countRows("run_execution")).isZero();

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

        // 7 张既有旧表完好无损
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

    private static byte[] readClasspathResource(String path) throws Exception {
        try (InputStream in = RunExecutionMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep31SqlBlock(String readme) {
        String anchor = "1. **步骤 `3.1` 建表：`run_ident`";
        int anchorPos = readme.indexOf(anchor);
        assertThat(anchorPos).as("README 应包含步骤 3.1 建表小节").isGreaterThanOrEqualTo(0);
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
