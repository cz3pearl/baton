package me.mzj.baton.lang.db;

import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.TypeLibrarySchemaRunner;
import me.mzj.baton.lang.inst.RunInstanceConstraintVerification;
import me.mzj.baton.lang.prob.RunProblemConstraintVerification;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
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
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 计划第 4.4 步 {@code V11__run_problem_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态核对：{@code V11} 磁盘文件与类路径资源逐字节一致；原文不写死任何带版本号的规范或计划文件名；
 *       剥除 {@code --} 行注释后与 {@code docs/tests/README.md} 第三节第 8 小节（二）第 3 条 SQL 代码块逐字一致；
 *       {@code CREATE TABLE} 顺序精确为 {@code ["run_problem", "run_problem_material", "run_problem_step"]}，
 *       {@code ALTER TABLE} 精确为 2 条（{@code run_field_state}、{@code run_field_value} 补加受阻外键）；
 *       剥离单引号字符串字面量后不含 {@code DROP }、{@code INSERT }、{@code UPDATE }、{@code DELETE }、
 *       {@code TRUNCATE }、{@code ON DELETE}、{@code ON UPDATE}、{@code UPDATED_AT}；全部 21 条命名约束名精确出现；</li>
 *   <li>运行态核对：Spring Boot + Flyway 自动执行版本 {@code 11} 成功（{@code success = TRUE}），
 *       逐表核对三张新表的列名列表与顺序（{@code 21}、{@code 7}、{@code 6} 列，{@code ORDINAL_POSITION} 从 {@code 1} 连续递增）
 *       及初始行数为 {@code 0}，既有全部运行表、10 张 {@code type_*} 表种子行数与 7 张基线/旧概念表完好无损；</li>
 *   <li>H2 沙盒核对：执行 {@link RunProblemConstraintVerification} 全部 21 条命名约束与 17 列非空物理约束反向核对，
 *       验证 {@link RunInstanceConstraintVerification} 在启用 {@code V11} 与仅执行到 {@code V10} 的隔离库上均通过，
 *       并验证含多层 {@code cause_problem_id} 自引用链与双向 {@code blocked_by_problem_id} 外键的复杂数据图经
 *       {@link TypeLibraryTestCleaner#clearAllTypeTables(Connection)} 一次性彻底清空至 0 行。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class RunProblemMigrationTest {

    private static final String V11_REL =
            "server/src/main/resources/db/migration/V11__run_problem_schema.sql";
    private static final String V11_CLASSPATH =
            "/db/migration/V11__run_problem_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    private static final List<String> EXPECTED_ALL_21_CONSTRAINTS_UPPER = List.of(
            // 3 UNIQUE
            "UK_RUN_PROBLEM_NO",
            "UK_RUN_PROBLEM_MATERIAL_SEQ",
            "UK_RUN_PROBLEM_STEP_NO",
            // 8 FOREIGN KEY
            "FK_RUN_PROBLEM_EXECUTION",
            "FK_RUN_PROBLEM_INSTANCE",
            "FK_RUN_PROBLEM_CAUSE",
            "FK_RUN_PROBLEM_MATERIAL_PROBLEM",
            "FK_RUN_PROBLEM_MATERIAL_DOC",
            "FK_RUN_PROBLEM_STEP_PROBLEM",
            "FK_RUN_FIELD_STATE_BLOCKED_PROBLEM",
            "FK_RUN_FIELD_VALUE_BLOCKED_PROBLEM",
            // 10 CHECK
            "CHK_RUN_PROBLEM_NO",
            "CHK_RUN_PROBLEM_KIND",
            "CHK_RUN_PROBLEM_POSITION",
            "CHK_RUN_PROBLEM_FOUND_AT",
            "CHK_RUN_PROBLEM_JUDGMENT",
            "CHK_RUN_PROBLEM_LIFECYCLE",
            "CHK_RUN_PROBLEM_MATERIAL_ROLE",
            "CHK_RUN_PROBLEM_MATERIAL_SEQ",
            "CHK_RUN_PROBLEM_MATERIAL_RANGE",
            "CHK_RUN_PROBLEM_STEP_NO"
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Test
    void v11MigrationDdlMatchesReadmeContractAndContainsOnlyExpectedCreateAndAlterStatements() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        Path v11DiskPath = repoRoot.resolve(V11_REL);
        byte[] v11DiskBytes = Files.readAllBytes(v11DiskPath);
        byte[] v11ClasspathBytes = readClasspathResource(V11_CLASSPATH);
        assertThat(v11DiskBytes).isEqualTo(v11ClasspathBytes);

        String v11Raw = new String(v11DiskBytes, StandardCharsets.UTF_8);

        // 原文不得写死任何带版本号的规范或计划文件名
        assertThat(v11Raw.toLowerCase(Locale.ROOT))
                .doesNotContain("meta-logic-v")
                .doesNotContain("implementation-plan-v");

        String v11Stripped = stripLineComments(v11Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme44Sql = extractReadmeStep44SqlBlock(readmeRaw).trim();
        assertThat(v11Stripped)
                .as("V11 迁移 DDL 必须与 docs/tests/README.md 第三节第 8 小节（二）第 3 条 SQL 代码块逐字一致")
                .isEqualTo(readme44Sql);

        Pattern createPattern = Pattern.compile("(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher createMatcher = createPattern.matcher(v11Stripped);
        List<String> createdTables = new ArrayList<>();
        while (createMatcher.find()) {
            createdTables.add(createMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly(
                "run_problem",
                "run_problem_material",
                "run_problem_step"
        );

        Pattern alterPattern = Pattern.compile("(?i)\\bALTER\\s+TABLE\\s+([a-zA-Z0-9_]+)");
        Matcher alterMatcher = alterPattern.matcher(v11Stripped);
        List<String> alteredTables = new ArrayList<>();
        while (alterMatcher.find()) {
            alteredTables.add(alterMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(alteredTables).hasSize(2).containsExactly(
                "run_field_state",
                "run_field_value"
        );

        String upperNoStrings = v11Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings)
                .doesNotContain("DROP ")
                .doesNotContain("INSERT ")
                .doesNotContain("UPDATE ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ")
                .doesNotContain("ON DELETE")
                .doesNotContain("ON UPDATE")
                .doesNotContain("UPDATED_AT");

        assertThat(EXPECTED_ALL_21_CONSTRAINTS_UPPER).hasSize(21);
        for (String constraintName : EXPECTED_ALL_21_CONSTRAINTS_UPPER) {
            assertThat(upperNoStrings).contains(constraintName);
        }
    }

    @Test
    void flywayAppliesV11CleanlyAndPreservesAllExistingRunTypeAndLegacyTables() throws Exception {
        Integer v11Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '11' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v11Success).isEqualTo(1);

        List<String> runProblemCols = readTableColumnNamesLower("run_problem");
        assertThat(runProblemCols).hasSize(21).containsExactly(
                "id",
                "execution_id",
                "problem_no",
                "kind",
                "position_kind",
                "instance_id",
                "field_ident",
                "def_position_text",
                "found_at_kind",
                "found_at_text",
                "found_check_text",
                "judgment_kind",
                "expr_text",
                "expr_result",
                "conclusion",
                "reason",
                "cause_problem_id",
                "hand_to",
                "outcome",
                "created_at",
                "resolved_at"
        );

        List<String> runProblemMaterialCols = readTableColumnNamesLower("run_problem_material");
        assertThat(runProblemMaterialCols).hasSize(7).containsExactly(
                "id",
                "problem_id",
                "role",
                "seq",
                "material_doc_id",
                "start_pos",
                "end_pos"
        );

        List<String> runProblemStepCols = readTableColumnNamesLower("run_problem_step");
        assertThat(runProblemStepCols).hasSize(6).containsExactly(
                "id",
                "problem_id",
                "step_no",
                "action",
                "result",
                "created_at"
        );

        // 三张新运行表与既有全部运行表初始行数均为 0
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

        // 7 张基线/旧概念表数据完好无损
        assertThat(countRows("ai_provider_config")).isPositive();
        assertThat(countRows("ai_model_instance")).isPositive();
        assertThat(countRows("requirement")).isPositive();
        assertThat(countRows("ai_call_log")).isZero();
        assertThat(countRows("concept_definition")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_version")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_element")).isGreaterThanOrEqualTo(9);
    }

    @Test
    void h2SandboxAppliesV11ConstraintsAndCleanerClearsCauseChainsAndBidirectionalBlockedForeignKeys()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = RunProblemConstraintVerification.verifyAll(sandbox.dataSource(), "H2");
            assertThat(summary).contains("H2 V11 问题记录三表与受阻外键物理约束反向核对全部通过");

            // 构造同时含多层实例父子树、多层 cause_problem_id 自引用链、问题素材与步骤、双向 blocked_by_problem_id 外键的数据图
            try (Connection conn = sandbox.dataSource().getConnection()) {
                long typeDefId = insertReturningId(conn,
                        "INSERT INTO type_def (full_name, kind) VALUES ('def/prob_clean/node', 'STATIC')");
                long verId = insertReturningId(conn, """
                        INSERT INTO type_version (
                            type_id, status, version_no, category, name, sentence, language_version,
                            finalized_at, upgrade_reason, deprecated
                        ) VALUES (
                            %d, 'FINAL', 1, 'COMPOSITE', '问题清理节点', '句。', '9.18',
                            '2026-12-21 10:00:00', 'SELF', 0
                        )
                        """.formatted(typeDefId));
                for (int i = 1; i <= 3; i++) {
                    insertReturningId(conn,
                            "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (" + i + ", 'r0" + i + "', "
                                    + (i == 1 ? "'EXECUTION'" : "'INSTANCE'") + ")");
                }
                long execId = insertReturningId(conn,
                        "INSERT INTO run_execution (ident, stage_ident, entry_version_id, status) VALUES ('r01', 's1', "
                                + verId + ", 'RUNNING')");
                long docId = insertReturningId(conn,
                        "INSERT INTO run_material_doc (execution_id, doc_no, source_kind, content, char_count) VALUES ("
                                + execId + ", 1, 'RAW_DATA', '问题清理测试原文', 8)");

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
                long leafInstId = insertReturningId(conn, """
                        INSERT INTO run_instance (
                            ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                            node_kind, status, voided, active_marker
                        ) VALUES ('r03', %d, %d, 'tags', 1, 'LIST_ITEM_LEAF', 'PROCESSING', 0, 1)
                        """.formatted(execId, childInstId));

                // 三层 cause_problem_id 自引用链：p1 <- p2 <- p3，其中 p3 已交设计并反向阻塞 rootInstId 与 childInstId 的字段及列表项
                long prob1Id = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                            outcome, resolved_at
                        ) VALUES (
                            %d, 1, 'DEFINITION_FAILED', 'INSTANCE', %d, 'dyn_def',
                            'VERIFICATION', '动态定义静态检查', 'AI_OR_MECHANICAL', '首次定义失败', '素材不明转为缺失',
                            'CONVERTED', '2026-12-21 10:10:00'
                        )
                        """.formatted(execId, rootInstId));
                long prob2Id = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                            cause_problem_id, hand_to, outcome, resolved_at
                        ) VALUES (
                            %d, 2, 'MISSING', 'INSTANCE', %d, 'dyn_def',
                            'VERIFICATION', '动态定义静态检查', 'AI_OR_MECHANICAL', '补充解决', '用户已补充',
                            %d, 'USER', 'RESOLVED_USER', '2026-12-21 10:12:00'
                        )
                        """.formatted(execId, rootInstId, prob1Id));
                long prob3Id = insertReturningId(conn, """
                        INSERT INTO run_problem (
                            execution_id, problem_no, kind, position_kind, instance_id, field_ident,
                            found_at_kind, found_at_text, judgment_kind, conclusion, reason,
                            cause_problem_id, hand_to, outcome, resolved_at
                        ) VALUES (
                            %d, 3, 'DUPLICATE', 'INSTANCE', %d, 'tags',
                            'VERIFICATION', '列全核验', 'AI_OR_MECHANICAL', '仍重复', '交给设计阻塞字段与列表项',
                            %d, 'DESIGN', 'HANDED_TO_DESIGN', '2026-12-21 10:15:00'
                        )
                        """.formatted(execId, childInstId, prob2Id));

                insertReturningId(conn, """
                        INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id, start_pos, end_pos)
                        VALUES (%d, 'CANDIDATE_SOURCE', 1, %d, 1, 4)
                        """.formatted(prob3Id, docId));
                insertReturningId(conn, """
                        INSERT INTO run_problem_material (problem_id, role, seq, material_doc_id)
                        VALUES (%d, 'JUDGMENT_EVIDENCE', 1, %d)
                        """.formatted(prob3Id, docId));
                insertReturningId(conn, """
                        INSERT INTO run_problem_step (problem_id, step_no, action, result)
                        VALUES (%d, 1, '重新列项', '二次列项仍存在重复')
                        """.formatted(prob3Id));

                insertReturningId(conn, """
                        INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                        VALUES (%d, 1, 'sub', 'BLOCKED', %d)
                        """.formatted(rootInstId, prob3Id));
                long childFsId = insertReturningId(conn, """
                        INSERT INTO run_field_state (instance_id, field_seq, field_ident, status, blocked_by_problem_id)
                        VALUES (%d, 1, 'tags', 'BLOCKED', %d)
                        """.formatted(childInstId, prob3Id));
                long childFvId = insertReturningId(conn, """
                        INSERT INTO run_field_value (
                            field_state_id, item_seq, list_item_instance_id, value_kind, literal_value,
                            source_kind, item_status, blocked_by_problem_id
                        ) VALUES (%d, 1, %d, 'LITERAL', '项一', 'ORIGINAL', 'BLOCKED', %d)
                        """.formatted(childFsId, leafInstId, prob3Id));
                insertReturningId(conn, """
                        INSERT INTO run_value_source (field_value_id, seq, entry_kind, material_doc_id)
                        VALUES (%d, 1, 'MATERIAL', %d)
                        """.formatted(childFvId, docId));

                TypeLibraryTestCleaner.clearAllTypeTables(conn);

                for (String tbl : List.of(
                        "run_value_source", "run_field_value", "run_field_state",
                        "run_problem_step", "run_problem_material", "run_problem",
                        "run_instance_material", "run_instance", "run_material_doc",
                        "run_plan", "run_execution", "run_ident", "type_version", "type_def")) {
                    try (Statement stmt = conn.createStatement();
                         ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + tbl)) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getLong(1)).as("清理后表 " + tbl + " 行数应为 0").isZero();
                    }
                }
            }
        }

        // 同时验证仅建表到 V10 的隔离 H2 库中 RunInstanceConstraintVerification 的回退分支依然通过
        String v10OnlyDb = "baton_v10_only_" + UUID.randomUUID().toString().replace("-", "");
        String v10OnlyUrl = "jdbc:h2:mem:" + v10OnlyDb + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (Connection v10Conn = DriverManager.getConnection(v10OnlyUrl, "sa", "")) {
            TypeLibrarySchemaRunner.executeV5V7V8V9AndV10Schema(v10Conn);
            SingleConnectionDataSource v10Ds = new SingleConnectionDataSource(v10Conn, true);
            String v10Summary = RunInstanceConstraintVerification.verifyAll(v10Ds, "H2-V10Only");
            assertThat(v10Summary).contains("H2-V10Only V10 五张运行表物理约束反向核对全部通过");
            try (Statement stmt = v10Conn.createStatement()) {
                stmt.execute("SHUTDOWN");
            }
        }
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private List<String> readTableColumnNamesLower(String tableName) throws Exception {
        record OrdinalColumn(int ordinal, String name) {
        }
        List<OrdinalColumn> cols = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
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
        try (InputStream in = RunProblemMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep44SqlBlock(String readme) {
        String sectionAnchor = "### 8. 运行底座（计划 4.1–4.6）";
        int sectionPos = readme.indexOf(sectionAnchor);
        assertThat(sectionPos).as("README 应包含第三节第 8 小节").isGreaterThanOrEqualTo(0);

        String subSectionAnchor = "#### （二）阶段 4 运行表精确 DDL";
        int subSectionPos = readme.indexOf(subSectionAnchor, sectionPos);
        assertThat(subSectionPos).as("README 应包含三、8（二）小节").isGreaterThan(sectionPos);

        String stepAnchor = "3. **步骤 `4.4` 建表与补加外键：`run_problem`";
        int anchorPos = readme.indexOf(stepAnchor, subSectionPos);
        assertThat(anchorPos).as("README 应包含三、8（二）第 3 条步骤 4.4 建表小节").isGreaterThan(subSectionPos);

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
