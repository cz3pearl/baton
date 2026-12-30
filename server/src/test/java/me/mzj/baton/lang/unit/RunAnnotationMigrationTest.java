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
 * 计划第 6.2 步 {@code V14__run_annotation_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态逐字一致性核对：{@code V14} 磁盘文件与类路径资源逐字节一致；原文不写死任何带版本号的规范或计划文件名；
 *       剥除 {@code --} 行注释与空白归一化后与 {@code docs/tests/README.md} 第三节第 10 小节（二）SQL 代码块逐字一致；
 *       精确包含 3 条父表 {@code ALTER TABLE ... ADD CONSTRAINT uk_*_id_exec UNIQUE (id, execution_id)} 与
 *       2 条 {@code CREATE TABLE}（{@code run_annotation}、{@code run_annotation_evidence}），
 *       含全部 3 + 13 + 5 = 21 条命名约束，无 {@code UPDATED_AT} 列且外键零 {@code ON DELETE} / {@code ON UPDATE} 级联；</li>
 *   <li>Flyway 运行态核对：{@code @SpringBootTest} 下 {@code flyway_schema_history} 应用 {@code version = '14'}
 *       （{@code description = 'run annotation schema'}、{@code success = TRUE}、失败迁移记录数为 {@code 0}），
 *       {@code run_annotation} 精确 14 列、{@code run_annotation_evidence} 精确 7 列且初始均为 0 行，
 *       既有全部运行表、10 张 {@code type_*} 表种子与 7 张基线/旧概念表完好无损；</li>
 *   <li>H2 沙盒物理约束反向核对与历史方法兼容核对：在 {@link H2SandboxDatabase} 上调用
 *       {@link RunAnnotationConstraintVerification#verifyAll(Connection, String)} 全量通过，并验证
 *       {@link TypeLibrarySchemaRunner#executeV1V5V7V8V9V10V11V12AndV13Schema(Connection)} 历史方法保持兼容；</li>
 *   <li>清理器三态外键清理实测：同时存在 {@code DEFAULT_LOCAL}、{@code NO_PROPAGATE}、{@code PROPAGATED}
 *       （带多条 {@code run_annotation_evidence}）记录时，{@link TypeLibraryTestCleaner#clearRunTablesIfPresent(Connection)}
 *       与 {@link TypeLibraryTestCleaner#clearAllTypeTables(Connection)} 均零外键冲突完整清空。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class RunAnnotationMigrationTest {

    private static final String V14_REL =
            "server/src/main/resources/db/migration/V14__run_annotation_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    private static final List<String> EXPECTED_3_PARENT_UNIQUE_CONSTRAINTS_UPPER = List.of(
            "UK_RUN_MATERIAL_DOC_ID_EXEC",
            "UK_RUN_INSTANCE_ID_EXEC",
            "UK_RUN_PROBLEM_ID_EXEC"
    );

    private static final List<String> EXPECTED_13_ANNOTATION_CONSTRAINTS_UPPER = List.of(
            // 3 UNIQUE
            "UK_RUN_ANNOTATION_ID_EXEC",
            "UK_RUN_ANNOTATION_EXEC_NO",
            "UK_RUN_ANNOTATION_EXEC_DOC",
            // 7 FOREIGN KEY
            "FK_RUN_ANNOTATION_EXECUTION",
            "FK_RUN_ANNOTATION_ASKING_INST",
            "FK_RUN_ANNOTATION_PROBLEM",
            "FK_RUN_ANNOTATION_DOC",
            "FK_RUN_ANNOTATION_TARGET_INST",
            "FK_RUN_ANNOTATION_REGEN_START",
            "FK_RUN_ANNOTATION_NEW_START",
            // 3 CHECK
            "CHK_RUN_ANNOTATION_NO",
            "CHK_RUN_ANNOTATION_IMPACT",
            "CHK_RUN_ANNOTATION_REGEN_PAIR"
    );

    private static final List<String> EXPECTED_5_EVIDENCE_CONSTRAINTS_UPPER = List.of(
            // 1 UNIQUE
            "UK_RUN_ANNOTATION_EV_SEQ",
            // 2 FOREIGN KEY
            "FK_RUN_ANNOTATION_EV_ANN",
            "FK_RUN_ANNOTATION_EV_DOC",
            // 2 CHECK
            "CHK_RUN_ANNOTATION_EV_SEQ",
            "CHK_RUN_ANNOTATION_EV_RANGE"
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Test
    void v14MigrationDdlMatchesReadmeContractAndContainsExpectedFiveStatementsAndZeroCascadeOrUpdatedAt()
            throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        Path v14DiskPath = repoRoot.resolve(V14_REL);
        byte[] v14DiskBytes = Files.readAllBytes(v14DiskPath);
        byte[] v14ClasspathBytes = readClasspathResource(TypeLibrarySchemaRunner.V14_MIGRATION_PATH);
        assertThat(v14DiskBytes).isEqualTo(v14ClasspathBytes);

        String v14Raw = new String(v14DiskBytes, StandardCharsets.UTF_8);

        // 原文（含注释）不得写死任何带版本号的规范或计划文件名
        assertThat(v14Raw.toLowerCase(Locale.ROOT))
                .doesNotContain("meta-logic-v")
                .doesNotContain("implementation-plan-v");

        String v14Stripped = stripLineComments(v14Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme62Sql = extractReadmeStep62SqlBlock(readmeRaw).trim();

        // 剥除 -- 行注释后与空白归一化后均与 README 三、10（二）SQL 块逐字一致
        assertThat(v14Stripped)
                .as("V14 迁移 DDL 剥除 -- 行注释后必须与 docs/tests/README.md 第三节第 10 小节（二）SQL 块逐字一致")
                .isEqualTo(readme62Sql);
        assertThat(normalizeWhitespace(v14Stripped))
                .isEqualTo(normalizeWhitespace(readme62Sql));

        List<String> nonEmptyStatements = new ArrayList<>();
        for (String rawStmt : v14Stripped.split(";")) {
            String trimmed = rawStmt.trim();
            if (!trimmed.isEmpty()) {
                nonEmptyStatements.add(trimmed);
            }
        }
        assertThat(nonEmptyStatements).hasSize(5);

        Pattern alterTablePattern = Pattern.compile("(?i)\\bALTER\\s+TABLE\\s+([a-zA-Z0-9_]+)");
        List<String> alteredTables = new ArrayList<>();
        Matcher alterMatcher = alterTablePattern.matcher(v14Stripped);
        while (alterMatcher.find()) {
            alteredTables.add(alterMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(alteredTables).containsExactly("run_material_doc", "run_instance", "run_problem");

        Pattern createTablePattern = Pattern.compile(
                "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        List<String> createdTables = new ArrayList<>();
        Matcher createMatcher = createTablePattern.matcher(v14Stripped);
        while (createMatcher.find()) {
            createdTables.add(createMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly("run_annotation", "run_annotation_evidence");

        String upperNoStrings = v14Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings)
                .doesNotContain("UPDATED_AT")
                .doesNotContain("ON DELETE")
                .doesNotContain("ON UPDATE")
                .doesNotContain("DROP ")
                .doesNotContain("INSERT ")
                .doesNotContain("UPDATE ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ");

        assertThat(EXPECTED_3_PARENT_UNIQUE_CONSTRAINTS_UPPER).hasSize(3);
        for (String constraintName : EXPECTED_3_PARENT_UNIQUE_CONSTRAINTS_UPPER) {
            assertThat(upperNoStrings).contains(constraintName);
        }
        assertThat(EXPECTED_13_ANNOTATION_CONSTRAINTS_UPPER).hasSize(13);
        for (String constraintName : EXPECTED_13_ANNOTATION_CONSTRAINTS_UPPER) {
            assertThat(upperNoStrings).contains(constraintName);
        }
        assertThat(EXPECTED_5_EVIDENCE_CONSTRAINTS_UPPER).hasSize(5);
        for (String constraintName : EXPECTED_5_EVIDENCE_CONSTRAINTS_UPPER) {
            assertThat(upperNoStrings).contains(constraintName);
        }
    }

    @Test
    void flywayAppliesV14CleanlyAndPreservesAllExistingRunTypeAndLegacyTables() throws Exception {
        Map<String, Object> v14Migration = jdbcTemplate.queryForMap("""
                SELECT "version", "description", "success"
                FROM "flyway_schema_history"
                WHERE "version" = '14'
                """);
        assertThat(v14Migration.get("version")).isEqualTo("14");
        assertThat(v14Migration.get("description")).isEqualTo("run annotation schema");
        assertThat(v14Migration.get("success")).isEqualTo(Boolean.TRUE);

        Integer failedMigrations = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"success\" = FALSE",
                Integer.class
        );
        assertThat(failedMigrations).isZero();

        assertThat(readTableColumnNamesLower(dataSource, "run_annotation"))
                .hasSize(14)
                .containsExactlyElementsOf(RunAnnotationConstraintVerification.EXPECTED_ANNOTATION_14_COLUMNS);
        assertThat(readTableColumnNamesLower(dataSource, "run_annotation_evidence"))
                .hasSize(7)
                .containsExactlyElementsOf(RunAnnotationConstraintVerification.EXPECTED_EVIDENCE_7_COLUMNS);

        // 两张新运行表与既有全部运行表初始行数均为 0
        assertThat(countRows("run_annotation")).isZero();
        assertThat(countRows("run_annotation_evidence")).isZero();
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
    void h2SandboxPassesRunAnnotationConstraintVerificationAndHistoricalV13SchemaRunnerRemainsCompatible()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false);
             Connection conn = sandbox.dataSource().getConnection()) {
            String summary = RunAnnotationConstraintVerification.verifyAll(conn, "H2");
            assertThat(summary).contains("H2 V14 run_annotation 物理约束反向核对全部通过");
        }

        // 验证 TypeLibrarySchemaRunner 原有 executeV1V5V7V8V9V10V11V12AndV13Schema 历史组合方法保持兼容且行为不变
        String v13OnlyDb = "baton_v13_only_" + UUID.randomUUID().toString().replace("-", "");
        String v13OnlyUrl = "jdbc:h2:mem:" + v13OnlyDb + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (Connection v13Conn = DriverManager.getConnection(v13OnlyUrl, "sa", "")) {
            TypeLibrarySchemaRunner.executeV1V5V7V8V9V10V11V12AndV13Schema(v13Conn);
            Set<String> v13Tables = readExistingTablesLower(v13Conn);
            assertThat(v13Tables).contains("run_unassigned", "ai_cache", "run_problem", "run_instance");
            assertThat(v13Tables).doesNotContain("run_annotation", "run_annotation_evidence");

            TypeLibrarySchemaRunner.executeV14Schema(v13Conn);
            assertThat(readExistingTablesLower(v13Conn))
                    .contains("run_annotation", "run_annotation_evidence");
            try (Statement stmt = v13Conn.createStatement()) {
                stmt.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void cleanerClearsThreeStateAnnotationsAndEvidenceWithoutForeignKeyConflict() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false);
             Connection conn = sandbox.dataSource().getConnection()) {
            long typeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/guide_clean/node', 'STATIC')");
            long verId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '人工注解清理节点', '句。', '9.20',
                        '2026-12-30 09:10:00', 'SELF', 0
                    )
                    """.formatted(typeDefId));

            seedRunFixtureWithThreeStateAnnotations(conn, verId);
            assertThat(countRowsOnConn(conn, "run_annotation")).isEqualTo(3L);
            assertThat(countRowsOnConn(conn, "run_annotation_evidence")).isEqualTo(2L);

            // 第一阶段：clearRunTablesIfPresent 零外键冲突清空 run_annotation_evidence、run_annotation 与全部运行表，保留 type_* 表
            TypeLibraryTestCleaner.clearRunTablesIfPresent(conn);

            for (String runTable : List.of(
                    "run_annotation_evidence", "run_annotation", "run_unassigned",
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

            // 第二阶段：再次写入 DEFAULT_LOCAL / NO_PROPAGATE / PROPAGATED 三态记录，验证 clearAllTypeTables 连同类型表一并清空
            seedRunFixtureWithThreeStateAnnotations(conn, verId);
            assertThat(countRowsOnConn(conn, "run_annotation")).isEqualTo(3L);
            assertThat(countRowsOnConn(conn, "run_annotation_evidence")).isEqualTo(2L);

            TypeLibraryTestCleaner.clearAllTypeTables(conn);

            for (String clearedTable : List.of(
                    "run_annotation_evidence", "run_annotation", "run_unassigned",
                    "run_problem", "run_instance", "run_material_doc", "run_execution", "run_ident",
                    "type_version", "type_design", "type_def")) {
                assertThat(countRowsOnConn(conn, clearedTable))
                        .as("clearAllTypeTables 后表 " + clearedTable + " 应为 0 行")
                        .isZero();
            }
        }
    }

    private static void seedRunFixtureWithThreeStateAnnotations(Connection conn, long verId) throws SQLException {
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (2, 'r02', 'INSTANCE')");
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (3, 'r03', 'INSTANCE')");
        insertReturningId(conn,
                "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (4, 'r04', 'INSTANCE')");

        long execId = insertReturningId(conn, """
                INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                VALUES ('r01', 's1', %d, 'RUNNING')
                """.formatted(verId));
        long doc1Id = insertReturningId(conn, """
                INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                VALUES (%d, 1, 'USER_SUPPLEMENT', '补充回答文档一', 7)
                """.formatted(execId));
        long doc2Id = insertReturningId(conn, """
                INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                VALUES (%d, 2, 'USER_SUPPLEMENT', '补充回答文档二', 7)
                """.formatted(execId));
        long doc3Id = insertReturningId(conn, """
                INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count)
                VALUES (%d, 3, 'USER_SUPPLEMENT', '补充回答文档三带两段依据', 12)
                """.formatted(execId));

        long rootOldId = insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, node_kind, type_kind, type_version_id, status,
                    voided, active_marker, void_reason, voided_at
                ) VALUES (
                    'r01', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING',
                    1, NULL, '顶层重生成', '2026-12-30 09:11:00'
                )
                """.formatted(execId, verId));
        long rootNewId = insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, node_kind, type_kind, type_version_id, status, voided, active_marker
                ) VALUES ('r02', %d, 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                """.formatted(execId, verId));
        long childOldId = insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident,
                    node_kind, type_kind, type_version_id, status,
                    voided, active_marker, void_reason, voided_by_instance_id, voided_at
                ) VALUES (
                    'r03', %d, %d, 'sub', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING',
                    1, NULL, '子项重生成', %d, '2026-12-30 09:11:00'
                )
                """.formatted(execId, rootOldId, verId, rootNewId));
        long childNewId = insertReturningId(conn, """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident,
                    node_kind, type_kind, type_version_id, status, voided, active_marker
                ) VALUES ('r04', %d, %d, 'sub', 'COMPOSITE', 'STATIC_OR_BUILTIN', %d, 'PROCESSING', 0, 1)
                """.formatted(execId, rootNewId, verId));

        long probId = insertReturningId(conn, """
                INSERT INTO run_problem (
                    execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                    found_at_kind, found_at_text, judgment_kind, conclusion, reason, hand_to
                ) VALUES (
                    %d, 1, 'MISSING', 'INSTANCE', %d, 'title',
                    'VERIFICATION', '抽取查找', 'AI_OR_MECHANICAL', '未找到', '清理测试待引导问题', 'USER'
                )
                """.formatted(execId, childOldId));

        // 1) DEFAULT_LOCAL
        insertReturningId(conn, """
                INSERT INTO run_annotation (
                    execution_id, annotation_no, asking_instance_id, asking_field_ident,
                    problem_id, material_doc_id, question_text, impact_status,
                    regen_start_instance_id, new_start_instance_id
                ) VALUES (%d, 1, %d, 'title', %d, %d, '请补充子项标题？', 'DEFAULT_LOCAL', %d, %d)
                """.formatted(execId, childOldId, probId, doc1Id, childOldId, childNewId));

        // 2) NO_PROPAGATE
        insertReturningId(conn, """
                INSERT INTO run_annotation (
                    execution_id, annotation_no, asking_instance_id, asking_field_ident,
                    problem_id, material_doc_id, question_text, impact_status,
                    impact_reason, regen_start_instance_id, new_start_instance_id
                ) VALUES (%d, 2, %d, 'title', %d, %d, '请确认局部标题？', 'NO_PROPAGATE',
                    '仅局部有效', %d, %d)
                """.formatted(execId, childOldId, probId, doc2Id, childOldId, childNewId));

        // 3) PROPAGATED + 2 条 run_annotation_evidence
        long propAnnId = insertReturningId(conn, """
                INSERT INTO run_annotation (
                    execution_id, annotation_no, asking_instance_id, asking_field_ident,
                    problem_id, material_doc_id, question_text, impact_status,
                    target_instance_id, impact_reason, regen_start_instance_id, new_start_instance_id
                ) VALUES (%d, 3, %d, 'title', %d, %d, '该补充是否影响顶层？', 'PROPAGATED',
                    %d, '影响顶层约束', %d, %d)
                """.formatted(execId, childOldId, probId, doc3Id, rootOldId, rootOldId, rootNewId));

        insertReturningId(conn, """
                INSERT INTO run_annotation_evidence (
                    annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                ) VALUES (%d, %d, 1, %d, 1, 6)
                """.formatted(propAnnId, execId, doc3Id));
        insertReturningId(conn, """
                INSERT INTO run_annotation_evidence (
                    annotation_id, execution_id, seq, material_doc_id, start_pos, end_pos
                ) VALUES (%d, %d, 2, %d, 7, 12)
                """.formatted(propAnnId, execId, doc3Id));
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
        try (InputStream in = RunAnnotationMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep62SqlBlock(String readme) {
        String sectionAnchor = "### 10. 异常修补与人工交互（计划 6.1–6.4）";
        int sectionPos = readme.indexOf(sectionAnchor);
        assertThat(sectionPos).as("README 应包含第三节第 10 小节").isGreaterThanOrEqualTo(0);

        String subSectionAnchor =
                "#### （二）步骤 `6.2` 新增人工注解运行表 `run_annotation` 与 `run_annotation_evidence` 精确 DDL（`V14`）";
        int subSectionPos = readme.indexOf(subSectionAnchor, sectionPos);
        assertThat(subSectionPos).as("README 应包含三、10（二）小节").isGreaterThan(sectionPos);

        String stepAnchor = "1. **步骤 `6.2` 建表与补加唯一键：`run_annotation`、`run_annotation_evidence`**";
        int anchorPos = readme.indexOf(stepAnchor, subSectionPos);
        assertThat(anchorPos).as("README 应包含三、10（二）第 1 条步骤 6.2 建表小节").isGreaterThan(subSectionPos);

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
