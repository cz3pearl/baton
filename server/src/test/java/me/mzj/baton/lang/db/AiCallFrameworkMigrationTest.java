package me.mzj.baton.lang.db;

import me.mzj.baton.ai.model.AiCallLogEntity;
import me.mzj.baton.ai.repository.AiCallLogRepository;
import me.mzj.baton.lang.ai.AiCallFrameworkConstraintVerification;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 计划第 4.5 步 {@code V12__ai_call_framework_schema.sql} 迁移集成测试：
 * <ul>
 *   <li>静态逐字一致性核对：{@code V12} 磁盘文件与类路径资源逐字节一致；原文不写死任何带版本号的规范或计划文件名；
 *       剥除 {@code --} 行注释后与 {@code docs/tests/README.md} 第三节第 8 小节（二）第 4 条 SQL 代码块逐字一致；
 *       共 11 条单动作 DDL（1 条 {@code CREATE TABLE ai_cache}、8 条 {@code ALTER TABLE ai_call_log}、2 条 {@code CREATE INDEX}）；
 *       剥离单引号字符串字面量后不含 {@code DROP }、{@code INSERT }、{@code UPDATE }、{@code DELETE }、{@code TRUNCATE }、
 *       {@code ON DELETE}、{@code ON UPDATE}、{@code UPDATED_AT}；</li>
 *   <li>Flyway 运行态与 H2 沙盒元数据核对：{@code @SpringBootTest} 下 {@code flyway_schema_history} 中 {@code version = '12'}
 *       且 {@code success = TRUE}，{@code ai_cache} 初始 0 行，既有全部运行表、10 张 {@code type_*} 表种子与 7 张基线/旧概念表
 *       （含 {@code V2} 模型种子）完好；干净 H2 沙盒（不跑 {@code V2}）上断言 {@code ai_cache} 8 列顺序/类型/可空性与
 *       {@code uk_ai_cache_fingerprint}，断言 {@code ai_call_log} 17 列顺序/类型/默认值、{@code fk_ai_call_log_execution}、
 *       {@code chk_ai_call_log_framework} 及两个新增索引，并执行 {@link AiCallFrameworkConstraintVerification}；</li>
 *   <li>清理器外键解绑与保留模型种子实测：{@code ai_call_log} 引用 {@code run_execution} 且同时存在 {@code ai_provider_config}、
 *       {@code ai_model_instance}、{@code ai_cache} 行时，{@link TypeLibraryTestCleaner#clearAllTypeTables(Connection)}
 *       无外键冲突清空 {@code ai_call_log}、{@code ai_cache} 与全部运行/类型表且完整保留 {@code ai_provider_config} 与
 *       {@code ai_model_instance}；随后调用 {@link TypeLibraryTestCleaner#clearAiModelTablesIfPresent(Connection)} 将四张 AI 表彻底清空；</li>
 *   <li>既有直调兼容核对：按 {@code V1} 原始 9 列向 {@code ai_call_log} 插入直调日志（省略全部 {@code V12} 新增列）
 *       及经 {@link AiCallLogRepository} 零改动读写均通过且 {@code cache_hit = 0}。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class AiCallFrameworkMigrationTest {

    private static final String V12_REL =
            "server/src/main/resources/db/migration/V12__ai_call_framework_schema.sql";
    private static final String V12_CLASSPATH =
            "/db/migration/V12__ai_call_framework_schema.sql";
    private static final String TESTS_README_REL = "docs/tests/README.md";

    private static final List<String> EXPECTED_AI_CACHE_8_COLS = List.of(
            "id",
            "fingerprint",
            "call_kind",
            "prompt_version",
            "model_instance",
            "canonical_input_json",
            "response_json",
            "created_at"
    );

    private static final List<String> EXPECTED_AI_CALL_LOG_17_COLS = List.of(
            "id",
            "request_id",
            "instance_key",
            "provider_type",
            "model_id",
            "prompt",
            "reply",
            "status",
            "error_message",
            "duration_ms",
            "created_at",
            "call_kind",
            "prompt_version",
            "fingerprint",
            "cache_hit",
            "execution_id",
            "instance_position"
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private AiCallLogRepository aiCallLogRepository;

    @Test
    void v12MigrationDdlMatchesReadmeContractAndContainsOnlyExpectedSingleActionDdlStatements() throws Exception {
        Path repoRoot = BuiltinSeedSqlGenerator.locateRepoRoot();
        Path v12DiskPath = repoRoot.resolve(V12_REL);
        byte[] v12DiskBytes = Files.readAllBytes(v12DiskPath);
        byte[] v12ClasspathBytes = readClasspathResource(V12_CLASSPATH);
        assertThat(v12DiskBytes).isEqualTo(v12ClasspathBytes);

        String v12Raw = new String(v12DiskBytes, StandardCharsets.UTF_8);

        // 原文不得写死任何带版本号的规范或计划文件名
        assertThat(v12Raw.toLowerCase(Locale.ROOT))
                .doesNotContain("meta-logic-v")
                .doesNotContain("implementation-plan-v");

        String v12Stripped = stripLineComments(v12Raw).trim();
        String readmeRaw = Files.readString(repoRoot.resolve(TESTS_README_REL), StandardCharsets.UTF_8);
        String readme45Sql = extractReadmeStep45SqlBlock(readmeRaw).trim();
        assertThat(v12Stripped)
                .as("V12 迁移 DDL 必须与 docs/tests/README.md 第三节第 8 小节（二）第 4 条 SQL 代码块逐字一致")
                .isEqualTo(readme45Sql);

        // 核对恰好 11 条单动作 DDL（1 条 CREATE TABLE ai_cache + 8 条 ALTER TABLE ai_call_log + 2 条 CREATE INDEX）
        List<String> nonEmptyStatements = new ArrayList<>();
        for (String rawStmt : v12Stripped.split(";")) {
            String trimmed = rawStmt.trim();
            if (!trimmed.isEmpty()) {
                nonEmptyStatements.add(trimmed);
            }
        }
        assertThat(nonEmptyStatements).hasSize(11);

        Pattern createTablePattern = Pattern.compile(
                "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");
        Matcher createTableMatcher = createTablePattern.matcher(v12Stripped);
        List<String> createdTables = new ArrayList<>();
        while (createTableMatcher.find()) {
            createdTables.add(createTableMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(createdTables).containsExactly("ai_cache");

        Pattern alterTablePattern = Pattern.compile("(?i)\\bALTER\\s+TABLE\\s+([a-zA-Z0-9_]+)");
        Matcher alterTableMatcher = alterTablePattern.matcher(v12Stripped);
        List<String> alteredTables = new ArrayList<>();
        while (alterTableMatcher.find()) {
            alteredTables.add(alterTableMatcher.group(1).toLowerCase(Locale.ROOT));
        }
        assertThat(alteredTables).hasSize(8).containsOnly("ai_call_log");

        Pattern createIndexPattern = Pattern.compile(
                "(?i)\\bCREATE\\s+INDEX\\s+([a-zA-Z0-9_]+)\\s+ON\\s+([a-zA-Z0-9_]+)");
        Matcher createIndexMatcher = createIndexPattern.matcher(v12Stripped);
        List<String> createdIndexes = new ArrayList<>();
        while (createIndexMatcher.find()) {
            createdIndexes.add(createIndexMatcher.group(1).toLowerCase(Locale.ROOT)
                    + "@" + createIndexMatcher.group(2).toLowerCase(Locale.ROOT));
        }
        assertThat(createdIndexes).containsExactly(
                "idx_ai_call_log_fingerprint@ai_call_log",
                "idx_ai_call_log_execution_id@ai_call_log"
        );

        String upperNoStrings = v12Stripped.replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertThat(upperNoStrings)
                .doesNotContain("DROP ")
                .doesNotContain("INSERT ")
                .doesNotContain("UPDATE ")
                .doesNotContain("DELETE ")
                .doesNotContain("TRUNCATE ")
                .doesNotContain("ON DELETE")
                .doesNotContain("ON UPDATE")
                .doesNotContain("UPDATED_AT");

        assertThat(upperNoStrings)
                .contains("UK_AI_CACHE_FINGERPRINT")
                .contains("FK_AI_CALL_LOG_EXECUTION")
                .contains("CHK_AI_CALL_LOG_FRAMEWORK")
                .contains("IDX_AI_CALL_LOG_FINGERPRINT")
                .contains("IDX_AI_CALL_LOG_EXECUTION_ID");
    }

    @Test
    void flywayAppliesV12CleanlyAndPreservesAllExistingRunTypeAndLegacyTables() throws Exception {
        Integer v12Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '12' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v12Success).isEqualTo(1);

        assertThat(readColumnMetadata(dataSource, "ai_cache").stream().map(ColumnMeta::name).toList())
                .hasSize(8)
                .containsExactlyElementsOf(EXPECTED_AI_CACHE_8_COLS);
        assertThat(readColumnMetadata(dataSource, "ai_call_log").stream().map(ColumnMeta::name).toList())
                .hasSize(17)
                .containsExactlyElementsOf(EXPECTED_AI_CALL_LOG_17_COLS);

        // ai_cache 与全部运行表初始行数均为 0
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

        // 7 张基线/旧概念表（含 V2 模型通道与实例种子）数据完好无损
        assertThat(countRows("ai_provider_config")).isGreaterThanOrEqualTo(7);
        assertThat(countRows("ai_model_instance")).isGreaterThanOrEqualTo(12);
        assertThat(countRows("requirement")).isPositive();
        assertThat(countRows("ai_call_log")).isZero();
        assertThat(countRows("concept_definition")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_version")).isGreaterThanOrEqualTo(2);
        assertThat(countRows("concept_element")).isGreaterThanOrEqualTo(9);
    }

    @Test
    void h2SandboxMetadataAndPhysicalConstraintsMatchV12DesignWithoutV2Seeds() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            DataSource sandboxDs = sandbox.dataSource();

            // 1. 沙盒不执行 V2 种子：四张 AI 表与 requirement 初始均为 0 行
            try (Connection conn = sandboxDs.getConnection()) {
                assertThat(countRowsOnConn(conn, "ai_provider_config")).isZero();
                assertThat(countRowsOnConn(conn, "ai_model_instance")).isZero();
                assertThat(countRowsOnConn(conn, "ai_cache")).isZero();
                assertThat(countRowsOnConn(conn, "ai_call_log")).isZero();
                assertThat(countRowsOnConn(conn, "requirement")).isZero();
            }

            // 2. 断言 ai_cache 8 列顺序、类型、列宽、可空性与默认值，以及 uk_ai_cache_fingerprint 唯一约束
            List<ColumnMeta> cacheCols = readColumnMetadata(sandboxDs, "ai_cache");
            assertThat(cacheCols.stream().map(ColumnMeta::name).toList())
                    .containsExactlyElementsOf(EXPECTED_AI_CACHE_8_COLS);
            Map<String, ColumnMeta> cacheByName = indexByName(cacheCols);
            for (ColumnMeta col : cacheCols) {
                assertThat(col.nullable()).as("ai_cache." + col.name() + " 应为 NOT NULL").isFalse();
            }
            assertThat(cacheByName.get("id").typeNameUpper()).contains("BIGINT");
            assertThat(cacheByName.get("fingerprint").typeNameUpper()).contains("CHAR");
            assertThat(cacheByName.get("fingerprint").columnSize()).isEqualTo(64);
            assertThat(cacheByName.get("call_kind").typeNameUpper()).contains("CHAR");
            assertThat(cacheByName.get("call_kind").columnSize()).isEqualTo(32);
            assertThat(cacheByName.get("prompt_version").typeNameUpper()).contains("CHAR");
            assertThat(cacheByName.get("prompt_version").columnSize()).isEqualTo(32);
            assertThat(cacheByName.get("model_instance").typeNameUpper()).contains("CHAR");
            assertThat(cacheByName.get("model_instance").columnSize()).isEqualTo(64);
            assertLargeTextColumn(cacheByName.get("canonical_input_json"), "ai_cache.canonical_input_json");
            assertLargeTextColumn(cacheByName.get("response_json"), "ai_cache.response_json");
            assertThat(cacheByName.get("created_at").typeNameUpper()).containsAnyOf("TIMESTAMP", "DATETIME");
            assertThat(cacheByName.get("created_at").columnDefaultUpper()).contains("CURRENT_TIMESTAMP");

            assertThat(readTableConstraintsLower(sandboxDs, "ai_cache"))
                    .containsEntry("uk_ai_cache_fingerprint", "UNIQUE");

            // 3. 断言 ai_call_log 17 列顺序、类型、列宽、可空性与默认值，以及外键、CHECK 与新增索引
            List<ColumnMeta> logCols = readColumnMetadata(sandboxDs, "ai_call_log");
            assertThat(logCols.stream().map(ColumnMeta::name).toList())
                    .containsExactlyElementsOf(EXPECTED_AI_CALL_LOG_17_COLS);
            Map<String, ColumnMeta> logByName = indexByName(logCols);

            assertThat(logByName.get("id").nullable()).isFalse();
            assertThat(logByName.get("prompt").nullable()).isFalse();
            assertLargeTextColumn(logByName.get("prompt"), "ai_call_log.prompt");
            assertThat(logByName.get("status").nullable()).isFalse();
            assertThat(logByName.get("duration_ms").nullable()).isFalse();
            assertThat(logByName.get("duration_ms").columnDefaultUpper()).isEqualTo("0");
            assertThat(logByName.get("created_at").nullable()).isFalse();
            assertThat(logByName.get("created_at").columnDefaultUpper()).contains("CURRENT_TIMESTAMP");

            assertThat(logByName.get("call_kind").nullable()).isTrue();
            assertThat(logByName.get("call_kind").columnSize()).isEqualTo(32);
            assertThat(logByName.get("prompt_version").nullable()).isTrue();
            assertThat(logByName.get("prompt_version").columnSize()).isEqualTo(32);
            assertThat(logByName.get("fingerprint").nullable()).isTrue();
            assertThat(logByName.get("fingerprint").typeNameUpper()).contains("CHAR");
            assertThat(logByName.get("fingerprint").columnSize()).isEqualTo(64);
            assertThat(logByName.get("cache_hit").nullable()).isFalse();
            assertThat(logByName.get("cache_hit").typeNameUpper()).contains("TINYINT");
            assertThat(logByName.get("cache_hit").columnDefaultUpper()).isEqualTo("0");
            assertThat(logByName.get("execution_id").nullable()).isTrue();
            assertThat(logByName.get("execution_id").typeNameUpper()).contains("BIGINT");
            assertThat(logByName.get("instance_position").nullable()).isTrue();
            assertThat(logByName.get("instance_position").columnSize()).isEqualTo(512);

            Map<String, String> logConstraints = readTableConstraintsLower(sandboxDs, "ai_call_log");
            assertThat(logConstraints)
                    .containsEntry("fk_ai_call_log_execution", "FOREIGN KEY")
                    .containsEntry("chk_ai_call_log_framework", "CHECK");

            try (Connection conn = sandboxDs.getConnection()) {
                DatabaseMetaData meta = conn.getMetaData();
                boolean foundFk = false;
                try (ResultSet fkRs = meta.getImportedKeys(conn.getCatalog(), conn.getSchema(), "ai_call_log")) {
                    while (fkRs.next()) {
                        String fkName = fkRs.getString("FK_NAME");
                        if (fkName != null && fkName.equalsIgnoreCase("fk_ai_call_log_execution")) {
                            foundFk = true;
                            assertThat(fkRs.getString("PKTABLE_NAME")).isEqualToIgnoringCase("run_execution");
                            assertThat(fkRs.getString("PKCOLUMN_NAME")).isEqualToIgnoringCase("id");
                            assertThat(fkRs.getString("FKCOLUMN_NAME")).isEqualToIgnoringCase("execution_id");
                            assertThat(fkRs.getShort("DELETE_RULE"))
                                    .isNotEqualTo((short) DatabaseMetaData.importedKeyCascade);
                            assertThat(fkRs.getShort("UPDATE_RULE"))
                                    .isNotEqualTo((short) DatabaseMetaData.importedKeyCascade);
                        }
                    }
                }
                assertThat(foundFk).as("元数据中应存在外键 fk_ai_call_log_execution").isTrue();

                Map<String, List<String>> indexColumns = readNonUniqueIndexColumnsLower(conn, "ai_call_log");
                assertThat(indexColumns)
                        .containsEntry("idx_ai_call_log_fingerprint", List.of("fingerprint"))
                        .containsEntry("idx_ai_call_log_execution_id", List.of("execution_id"));
            }

            // 4. 在干净 H2 沙盒上运行双端共享物理约束反向核对器
            String summary = AiCallFrameworkConstraintVerification.verifyAll(sandboxDs, "H2");
            assertThat(summary).contains("H2 V12 ai_cache 与 ai_call_log 物理约束反向核对全部通过");
        }
    }

    @Test
    void cleanerUnbindsExecutionForeignKeyPreservesAiModelSeedsAndClearsAiTablesExplicitly() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false);
             Connection conn = sandbox.dataSource().getConnection()) {
            long prov1Id = insertReturningId(conn, """
                    INSERT INTO ai_provider_config (config_key, name, provider_type, enabled)
                    VALUES ('prov-clean-1', '测试通道一', 'openai', 1)
                    """);
            long prov2Id = insertReturningId(conn, """
                    INSERT INTO ai_provider_config (config_key, name, provider_type, enabled)
                    VALUES ('prov-clean-2', '测试通道二', 'anthropic', 0)
                    """);
            insertReturningId(conn, """
                    INSERT INTO ai_model_instance (instance_key, name, provider_config_id, model_id, is_default, enabled)
                    VALUES ('inst-clean-1', '实例一', %d, 'gpt-4o', 1, 1)
                    """.formatted(prov1Id));
            insertReturningId(conn, """
                    INSERT INTO ai_model_instance (instance_key, name, provider_config_id, model_id, is_default, enabled)
                    VALUES ('inst-clean-2', '实例二', %d, 'claude-sonnet', 0, 1)
                    """.formatted(prov2Id));

            long typeDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/ai_clean/item', 'STATIC')");
            long verId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, version_no, category, name, sentence, language_version,
                        finalized_at, upgrade_reason, deprecated
                    ) VALUES (
                        %d, 'FINAL', 1, 'COMPOSITE', '清理测试项', '句。', '9.18',
                        '2026-12-24 10:00:00', 'SELF', 0
                    )
                    """.formatted(typeDefId));
            insertReturningId(conn,
                    "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            long execId = insertReturningId(conn, """
                    INSERT INTO run_execution (ident, stage_ident, entry_version_id, status)
                    VALUES ('r01', 's1', %d, 'RUNNING')
                    """.formatted(verId));

            String fp = "d".repeat(64);
            insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES (
                        '%s', '抽取', 'v1', 'inst-clean-1', '{"materials":["清理原文"]}', '{"found":false,"result":"没有"}'
                    )
                    """.formatted(fp));
            // ai_call_log 通过 fk_ai_call_log_execution 引用 run_execution
            insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status,
                        call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                    ) VALUES (
                        'inst-clean-1', 'openai', 'gpt-4o', '[baton-prompt/v1] 抽取\\n{}',
                        '{"found":false,"result":"没有"}', 'SUCCESS',
                        '抽取', 'v1', '%s', 0, %d, 'inst/s1[r01]/title'
                    )
                    """.formatted(fp, execId));
            insertReturningId(conn, """
                    INSERT INTO ai_call_log (
                        instance_key, provider_type, model_id, prompt, reply, status
                    ) VALUES ('inst-clean-1', 'openai', 'gpt-4o', '直调提示词', '直调回复', 'SUCCESS')
                    """);

            // 第一阶段：clearAllTypeTables 无外键冲突清空 ai_call_log、ai_cache 与全部运行/类型表，同时完整保留模型通道与实例种子
            TypeLibraryTestCleaner.clearAllTypeTables(conn);

            for (String clearedTable : List.of(
                    "ai_call_log", "ai_cache",
                    "run_value_source", "run_field_value", "run_field_state",
                    "run_problem_step", "run_problem_material", "run_problem",
                    "run_instance_material", "run_instance", "run_material_doc",
                    "run_plan", "run_execution", "run_ident",
                    "type_version", "type_design", "type_def")) {
                assertThat(countRowsOnConn(conn, clearedTable))
                        .as("clearAllTypeTables 后表 " + clearedTable + " 应为 0 行")
                        .isZero();
            }
            assertThat(countRowsOnConn(conn, "ai_provider_config"))
                    .as("clearAllTypeTables 必须保留 ai_provider_config 种子不被擦除")
                    .isEqualTo(2L);
            assertThat(countRowsOnConn(conn, "ai_model_instance"))
                    .as("clearAllTypeTables 必须保留 ai_model_instance 种子不被擦除")
                    .isEqualTo(2L);

            // 第二阶段：再次写入 ai_cache 与 ai_call_log 后，clearAiModelTablesIfPresent 按外键逆序将四张 AI 表全部清空至 0 行
            insertReturningId(conn, """
                    INSERT INTO ai_cache (
                        fingerprint, call_kind, prompt_version, model_instance, canonical_input_json, response_json
                    ) VALUES (
                        '%s', '抽取', 'v1', 'inst-clean-2', '{"materials":["二次原文"]}', '{"found":false,"result":"没有"}'
                    )
                    """.formatted("e".repeat(64)));
            insertReturningId(conn, """
                    INSERT INTO ai_call_log (instance_key, provider_type, model_id, prompt, status)
                    VALUES ('inst-clean-2', 'anthropic', 'claude-sonnet', '二次直调', 'FAILED')
                    """);

            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);

            for (String aiTable : List.of(
                    "ai_call_log", "ai_cache", "ai_model_instance", "ai_provider_config")) {
                assertThat(countRowsOnConn(conn, aiTable))
                        .as("clearAiModelTablesIfPresent 后表 " + aiTable + " 应彻底清空为 0 行")
                        .isZero();
            }
        }
    }

    @Test
    void v1OriginalNineColumnDirectCallInsertRemainsZeroChangeCompatibleWithDefaultCacheHitZero() {
        // 1. 原生 SQL 仅按 V1 原始 9 个写入列插入（完全省略 V12 全部 6 个新增列）
        jdbcTemplate.update("""
                INSERT INTO ai_call_log
                    (request_id, instance_key, provider_type, model_id, prompt, reply, status, error_message, duration_ms)
                VALUES
                    (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                "req-v1-raw-01",
                "agy-gemini-4-carbon-high",
                "agy-cli",
                "gemini-4-carbon-high",
                "原始9列直调测试提示词",
                "原始9列直调测试回复",
                "SUCCESS",
                null,
                35L
        );

        Map<String, Object> rawRow = jdbcTemplate.queryForMap("""
                SELECT call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                FROM ai_call_log
                WHERE request_id = 'req-v1-raw-01'
                """);
        assertThat(rawRow.get("call_kind")).isNull();
        assertThat(rawRow.get("prompt_version")).isNull();
        assertThat(rawRow.get("fingerprint")).isNull();
        assertThat(((Number) rawRow.get("cache_hit")).intValue()).isZero();
        assertThat(rawRow.get("execution_id")).isNull();
        assertThat(rawRow.get("instance_position")).isNull();

        // 2. 既有业务层 AiCallLogRepository 零改动写入、统计、摘要列表与详情查询兼容核对
        Long repoLogId = aiCallLogRepository.insert(new AiCallLogEntity(
                null,
                "req-v1-repo-02",
                "agy-gemini-4-carbon-high",
                "agy-cli",
                "gemini-4-carbon-high",
                "Repository零改动直调提示词",
                "Repository零改动直调回复",
                "SUCCESS",
                null,
                42L,
                null
        ));
        assertThat(repoLogId).isPositive();

        Map<String, Object> repoRow = jdbcTemplate.queryForMap("""
                SELECT call_kind, prompt_version, fingerprint, cache_hit, execution_id, instance_position
                FROM ai_call_log
                WHERE id = ?
                """, repoLogId);
        assertThat(repoRow.get("call_kind")).isNull();
        assertThat(repoRow.get("prompt_version")).isNull();
        assertThat(repoRow.get("fingerprint")).isNull();
        assertThat(((Number) repoRow.get("cache_hit")).intValue()).isZero();
        assertThat(repoRow.get("execution_id")).isNull();
        assertThat(repoRow.get("instance_position")).isNull();

        assertThat(aiCallLogRepository.count("SUCCESS", "agy-gemini-4-carbon-high")).isEqualTo(2L);
        assertThat(aiCallLogRepository.findSummaries("SUCCESS", "agy-gemini-4-carbon-high", 10, 0)).hasSize(2);
        AiCallLogEntity loaded = aiCallLogRepository.findById(repoLogId).orElseThrow();
        assertThat(loaded.requestId()).isEqualTo("req-v1-repo-02");
        assertThat(loaded.prompt()).isEqualTo("Repository零改动直调提示词");
        assertThat(loaded.reply()).isEqualTo("Repository零改动直调回复");
    }

    private record ColumnMeta(
            int ordinal,
            String name,
            String typeNameUpper,
            int columnSize,
            boolean nullable,
            String columnDefaultUpper
    ) {
    }

    private static void assertLargeTextColumn(ColumnMeta col, String label) {
        if ("CHARACTER VARYING".equals(col.typeNameUpper()) || "VARCHAR".equals(col.typeNameUpper())) {
            assertThat(col.columnSize())
                    .as(label + " LONGTEXT 在 H2 MODE=MySQL 下的最大长度应不小于 1_000_000_000")
                    .isGreaterThanOrEqualTo(1_000_000_000);
        } else {
            assertThat(col.typeNameUpper())
                    .as(label + " 列类型应为 LONGTEXT / CLOB")
                    .containsAnyOf("LONGTEXT", "CLOB", "CHARACTER LARGE OBJECT");
        }
    }

    private static List<ColumnMeta> readColumnMetadata(DataSource ds, String tableName) throws SQLException {
        List<ColumnMeta> cols = new ArrayList<>();
        try (Connection conn = ds.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), null, null)) {
                while (rs.next()) {
                    String tbl = rs.getString("TABLE_NAME");
                    if (tbl != null && tbl.equalsIgnoreCase(tableName)) {
                        String col = rs.getString("COLUMN_NAME");
                        int ordinal = rs.getInt("ORDINAL_POSITION");
                        String typeName = rs.getString("TYPE_NAME");
                        int colSize = rs.getInt("COLUMN_SIZE");
                        int nullableFlag = rs.getInt("NULLABLE");
                        String defVal = rs.getString("COLUMN_DEF");
                        if (col != null) {
                            cols.add(new ColumnMeta(
                                    ordinal,
                                    col.toLowerCase(Locale.ROOT),
                                    typeName == null ? "" : typeName.toUpperCase(Locale.ROOT),
                                    colSize,
                                    nullableFlag != DatabaseMetaData.columnNoNulls,
                                    defVal == null ? "" : defVal.trim().toUpperCase(Locale.ROOT)
                            ));
                        }
                    }
                }
            }
        }
        cols.sort(Comparator.comparingInt(ColumnMeta::ordinal));
        for (int i = 0; i < cols.size(); i++) {
            assertThat(cols.get(i).ordinal())
                    .as(tableName + " 列 ORDINAL_POSITION 必须从 1 连续递增")
                    .isEqualTo(i + 1);
        }
        return cols;
    }

    private static Map<String, ColumnMeta> indexByName(List<ColumnMeta> cols) {
        Map<String, ColumnMeta> map = new LinkedHashMap<>();
        for (ColumnMeta col : cols) {
            map.put(col.name(), col);
        }
        return map;
    }

    private static Map<String, String> readTableConstraintsLower(DataSource ds, String tableName) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT constraint_name, constraint_type FROM information_schema.table_constraints "
                             + "WHERE LOWER(table_name) = '" + tableName.toLowerCase(Locale.ROOT) + "'")) {
            while (rs.next()) {
                String name = rs.getString(1);
                String type = rs.getString(2);
                if (name != null && type != null) {
                    out.put(name.toLowerCase(Locale.ROOT), type.toUpperCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    private static Map<String, List<String>> readNonUniqueIndexColumnsLower(Connection conn, String tableName)
            throws SQLException {
        record IndexCol(int ordinal, String colName) {
        }
        Map<String, List<IndexCol>> raw = new LinkedHashMap<>();
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getIndexInfo(conn.getCatalog(), conn.getSchema(), tableName, false, false)) {
            while (rs.next()) {
                boolean nonUnique = rs.getBoolean("NON_UNIQUE");
                String idxName = rs.getString("INDEX_NAME");
                String colName = rs.getString("COLUMN_NAME");
                int pos = rs.getInt("ORDINAL_POSITION");
                if (nonUnique && idxName != null && colName != null) {
                    raw.computeIfAbsent(idxName.toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                            .add(new IndexCol(pos, colName.toLowerCase(Locale.ROOT)));
                }
            }
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<IndexCol>> entry : raw.entrySet()) {
            entry.getValue().sort(Comparator.comparingInt(IndexCol::ordinal));
            Set<String> cols = new LinkedHashSet<>();
            for (IndexCol ic : entry.getValue()) {
                cols.add(ic.colName());
            }
            out.put(entry.getKey(), List.copyOf(cols));
        }
        return out;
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
        try (InputStream in = AiCallFrameworkMigrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as("类路径资源应存在: " + path).isNotNull();
            return in.readAllBytes();
        }
    }

    private static String extractReadmeStep45SqlBlock(String readme) {
        String sectionAnchor = "### 8. 运行底座（计划 4.1–4.6）";
        int sectionPos = readme.indexOf(sectionAnchor);
        assertThat(sectionPos).as("README 应包含第三节第 8 小节").isGreaterThanOrEqualTo(0);

        String subSectionAnchor = "#### （二）阶段 4 运行表精确 DDL";
        int subSectionPos = readme.indexOf(subSectionAnchor, sectionPos);
        assertThat(subSectionPos).as("README 应包含三、8（二）小节").isGreaterThan(sectionPos);

        String stepAnchor = "4. **步骤 `4.5` 建表与扩展：`ai_cache` 及 `ai_call_log` 新增列**";
        int anchorPos = readme.indexOf(stepAnchor, subSectionPos);
        assertThat(anchorPos).as("README 应包含三、8（二）第 4 条步骤 4.5 建表小节").isGreaterThan(subSectionPos);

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
