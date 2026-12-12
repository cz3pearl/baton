package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 计划第 2.1 步集成测试（H2 {@code MODE=MySQL}）：
 * <ul>
 *   <li>{@code V5__type_library_schema.sql} 与 {@code docs/design/db/type-library.sql} 逐字节相同；</li>
 *   <li>{@code V6__type_library_builtin_seed.sql} 与 {@link BuiltinSeedSqlGenerator} 重新生成结果逐字节相同；</li>
 *   <li>两个新迁移只建/写 {@code type_*} 表，原有旧表完好无损；</li>
 *   <li>种子之后无 {@code id} 自增插入不冲突（含向前/自引用字段的两阶段落表），{@code chk_type_field_quantity} 等 CHECK 约束真正生效。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class TypeLibraryMigrationTest {

    private static final String V5_REL = "server/src/main/resources/db/migration/V5__type_library_schema.sql";
    private static final String V6_REL = "server/src/main/resources/db/migration/V6__type_library_builtin_seed.sql";
    private static final String DOC_DDL_REL = "docs/design/db/type-library.sql";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Test
    void v5SchemaMigrationIsByteForByteIdenticalToDesignSql() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        byte[] docBytes = Files.readAllBytes(repoRoot.resolve(DOC_DDL_REL));
        byte[] v5FileBytes = Files.readAllBytes(repoRoot.resolve(V5_REL));
        byte[] v5ClasspathBytes = readClasspathResource("/db/migration/V5__type_library_schema.sql");

        assertThat(v5FileBytes)
                .as("V5__type_library_schema.sql 必须与 docs/design/db/type-library.sql 逐字节相同")
                .isEqualTo(docBytes);
        assertThat(v5ClasspathBytes).isEqualTo(docBytes);
    }

    @Test
    void v6SeedMigrationIsByteForByteIdenticalToFreshGeneratorOutput() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        byte[] builtinJsonBytes = Files.readAllBytes(repoRoot.resolve(BuiltinSeedSqlGenerator.DEFAULT_BUILTIN_REL));
        byte[] regeneratedBytes = BuiltinSeedSqlGenerator.generateSql(builtinJsonBytes)
                .getBytes(StandardCharsets.UTF_8);
        byte[] v6FileBytes = Files.readAllBytes(repoRoot.resolve(V6_REL));
        byte[] v6ClasspathBytes = readClasspathResource("/db/migration/V6__type_library_builtin_seed.sql");

        assertThat(v6FileBytes)
                .as("V6__type_library_builtin_seed.sql 必须与 BuiltinSeedSqlGenerator 从 builtin.json 重新生成的结果逐字节相同")
                .isEqualTo(regeneratedBytes);
        assertThat(v6ClasspathBytes).isEqualTo(regeneratedBytes);
    }

    @Test
    void migrationsOnlyTouchTypeTablesAndPreserveAllLegacyTablesAndSeedCounts() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        String v5Sql = stripLineComments(Files.readString(repoRoot.resolve(V5_REL), StandardCharsets.UTF_8));
        String v6Sql = stripLineComments(Files.readString(repoRoot.resolve(V6_REL), StandardCharsets.UTF_8));

        // 1. 静态检查 V5：仅含 CREATE TABLE type_*，不含 DROP / ALTER / INSERT / UPDATE / DELETE
        Pattern createPattern = Pattern.compile("(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher v5CreateMatcher = createPattern.matcher(v5Sql);
        int createdTables = 0;
        while (v5CreateMatcher.find()) {
            createdTables++;
            String tableName = v5CreateMatcher.group(1).toLowerCase(Locale.ROOT);
            assertThat(tableName).startsWith("type_");
        }
        assertThat(createdTables).isEqualTo(10);
        assertThat(v5Sql.toUpperCase(Locale.ROOT))
                .doesNotContain("DROP TABLE")
                .doesNotContain("ALTER TABLE")
                .doesNotContain("INSERT INTO")
                .doesNotContain("DELETE FROM");

        // 2. 静态检查 V6：仅向 type_* 表 INSERT，不含硬编码 id 列，不触碰任何旧表
        Pattern insertPattern = Pattern.compile("(?i)\\bINSERT\\s+INTO\\s+([a-zA-Z0-9_]+)\\s*\\(([^)]+)\\)");
        Matcher v6InsertMatcher = insertPattern.matcher(v6Sql);
        int insertStatements = 0;
        while (v6InsertMatcher.find()) {
            insertStatements++;
            String tableName = v6InsertMatcher.group(1).toLowerCase(Locale.ROOT);
            String columnList = v6InsertMatcher.group(2);
            assertThat(tableName).startsWith("type_");
            for (String rawCol : columnList.split(",")) {
                assertThat(rawCol.trim().toLowerCase(Locale.ROOT))
                        .as("V6 种子 SQL 不得写死自增主键列 id")
                        .isNotEqualTo("id");
            }
        }
        assertThat(insertStatements).isEqualTo(87);
        assertThat(v6Sql.toUpperCase(Locale.ROOT))
                .doesNotContain("DROP ")
                .doesNotContain("ALTER ")
                .doesNotContain("CONCEPT_")
                .doesNotContain("AI_")
                .doesNotContain("REQUIREMENT");

        // 3. 运行态核对：Flyway V5、V6 已成功执行，type_* 行数精确匹配，7 张旧表完好
        Integer v5Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '5' AND \"success\" = TRUE",
                Integer.class
        );
        Integer v6Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '6' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v5Success).isEqualTo(1);
        assertThat(v6Success).isEqualTo(1);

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

        // 7 张既有旧表正常可查且基线种子未受影响
        assertThat(countRows("ai_provider_config")).isPositive();
        assertThat(countRows("ai_model_instance")).isPositive();
        assertThat(countRows("requirement")).isPositive();
        assertThat(countRows("ai_call_log")).isZero();
        assertThat(countRows("concept_definition")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_version")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_element")).isGreaterThanOrEqualTo(9);
    }

    @Test
    void postSeedAutoIncrementInsertsAndDeferredRefUpdatesSucceedAndCheckConstraintRejectsInvalidRow() {
        // 1. 种子之后不写 id 执行自定义设计包自增插入（包含向前引用与自引用字段的两阶段写入），验证不报主键冲突且满足全部约束
        String designJson = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": {
                    "name": "H2自增与约束验证"
                  },
                  "types": [
                    {
                      "identifier": "def/check21/sample",
                      "name": "验证类型",
                      "sentence": "{forward_ref}{self_ref}{items}。",
                      "fields": [
                        {
                          "identifier": "forward_ref",
                          "name": "向前引用项",
                          "quantity": "必填",
                          "ref_target": "items"
                        },
                        {
                          "identifier": "self_ref",
                          "name": "自引用项",
                          "quantity": "可选",
                          "ref_target": "self_ref"
                        },
                        {
                          "identifier": "items",
                          "name": "条目列表",
                          "quantity": "列表",
                          "list_spec": {
                            "min_items": 1,
                            "max_items": 5
                          },
                          "type": "def/core/text",
                          "description": "文本列表",
                          "field_checks": [
                            {
                              "scope": "每项",
                              "form": "自然语言",
                              "content": "非空白文字"
                            }
                          ]
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{self_ref} 为空 或 def/core/text 等于 def/core/text"
                        }
                      ]
                    }
                  ]
                }
                """;

        TypePackage pkg = TypePackageReader.read(designJson.getBytes(StandardCharsets.UTF_8));
        MappedRowBatch batch = TypeLibraryRowMapper.mapDesignPackage(pkg, Set.of());
        String sqlScript = BuiltinSeedSqlGenerator.renderBatchToSql(null, batch);

        for (String stmt : sqlScript.split(";\\s*\n")) {
            String trimmed = stripLineComments(stmt).trim();
            if (!trimmed.isEmpty()) {
                jdbcTemplate.execute(trimmed);
            }
        }

        assertThat(countRows("type_design")).isEqualTo(1);
        assertThat(countRows("type_def")).isEqualTo(15);
        assertThat(countRows("type_version")).isEqualTo(15);
        assertThat(countRows("type_field")).isEqualTo(37);
        assertThat(countRows("type_check")).isEqualTo(11);
        assertThat(countRows("type_field_check")).isEqualTo(16);
        assertThat(countRows("type_literal_ref")).isEqualTo(2);

        // 验证向前引用与自引用字段在第二遍 UPDATE 后已准确更新为 value_mode='REF' 且 ref_field_id 指向目标字段
        List<Map<String, Object>> refRows = jdbcTemplate.queryForList("""
                SELECT f.identifier AS src, f.value_mode AS mode, tf.identifier AS dst
                FROM type_field f
                JOIN type_field tf ON tf.id = f.ref_field_id
                JOIN type_version v ON v.id = f.version_id
                JOIN type_def d ON d.id = v.type_id
                WHERE d.full_name = 'def/check21/sample'
                ORDER BY f.seq
                """);
        assertThat(refRows).hasSize(2);
        assertThat(refRows.get(0).get("src")).isEqualTo("forward_ref");
        assertThat(refRows.get(0).get("mode")).isEqualTo("REF");
        assertThat(refRows.get(0).get("dst")).isEqualTo("items");
        assertThat(refRows.get(1).get("src")).isEqualTo("self_ref");
        assertThat(refRows.get(1).get("mode")).isEqualTo("REF");
        assertThat(refRows.get(1).get("dst")).isEqualTo("self_ref");

        // 2. CHECK 约束生效验证：插入违反 chk_type_field_quantity 的行（LIST 但 min_items 为 NULL），必须被拒绝
        Long draftVersionId = jdbcTemplate.queryForObject("""
                SELECT v.id FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE d.full_name = 'def/check21/sample' AND v.status = 'DRAFT'
                """, Long.class);
        Long textVersionId = jdbcTemplate.queryForObject("""
                SELECT v.id FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE d.full_name = 'def/core/text' AND v.status = 'BUILTIN'
                """, Long.class);

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO type_field (
                    version_id, seq, identifier, name, quantity, min_items, max_items,
                    value_mode, type_ref_kind, type_version_ref_id, description
                ) VALUES (?, 99, 'bad_list', '违规列表', 'LIST', NULL, NULL, 'TYPE', 'VERSION', ?, '缺少min_items')
                """, draftVersionId, textVersionId))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void v6SeedReadBackViaJdbcTypeCatalogIsByteForByteIdenticalToBuiltinJson() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        byte[] expectedBytes = Files.readAllBytes(repoRoot.resolve(BuiltinSeedSqlGenerator.DEFAULT_BUILTIN_REL));

        JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
        TypePackage restored = catalog.readBuiltinPackage();
        byte[] actualBytes = TypePackageWriter.write(restored).getBytes(StandardCharsets.UTF_8);

        assertThat(actualBytes)
                .as("从 Flyway V5+V6 迁移后的数据库经 JdbcTypeCatalog 读出写出的内置包，必须与 builtin.json 逐字节相同")
                .isEqualTo(expectedBytes);
    }

    @Test
    void mainApplicationPropertiesFixesMySqlDriverAndDefaultMysqlJdbcUrl() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        Path mainPropsPath = repoRoot.resolve("server/src/main/resources/application.properties");
        Properties props = new Properties();
        try (Reader reader = Files.newBufferedReader(mainPropsPath, StandardCharsets.UTF_8)) {
            props.load(reader);
        }

        assertThat(props.getProperty("spring.datasource.driver-class-name"))
                .isEqualTo("com.mysql.cj.jdbc.Driver");

        String rawUrlProp = props.getProperty("spring.datasource.url");
        assertThat(rawUrlProp).isNotNull();
        // 形如 ${BATON_DB_URL:jdbc:mysql://...} 或直接 jdbc:mysql://...
        String defaultUrl = rawUrlProp.startsWith("${") && rawUrlProp.contains(":")
                ? rawUrlProp.substring(rawUrlProp.indexOf(':') + 1, rawUrlProp.length() - 1)
                : rawUrlProp;
        assertThat(defaultUrl).startsWith("jdbc:mysql:");
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private static byte[] readClasspathResource(String path) throws Exception {
        try (InputStream in = TypeLibraryMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String stripLineComments(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("--")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
