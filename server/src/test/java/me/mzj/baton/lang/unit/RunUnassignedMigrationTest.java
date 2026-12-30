package me.mzj.baton.lang.unit;

import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.TypeLibrarySchemaRunner;
import me.mzj.baton.lang.db.BuiltinSeedSqlGenerator;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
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
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 计划第 5.8 步 {@code V13__run_unassigned_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态逐字一致性核对：{@code V13} 磁盘文件与类路径资源逐字节一致；原文不写死任何带版本号的规范或计划文件名；
 *       剥除 {@code --} 行注释与空白归一化后与 {@code docs/tests/README.md} 第三节第 9 小节（二）SQL 代码块逐字一致；
 *       仅含唯一一条 {@code CREATE TABLE run_unassigned}，含全部 10 条命名约束且外键无任何级联删除/更新；</li>
 *   <li>Flyway 运行态核对：{@code @SpringBootTest} 下 {@code flyway_schema_history} 中 {@code version = '13'}、
 *       {@code description = 'run unassigned schema'}、{@code success = TRUE} 且失败迁移记录数为 {@code 0}，{@code run_unassigned} 精确 14 列且初始 0 行，
 *       既有全部运行表、10 张 {@code type_*} 表种子与 7 张基线/旧概念表数据完好无损；</li>
 *   <li>H2 沙盒物理约束反向核对与历史方法兼容核对：在 {@link H2SandboxDatabase} 上调用
 *       {@link RunUnassignedConstraintVerification#verifyAll(Connection, String)} 全量通过，并验证
 *       {@link TypeLibrarySchemaRunner#executeV1V5V7V8V9V10V11AndV12Schema(Connection)} 历史方法保持兼容；</li>
 *   <li>清理器三态外键清理实测：同时存在 {@code PENDING}、{@code ELIMINATED}、{@code REPORTED} 三态
 *       {@code run_unassigned} 记录（同时外键引用 {@code run_execution}、{@code run_instance}、{@code run_material_doc}、
 *       {@code run_problem}）时，{@link TypeLibraryTestCleaner#clearRunTablesIfPresent(Connection)} 与
 *       {@link TypeLibraryTestCleaner#clearAllTypeTables(Connection)} 均零外键冲突彻底清空。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class RunUnassignedMigrationTest {

    private static final String V13_REL =
            "server/src/main/resources/db/migration/V13__run_unassigned_schema.sql";
    private static final String V13_CLASSPATH =
            "/db/migration/V13__run_unassigned_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    private static final List<String> EXPECTED_14_COLS = List.of(
            "id",
            "execution_id",
            "instance_id",
            "seq",
            "material_doc_id",
            "start_pos",
            "end_pos",
            "status",
            "eliminated",
            "eliminated_by_instance_id",
            "eliminated_by_field_ident",
            "reported_problem_id",
            "created_at",
            "updated_at"
    );

    private static final List<String> EXPECTED_10_CONSTRAINTS_UPPER = List.of(
            // 2 UNIQUE
            "UK_RUN_UNASSIGNED_INST_SEQ",
            "UK_RUN_UNASSIGNED_PROBLEM",
            // 5 FOREIGN KEY
            "FK_RUN_UNASSIGNED_EXECUTION",
            "FK_RUN_UNASSIGNED_INSTANCE",
            "FK_RUN_UNASSIGNED_DOC",
            "FK_RUN_UNASSIGNED_ELIM_INSTANCE",
            "FK_RUN_UNASSIGNED_PROBLEM",
            // 3 CHECK
            "CHK_RUN_UNASSIGNED_SEQ",
            "CHK_RUN_UNASSIGNED_RANGE",
            "CHK_RUN_UNASSIGNED_STATUS"
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Test
    void v13MigrationDdlMatchesReadmeContractAndContainsOnlyExpectedCreateTableStatement() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        Path v13DiskPath = repoRoot.resolve(V13_REL);
        byte[] v13DiskBytes = Files.readAllBytes(v13DiskPath);
        byte[] v13ClasspathBytes = readClasspathResource(V13_CLASSPATH);
        assertThat(v13DiskBytes).isEqualTo(v13ClasspathBytes);

        String v13Raw = new String(v13DiskBytes, StandardCharsets.UTF_8);

        // 原文（含注释）不得写死任何带版本号的规范或计划文件名
        assertThat(v13Raw.toLowerCase(Locale.ROOT))
                .doesNotContain("meta-logic-v")
                .doesNotContain("implementation-plan-v");

        String v13Stripped = stripLineComments(v13Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme58Sql = extractReadmeStep58SqlBlock(readmeRaw).trim();

        // 剥除 -- 行注释后与空白归一化后均与 README 三、9（二）SQL 块逐字一致
        assertThat(v13Stripped)
                .as("V13 迁移 DDL 剥除 -- 行注释后必须与 docs/tests/README.md 第三节第 9 小节（二）SQL 块逐字一致")
                .isEqualTo(readme58Sql);
        assertThat(normalizeWhitespace(v13Stripped))
                .isEqualTo(normalizeWhitespace(readme58Sql));

        List<String> nonEmptyStatements = new ArrayList<>();
        for (String rawStmt : v13Stripped.split(";")) {
            String trimmed = rawStmt.trim();
            if (!trimmed.isEmpty()) {
                nonEmptyStatements.add(trimmed);
            }
        }
        assertThat(nonEmptyStatements).hasSize(1);

        Pattern createTablePattern = Pattern.compile(
                "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher createTableMatcher = createTablePattern.matcher(v13Stripped);
        List<String> createdTables = new ArrayList<>();
        while (createTableMatcher.find()) {
            createdTables.add(createTableMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly("run_unassigned");

        String upperNoStrings = v13Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings).contains("UPDATED_AT DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP");

        // 除去 updated_at 列定义中的 ON UPDATE CURRENT_TIMESTAMP 后，不含任何外键级联或非建表动作
        String upperWithoutUpdatedAtClause = upperNoStrings.replace("ON UPDATE CURRENT_TIMESTAMP", "");
        assertThat(upperWithoutUpdatedAtClause)
                .doesNotContain("DROP ")
                .doesNotContain("ALTER ")
                .doesNotContain("INSERT ")
                .doesNotContain("UPDATE ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ")
                .doesNotContain("ON DELETE")
                .doesNotContain("ON UPDATE");

        assertThat(EXPECTED_10_CONSTRAINTS_UPPER).hasSize(10);
        for (String constraintName : EXPECTED_10_CONSTRAINTS_UPPER) {
            assertThat(upperNoStrings).contains(constraintName);
        }
    }

    @Test
    void flywayAppliesV13CleanlyAndPreservesAllExistingRunTypeAndLegacyTables() throws Exception {
        Map<String, Object> v13Migration = jdbcTemplate.queryForMap("""
                SELECT "version", "description", "success"
                FROM "flyway_schema_history"
                WHERE "version" = '13'
                """);
        assertThat(v13Migration.get("version")).isEqualTo("13");
        assertThat(v13Migration.get("description")).isEqualTo("run unassigned schema");
        assertThat(v13Migration.get("success")).isEqualTo(Boolean.TRUE);

        Integer failedMigrations = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"success\" = FALSE",
                Integer.class
        );
        assertThat(failedMigrations).isZero();

        assertThat(readTableColumnNamesLower(dataSource, "run_unassigned"))
                .hasSize(14)
                .containsExactlyElementsOf(EXPECTED_14_COLS);

        // run_unassigned 与既有全部运行表初始行数均为 0
        assertThat(countRows("run_unassigned")).isZero();
        assertThat(countRows("ai_cache")).isZero();
        assertThat(countRows("run_problem")).isZero();
        assertThat(countRows("run_problem_material")).isZero();
        assertThat(countRows("run_problem_step")).isZero();
        assertThat(countRows("run_instance")).isZero();
        assertThat(countRows("run_instance_material")).isZero();
        assertThat(countRows("run_field_state")).isZero();
        assertThat(countRows("run_field_value")).isZero();
        assertThat(countRows("run_value_source")).isZero();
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

        // 7 张基线/旧概念表（含 V2 模型种子）数据完好无损
        assertThat(countRows("ai_provider_config")).isGreaterThanOrEqualTo(7);
        assertThat(countRows("ai_model_instance")).isGreaterThanOrEqualTo(12);
        assertThat(countRows("requirement")).isPositive();
        assertThat(countRows("ai_call_log")).isZero();
        assertThat(countRows("concept_definition")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_version")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_element")).isGreaterThanOrEqualTo(9);
    }

    @Test
    void h2SandboxPassesRunUnassignedConstraintVerificationAndHistoricalSchemaRunnersRemainCompatible()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false);
             Connection conn = sandbox.dataSource().getConnection()) {
            String summary = RunUnassignedConstraintVerification.verifyAll(conn, "H2");
            assertThat(summary).contains("H2 V13 run_unassigned 物理约束反向核对全部通过");
        }

        // 验证 TypeLibrarySchemaRunner 原有 executeV1V5V7V8V9V10V11AndV12Schema 历史组合方法完整保留且行为不变
        String v12OnlyDb = "baton_v12_only_" + UUID.randomUUID().toString().replace("-", "");
        String v12OnlyUrl = "jdbc:h2:mem:" + v12OnlyDb + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (Connection v12Conn = DriverManager.getConnection(v12OnlyUrl, "sa", "")) {
            TypeLibrarySchemaRunner.executeV1V5V7V8V9V10V11AndV12Schema(v12Conn);
            Set<String> v12Tables = readExistingTablesLower(v12Conn);
            assertThat(v12Tables).contains("ai_cache", "ai_call_log", "run_problem", "run_instance");
            assertThat(v12Tables).doesNotContain("run_unassigned");

            TypeLibrarySchemaRunner.executeV13Schema(v12Conn);
            assertThat(readExistingTablesLower(v12Conn)).contains("run_unassigned");
            try (Statement stmt = v12Conn.createStatement()) {
                stmt.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void cleanerClearsThreeStateRunUnassignedRowsWithoutForeignKeyConflict() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false);
             Connection conn = sandbox.dataSource().getConnection()) {
            long typeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/recon_clean/node', 'STATIC')");
            long verId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '未归属清理节点', '句。', '9.19',
                        '2026-12-29 08:10:00', 'SELF', 0
                    )
                    """.formatted(typeDefId));

            seedRunFixtureWithThreeStateUnassigned(conn, verId);
            assertThat(countRowsOnConn(conn, "run_unassigned")).isEqualTo(3L);

            // 第一阶段：clearRunTablesIfPresent 零外键冲突清空 run_unassigned 与全部运行表，保留 type_* 表
            TypeLibraryTestCleaner.clearRunTablesIfPresent(conn);

            for (String runTable : List.of(
                    "run_unassigned",
                    "ai_call_log", "ai_cache",
                    "run_value_source", "run_field_value", "run_field_state",
                    "run_problem_step", "run_problem_material", "run_problem",
                    "run_instance_material", "run_instance", "run_material_doc",
                    "run_plan", "run_execution", "run_ident")) {
                assertThat(countRowsOnConn(conn, runTable))
                        .as("clearRunTablesIfPresent 后表 " + runTable + " 应为 0 行")
                        .isZero();
            }
            assertThat(countRowsOnConn(conn, "type_def")).isEqualTo(1L);
            assertThat(countRowsOnConn(conn, "type_version")).isEqualTo(1L);

            // 第二阶段：再次写入 PENDING / ELIMINATED / REPORTED 三态记录，验证 clearAllTypeTables 连同类型表一并清空
            seedRunFixtureWithThreeStateUnassigned(conn, verId);
            assertThat(countRowsOnConn(conn, "run_unassigned")).isEqualTo(3L);

            TypeLibraryTestCleaner.clearAllTypeTables(conn);

            for (String clearedTable : List.of(
                    "run_unassigned",
                    "run_problem", "run_instance", "run_material_doc", "run_execution", "run_ident",
                    "type_version", "type_design", "type_def")) {
                assertThat(countRowsOnConn(conn, clearedTable))
                        .as("clearAllTypeTables 后表 " + clearedTable + " 应为 0 行")
                        .isZero();
            }
        }
    }

    private static void seedRunFixtureWithThreeStateUnassigned(Connection conn, long verId) throws SQLException {
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'INSTANCE')");
        long execId = insertReturningId(conn, """
                INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                VALUES ('r01', 's1', %d, 'RUNNING')
                """.formatted(verId));
        long docId = insertReturningId(conn, """
                INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                VALUES (%d, 1, 'RAW_DATA', '三态未归属清理测试素材原文', 13)
                """.formatted(execId));
        long rootInstId = insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker
                ) VALUES ('r01', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                """.formatted(execId, verId));
        long childInstId = insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident,
                    node_kind, type_kind, type_version_id, status, voided, active_marker
                ) VALUES ('r02', %d, %d, 'sub', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                """.formatted(execId, rootInstId, verId));
        long reportedProbId = insertReturningId(conn, """
                INSERT INTO run_problem (
                    execution_id, problem_no, kind, position_kind, instance_id,
                    found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                    hand_to, outcome, resolved_at
                ) VALUES (
                    %d, 1, 'UNASSIGNED', 'INSTANCE', %d,
                    'VERIFICATION', '还原检查', 'AI_OR_MECHANICAL', '未归属信息', '清理测试未归属上报',
                    'DESIGN', 'HANDED_TO_DESIGN', '2026-12-29 08:12:00'
                )
                """.formatted(execId, childInstId));

        // 1) PENDING
        insertReturningId(conn, """
                INSERT INTO run_unassigned (
                    execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                    status, eliminated
                ) VALUES (%d, %d, 1, %d, 1, 3, 'PENDING', 0)
                """.formatted(execId, childInstId, docId));
        // 2) ELIMINATED（引用 rootInstId）
        insertReturningId(conn, """
                INSERT INTO run_unassigned (
                    execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                    status, eliminated, eliminated_by_instance_id, eliminated_by_field_ident
                ) VALUES (%d, %d, 2, %d, 4, 7, 'ELIMINATED', 1, %d, 'title')
                """.formatted(execId, childInstId, docId, rootInstId));
        // 3) REPORTED（引用 reportedProbId）
        insertReturningId(conn, """
                INSERT INTO run_unassigned (
                    execution_id, instance_id, seq, material_doc_id, start_pos, end_pos,
                    status, eliminated, reported_problem_id
                ) VALUES (%d, %d, 3, %d, 8, 12, 'REPORTED', 0, %d)
                """.formatted(execId, childInstId, docId, reportedProbId));
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private static long countRowsOnConn(Connection conn, String table) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static List<String> readTableColumnNamesLower(DataSource ds, String tableName) throws SQLException {
        record OrdinalColumn(int ordinal, String name) {
        }
        List<OrdinalColumn> cols = new ArrayList<>();
        try (Connection conn = ds.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), null, null)) {
                while (rs.next()) {
                    String tbl = rs.getString("TABLE_NAME");
                    if (tbl != null && tbl.equalsIgnoreCase(tableName)) {
                        String col = rs.getString("COLUMN_NAME");
                        int ordinal = rs.getInt("ORDINAL_POSITION");
                        if (col != null) {
                            cols.add(new OrdinalColumn(ordinal, col.toLowerCase(Locale.ROOT)));
                        }
                    }
                }
            }
        }
        cols.sort(Comparator.comparingInt(OrdinalColumn::ordinal));
        List<String> names = new ArrayList<>(cols.size());
        for (int i = 0; i < cols.size(); i++) {
            assertThat(cols.get(i).ordinal())
                    .as(tableName + " 列 ORDINAL_POSITION 必须从 1 连续递增")
                    .isEqualTo(i + 1);
            names.add(cols.get(i).name());
        }
        return names;
    }

    private static Set<String> readExistingTablesLower(Connection conn) throws SQLException {
        Set<String> out = new HashSet<>();
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(conn.getCatalog(), conn.getSchema(), null, new String[]{"TABLE"})) {
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                if (name != null) {
                    out.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    private static long insertReturningId(Connection conn, String sql) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = stmt.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static byte[] readClasspathResource(String path) throws Exception {
        try (InputStream in = RunUnassignedMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep58SqlBlock(String readme) {
        String sectionAnchor = "### 9. 最小抽取闭环（计划 5.1–5.8）";
        int sectionPos = readme.indexOf(sectionAnchor);
        assertThat(sectionPos).as("README 应包含第三节第 9 小节").isGreaterThanOrEqualTo(0);

        String subSectionAnchor = "#### （二）步骤 `5.8` 新增运行表 `run_unassigned` 精确 DDL 与职责分工";
        int subSectionPos = readme.indexOf(subSectionAnchor, sectionPos);
        assertThat(subSectionPos).as("README 应包含三、9（二）小节").isGreaterThan(sectionPos);

        String stepAnchor = "1. **步骤 `5.8` 建表：`run_unassigned`";
        int anchorPos = readme.indexOf(stepAnchor, subSectionPos);
        assertThat(anchorPos).as("README 应包含三、9（二）第 1 条步骤 5.8 建表小节").isGreaterThan(subSectionPos);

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

    private static String normalizeWhitespace(String sql) {
        return sql.trim().replaceAll("\\s+", " ");
    }
}
