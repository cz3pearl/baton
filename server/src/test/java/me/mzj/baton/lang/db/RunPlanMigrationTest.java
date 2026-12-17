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
 * 计划第 3.3 步 {@code V8__run_plan_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态核对：{@code V8} 磁盘文件与类路径资源逐字节一致；剥除 {@code --} 注释后与
 *       {@code docs/tests/README.md} 三、7（一）第 2 条逐字一致；仅新建 {@code run_plan} 表，
 *       无 {@code DROP}/{@code ALTER}/{@code INSERT}/{@code DELETE}/{@code TRUNCATE}、无 {@code ON DELETE}/{@code ON UPDATE} 级联动作、
 *       无 {@code updated_at} 列，且注释不写死带版本号的规范或计划文件名；</li>
 *   <li>运行态核对：Spring Boot + Flyway 自动执行版本 {@code 8} 成功，{@code run_plan}、{@code run_execution}、
 *       {@code run_ident} 初始行数为 {@code 0}，既有 10 张 {@code type_*} 表与 7 张基线旧表完好无损。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class RunPlanMigrationTest {

    private static final String V8_REL =
            "server/src/main/resources/db/migration/V8__run_plan_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void v8MigrationDdlMatchesReadmeContractAndContainsOnlySafeImmutableCreateTableStatement() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        String v8Raw = Files.readString(repoRoot.resolve(V8_REL), StandardCharsets.UTF_8);
        byte[] v8ClasspathBytes = readClasspathResource("/db/migration/V8__run_plan_schema.sql");
        assertThat(v8Raw.getBytes(StandardCharsets.UTF_8)).isEqualTo(v8ClasspathBytes);

        // 注释不得写死带版本号的规范或计划文件名
        assertThat(v8Raw)
                .doesNotContain("meta-logic-v")
                .doesNotContain("implementation-plan-v");

        String v8Stripped = stripLineComments(v8Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme33Sql = extractReadmeStep33SqlBlock(readmeRaw).trim();
        assertThat(v8Stripped)
                .as("V8 建表 DDL 必须与 docs/tests/README.md 三、7（一）第 2 条逐字一致")
                .isEqualTo(readme33Sql);

        Pattern createPattern = Pattern.compile("(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher matcher = createPattern.matcher(v8Stripped);
        List<String> createdTables = new ArrayList<>();
        while (matcher.find()) {
            createdTables.add(matcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly("run_plan");

        String upperNoStrings = v8Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings)
                .doesNotContain("DROP ")
                .doesNotContain("ALTER ")
                .doesNotContain("INSERT ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ")
                .doesNotContain("ON DELETE")
                .doesNotContain("ON UPDATE")
                .doesNotContain("UPDATED_AT");
        assertThat(upperNoStrings)
                .contains("UK_RUN_PLAN_EXECUTION")
                .contains("FK_RUN_PLAN_EXECUTION")
                .contains("CHK_RUN_PLAN_FORMAT")
                .contains("PLAN_JSON LONGTEXT NOT NULL");
    }

    @Test
    void flywayAppliesV8CleanlyAndPreservesAllExistingRunTypeAndLegacyTables() {
        Integer v8Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '8' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v8Success).isEqualTo(1);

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
        try (InputStream in = RunPlanMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep33SqlBlock(String readme) {
        String anchor = "2. **步骤 `3.3` 建表：`run_plan`";
        int anchorPos = readme.indexOf(anchor);
        assertThat(anchorPos).as("README 应包含步骤 3.3 建表小节").isGreaterThanOrEqualTo(0);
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
