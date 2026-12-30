package me.mzj.baton.lang.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.CaseRunner.CaseRunResult;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import me.mzj.baton.lang.cases.TypeLibrarySchemaRunner;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.unit.RunAnnotationConstraintVerification;
import me.mzj.baton.typelibrary.ConcurrentDraftReadVerifier;
import me.mzj.baton.typelibrary.ConcurrentFinalizeCascadeVerifier;
import me.mzj.baton.typelibrary.TypeLibraryApiException;
import me.mzj.baton.typelibrary.TypeLibraryReadCrossVerifier;
import me.mzj.baton.typelibrary.TypeLibraryReadCrossVerifier.HttpLikeResponse;
import me.mzj.baton.typelibrary.TypeLibraryReadCrossVerifier.VerificationCounts;
import me.mzj.baton.typelibrary.TypeLibraryService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 真实临时 MySQL 库上的存储与约束核对测试（{@code @Tag("mysql")}，默认在 {@code mvn test} 中排除）：
 * <ul>
 *   <li>数据源通过 {@code -Dbaton.mysql.test.url} 或 {@code BATON_MYSQL_TEST_URL} 指定；</li>
 *   <li>白名单护栏：目标库名必须以 {@code baton_check_} 开头，防止误连或清空正式库；</li>
 *   <li>与 H2 共用同一条 {@link CaseRunner} 路径跑全量 {@code TC-DB}、{@code TC-V-DRAFT}、{@code TC-V-FINAL}、{@code TC-V-CASCADE}（含类型库后状态核对，每个用例前清空 {@code type_*} 表并按预置规则重建）；</li>
 *   <li>在真实 MySQL 上执行与 H2 完全相同的 {@link ConstraintReverseVerification} 反向约束与抗冲突值注入核对。</li>
 * </ul>
 */
@Tag("mysql")
public class MySqlTypeCatalogTest {

    private static final Pattern MYSQL_DB_NAME_PATTERN = Pattern.compile(
            "^jdbc:mysql://[^/]+/([^?;#/]+)(?:[?;#].*)?$"
    );

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlTemporarySchema() throws SQLException {
        CheckMySqlContext ctx = initSharedCheckMySqlSchema("MySqlTypeCatalogTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    public record CheckMySqlContext(DataSource dataSource, String dbName) {
    }

    public static CheckMySqlContext initSharedCheckMySqlSchema(String callerTag) throws SQLException {
        String url = resolveConfig("baton.mysql.test.url", "BATON_MYSQL_TEST_URL", null);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                    "运行 @Tag(\"mysql\") 测试必须通过 -Dbaton.mysql.test.url 或 BATON_MYSQL_TEST_URL 指定临时库 URL"
            );
        }
        String dbName = extractAndValidateCheckDbName(url);
        String username = resolveConfig("baton.mysql.test.username", "BATON_MYSQL_TEST_USERNAME", "root");
        String password = resolveConfig("baton.mysql.test.password", "BATON_MYSQL_TEST_PASSWORD", "");

        DataSource ds = new SimpleMySqlDataSource(url, username, password);
        MySqlStrictModeChecker.verifyIfMySql(ds);
        try (Connection conn = ds.getConnection()) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT VERSION()")) {
                if (rs.next()) {
                    System.out.printf("[%s] 已连接临时库 %s (MySQL %s)%n",
                            callerTag, dbName, rs.getString(1));
                }
            }
            dropExistingTypeAndRunTablesIfPresent(conn);
            TypeLibrarySchemaRunner.executeV1V5V7V8V9V10V11V12V13AndV14Schema(conn);
        }
        return new CheckMySqlContext(ds, dbName);
    }

    public static String extractAndValidateCheckDbName(String jdbcUrl) {
        if (jdbcUrl == null) {
            throw new IllegalArgumentException("MySQL 测试 JDBC URL 不能为空");
        }
        Matcher m = MYSQL_DB_NAME_PATTERN.matcher(jdbcUrl.trim());
        if (!m.matches()) {
            throw new IllegalArgumentException("无法从 JDBC URL 解析 MySQL 库名: " + jdbcUrl);
        }
        String dbName = m.group(1);
        if (!dbName.startsWith("baton_check_") || dbName.length() <= "baton_check_".length()) {
            throw new IllegalArgumentException(
                    "安全护栏拦截：MySQL 测试库名必须以 baton_check_ 开头且带后缀，实际为: " + dbName
            );
        }
        return dbName;
    }

    @Test
    void tcDbAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        DbCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-DB");
    }

    /**
     * 设计与草稿五种操作（计划 2.3）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVDraftAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-DRAFT");
    }

    /**
     * 定稿、标为不再推荐与删除版本（计划 2.4）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVFinalAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-FINAL");
    }

    /**
     * 级联升级与预演（计划 2.5）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVCascadeAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-CASCADE");
    }

    /**
     * 导入与导出（计划 2.7）：与 H2 走同一条 CaseRunner 路径（含运行器的类型库后状态核对），只换数据库。
     */
    @Test
    void tcVIoAllCasesPassOnRealMySqlViaSharedCaseRunner() throws Exception {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        runGroupOnMySql(builder, "TC-V-IO");
    }

    private static void runGroupOnMySql(CapabilityRegistry.Builder builder, String group) throws Exception {
        runGroupOnMySql(builder, group, targetDbName, "MySqlTypeCatalogTest");
    }

    public static void runGroupOnMySql(
            CapabilityRegistry.Builder builder,
            String group,
            String dbName,
            String callerTag
    ) throws Exception {
        CaseRunner runner = new CaseRunner(builder.build());

        CaseGroupFile cases;
        try (InputStream in = MySqlTypeCatalogTest.class.getResourceAsStream("/lang/" + group + ".json")) {
            assertThat(in).isNotNull();
            cases = CaseFileReader.read(in);
        }

        Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
        for (CaseGroupFile.CaseItem item : cases.cases()) {
            byId.put(item.id(), item);
        }

        List<CaseRunResult> failures = new ArrayList<>();
        int passed = 0;
        for (CaseGroupFile.CaseItem item : cases.cases()) {
            CaseRunResult result = runner.runCase(item, byId);
            if (result.passed()) {
                passed++;
            } else {
                failures.add(result);
            }
        }

        if (!failures.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("MySQL (").append(dbName).append(") 上 ").append(group).append(" 共有 ")
                    .append(failures.size()).append('/').append(cases.cases().size())
                    .append(" 个用例未通过:\n");
            for (CaseRunResult f : failures) {
                sb.append("  - [").append(f.caseId()).append("] ").append(f.title())
                        .append(" => ").append(f.failureReason()).append('\n');
            }
            fail(sb.toString());
        }

        assertThat(passed).isEqualTo(cases.cases().size());
        System.out.printf("[%s] %s 在 MySQL (%s) 上运行完成：%d 个通过，0 个失败%n",
                callerTag, group, dbName, passed);
    }

    @Test
    void reverseConstraintTestsRejectNonWhitelistedConstraintsAndResistValueCollisionOnRealMySql() throws Exception {
        String summary = ConstraintReverseVerification.verifyAll(mysqlDataSource, "MySQL");
        assertThat(summary).contains("MySQL 反向约束核对全部通过");
        System.out.println("[MySqlTypeCatalogTest] " + summary);
    }

    @Test
    void v14RunAnnotationPhysicalConstraintsMatchH2OnRealMySqlInnoDb() throws Exception {
        String summary = RunAnnotationConstraintVerification.verifyAll(
                mysqlDataSource,
                "MySQL (" + targetDbName + ")"
        );
        assertThat(summary).contains("V14 run_annotation 物理约束反向核对全部通过");
        System.out.println("[MySqlTypeCatalogTest] " + summary);
    }

    @Test
    void strictModeCheckerAcceptsStrictMySqlAndRejectsNonStrictSessionOnRealMySql() throws Exception {
        MySqlStrictModeChecker.verifyIfMySql(mysqlDataSource);
        try (Connection conn = mysqlDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("SET SESSION sql_mode = 'NO_ENGINE_SUBSTITUTION'");
            assertThatThrownBy(() -> MySqlStrictModeChecker.verifyIfMySql(conn))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("STRICT_TRANS_TABLES")
                    .hasMessageContaining("STRICT_ALL_TABLES");
        }
    }

    @Test
    void concurrentFinalizeCascadingSameExternalTypeMatchesSequentialOnRealMySql() throws Exception {
        TypeLibraryService service = new TypeLibraryService(mysqlDataSource);
        String summary = ConcurrentFinalizeCascadeVerifier.verifyRounds(
                mysqlDataSource,
                designName -> service.finalizeDesign(("{\"design\":\"" + designName + "\"}")
                        .getBytes(StandardCharsets.UTF_8)),
                10,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlTypeCatalogTest] " + summary);
        assertThat(summary).contains("零约束冲突且与顺序执行结果完全一致");
    }

    @Test
    void concurrentSaveDraftAndGetDesignDetailNeverObservesTornDraftOnRealMySql() throws Exception {
        TypeLibraryService service = new TypeLibraryService(mysqlDataSource);
        ConcurrentDraftReadVerifier.ReadStats stats = ConcurrentDraftReadVerifier.verify(
                mysqlDataSource,
                bodyJson -> service.saveDraft(bodyJson.getBytes(StandardCharsets.UTF_8)),
                service::getDesignDetail,
                200,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlTypeCatalogTest] " + stats.summary("MySQL(" + targetDbName + ")", 200));
        assertThat(stats.failedReads()).isZero();
    }

    @Test
    void readOnlyTypeListAndDetailMatchIndependentAfterScanAcrossAllTcVCasesOnRealMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TypeLibraryService service = new TypeLibraryService(mysqlDataSource);
        TypeLibraryReadCrossVerifier.ReadClient client = new TypeLibraryReadCrossVerifier.ReadClient() {
            @Override
            public JsonNode getTypes() {
                return service.listTypes();
            }

            @Override
            public JsonNode getTypeDetail(String name, String view) {
                return service.getTypeDetail(name, view);
            }

            @Override
            public HttpLikeResponse previewDesign(String designName) throws Exception {
                ObjectNode body = mapper.createObjectNode();
                body.put("design", designName);
                try {
                    ObjectNode ok = service.previewDesign(mapper.writeValueAsBytes(body));
                    return new HttpLikeResponse(200, ok);
                } catch (TypeLibraryApiException ex) {
                    ObjectNode err = mapper.createObjectNode();
                    err.put("error", ex.errorCode());
                    err.put("message", ex.getMessage());
                    return new HttpLikeResponse(ex.status().value(), err);
                }
            }
        };

        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        LibraryCapabilities.registerAll(builder, MySqlTypeCatalogTest::openCleanMySqlSession);
        CaseRunner runner = new CaseRunner(builder.build());

        VerificationCounts totalCounts = VerificationCounts.zero();
        List<String> failures = new ArrayList<>();
        int totalCases = 0;

        for (String group : List.of("TC-V-DRAFT", "TC-V-FINAL", "TC-V-CASCADE", "TC-V-IO")) {
            CaseGroupFile cases;
            try (InputStream in = MySqlTypeCatalogTest.class.getResourceAsStream("/lang/" + group + ".json")) {
                assertThat(in).isNotNull();
                cases = CaseFileReader.read(in);
            }
            Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
            for (CaseGroupFile.CaseItem item : cases.cases()) {
                byId.put(item.id(), item);
            }
            for (CaseGroupFile.CaseItem item : cases.cases()) {
                totalCases++;
                CaseRunResult runRes = runner.runCase(item, byId);
                assertThat(runRes.passed()).as(item.id() + ": " + runRes.failureReason()).isTrue();
                JsonNode after = LibraryStateExporter.read(mysqlDataSource);
                VerificationCounts c = TypeLibraryReadCrossVerifier.verifyAfterState(
                        item.id(), after, client, failures);
                totalCounts = totalCounts.plus(c);
            }
        }

        if (!failures.isEmpty()) {
            fail("MySQL (" + targetDbName + ") 2.8 只读交叉核对失败 " + failures.size() + " 项:\n"
                    + String.join("\n---\n", failures.subList(0, Math.min(5, failures.size()))));
        }
        assertThat(totalCounts.getTypesCalls()).isEqualTo(totalCases);
        System.out.printf(
                "[MySqlTypeCatalogTest] 2.8 只读交叉比对在 MySQL (%s) 上完成：用例=%d, GET /types=%d, 静态类型=%d, "
                        + "GET /types/detail=%d, 非空设计预演比对=%d(含 STORAGE_CONFLICT=%d, 空设计跳过=%d)%n",
                targetDbName, totalCases,
                totalCounts.getTypesCalls(), totalCounts.staticTypesChecked(),
                totalCounts.getTypeDetailCalls(), totalCounts.openDesignsPreviewCompared(),
                totalCounts.storageConflictPreviewsVerified(), totalCounts.emptyOpenDesignsSkipped()
        );
    }

    @Test
    void readOnlyTypeDetailBuiltinsOutdatedVerbatimFinalizedAtAndErrorContractsPassOnRealMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (DbCapabilities.SandboxSession ignored = openCleanMySqlSession(true)) {
            TypeLibraryService service = new TypeLibraryService(mysqlDataSource);

            // 1. 14 个内置类型（7 值类型 + 7 复合类型）
            for (var vt : BuiltinTypes.packageDef().valueTypes()) {
                ObjectNode d = service.getTypeDetail(vt.identifier().format(), null);
                assertThat(d.path("builtin_kind").asText()).isEqualTo("值类型");
            }
            for (var ct : BuiltinTypes.packageDef().types()) {
                ObjectNode d = service.getTypeDetail(ct.identifier().format(), null);
                assertThat(d.path("builtin_kind").asText()).isEqualTo("复合类型");
                assertThat(d.path("sentence_display").asText()).isNotBlank();
            }

            // 2. 落后标记、草稿定义句容错与 MySQL DATETIME 原样输出（不同 JVM 默认时区下不换算）
            String seedJson = """
                    {
                      "finalized": [
                        {
                          "identifier": "def/m/base",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "底一",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                          ]
                        },
                        {
                          "identifier": "def/m/base",
                          "version": 2,
                          "upgrade_reason": "自身修改",
                          "deprecated": true,
                          "name": "底二",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                          ]
                        },
                        {
                          "identifier": "def/m/up",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "上层",
                          "sentence": "{b}。",
                          "fields": [
                            { "identifier": "b", "name": "底", "quantity": "必填", "type": "def/m/base@1" }
                          ]
                        }
                      ],
                      "designs": [
                        {
                          "name": "草稿句法容错",
                          "types": [
                            {
                              "identifier": "def/m/broken",
                              "name": "坏句草稿",
                              "sentence": "{v}与{missing}。",
                              "fields": [
                                { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/m/base@2" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """;
            LibraryStateSeeder.seed(mysqlDataSource, mapper.readTree(seedJson));

            try (Connection conn = mysqlDataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE type_version SET finalized_at = '2026-05-06 07:08:09' "
                        + "WHERE version_no = 1 AND type_id = (SELECT id FROM type_def WHERE full_name = 'def/m/base')");
            }

            TimeZone origTz = TimeZone.getDefault();
            try {
                for (String tzId : List.of("UTC", "Asia/Shanghai", "America/Los_Angeles")) {
                    TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                    assertThat(service.listVersions("def/m/base").path("versions").get(0)
                            .path("finalized_at").asText()).isEqualTo("2026-05-06T07:08:09");
                    assertThat(service.getTypeDetail("def/m/base@1", null).path("selected")
                            .path("finalized_at").asText()).isEqualTo("2026-05-06T07:08:09");
                }
            } finally {
                TimeZone.setDefault(origTz);
            }

            ObjectNode brokenDetail = service.getTypeDetail("def/m/broken", null);
            assertThat(brokenDetail.path("sentence_display_error").asText()).isEqualTo("SLOT_UNKNOWN");

            // 3. 错误码分支
            assertThatThrownBy(() -> service.getTypeDetail("{dyn}", null))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("TYPE_INVALID");
            assertThatThrownBy(() -> service.getTypeDetail("def/core/text", "draft"))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("TYPE_BUILTIN");
            assertThatThrownBy(() -> service.getTypeDetail("def/m/base@1", "draft"))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("FORMAT_VALUE_INVALID");
            assertThatThrownBy(() -> service.getTypeDetail("def/m/up", "draft"))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("DRAFT_NOT_FOUND");
            assertThatThrownBy(() -> service.getTypeDetail("def/m/base@9", null))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("VERSION_NOT_FOUND");
            assertThatThrownBy(() -> service.getTypeDetail("def/m/none", null))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("TYPE_NOT_FOUND");
        }
    }

    @Test
    void verifyDraftCreateAndSaveRollBackCleanlyAndCatchStorageConflictOnRealMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (var ignored = openCleanMySqlSession(true)) {
            String seedJson = """
                    {
                      "finalized": [
                        {
                          "identifier": "def/m/base",
                          "version": 1,
                          "upgrade_reason": "自身修改",
                          "name": "底座",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                          ]
                        }
                      ],
                      "designs": [
                        {
                          "name": "MySQL核验设计",
                          "status": "进行中",
                          "types": [
                            {
                              "identifier": "def/m/draft_one",
                              "name": "已有草稿",
                              "sentence": "{v}。",
                              "fields": [
                                { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "原说明" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """;
            JsonNode before = LibraryStateSeeder.seed(mysqlDataSource, mapper.readTree(seedJson));
            TypeLibraryService service = new TypeLibraryService(mysqlDataSource);

            // 1) create from latest finalized
            ObjectNode createBaseBody = service.verifyDraft(
                    "{\"mode\":\"create\",\"design\":\"MySQL核验设计\",\"identifier\":\"def/m/base\"}"
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(createBaseBody.has("saved_canonical_text")).isFalse();
            assertThat(createBaseBody.path("check_result").path("passed").asBoolean()).isTrue();
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    before, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            // 2) create brand-new entry (verifying type_def auto-increment row rolls back too)
            ObjectNode createNewBody = service.verifyDraft("""
                    {
                      "mode": "create",
                      "design": "MySQL核验设计",
                      "entry": {
                        "identifier": "def/m/new_item",
                        "name": "新项",
                        "sentence": "{b}。",
                        "fields": [
                          { "identifier": "b", "name": "底座", "quantity": "必填", "type": "def/m/base@1" }
                        ]
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8));
            assertThat(createNewBody.path("canonical_text").asText()).contains("def/m/new_item");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    before, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            // 3) save existing draft
            ObjectNode saveBody = service.verifyDraft("""
                    {
                      "mode": "save",
                      "design": "MySQL核验设计",
                      "entry": {
                        "identifier": "def/m/draft_one",
                        "name": "修改后草稿",
                        "sentence": "{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "新说明" }
                        ]
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8));
            assertThat(saveBody.path("saved_canonical_text").asText()).contains("已有草稿");
            assertThat(saveBody.path("canonical_text").asText()).contains("修改后草稿");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    before, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            // 4) MySQL 真实列宽超限触发 STORAGE_CONFLICT 并回滚
            String over128 = "超".repeat(129);
            String tooLongReq = "{\"mode\":\"save\",\"design\":\"MySQL核验设计\",\"entry\":{\"identifier\":\"def/m/draft_one\",\"name\":\""
                    + over128 + "\",\"sentence\":\"{v}。\",\"fields\":[{\"identifier\":\"v\",\"name\":\"值\",\"quantity\":\"必填\",\"type\":\"def/core/text\"}]}}";
            assertThatThrownBy(() -> service.verifyDraft(tooLongReq.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("STORAGE_CONFLICT");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    before, LibraryStateExporter.read(mysqlDataSource))).isTrue();
        }
    }

    @Test
    void optimisticConcurrencyOnSaveDeleteAndAbandonWorksOnRealMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (var ignored = openCleanMySqlSession(true)) {
            String seedJson = """
                    {
                      "designs": [
                        {
                          "name": "MySQL防覆盖设计",
                          "status": "进行中",
                          "types": [
                            {
                              "identifier": "def/m/d1",
                              "name": "草稿一",
                              "sentence": "{v}。",
                              "fields": [
                                { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "一" }
                              ]
                            },
                            {
                              "identifier": "def/m/d2",
                              "name": "草稿二",
                              "sentence": "{v}。",
                              "fields": [
                                { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """;
            LibraryStateSeeder.seed(mysqlDataSource, mapper.readTree(seedJson));
            TypeLibraryService service = new TypeLibraryService(mysqlDataSource);

            String d1Base = service.getTypeDetail("def/m/d1", "draft").get("canonical_text").textValue();

            // 1) 保存草稿：expected_text 一致 → 成功，读回 canonical_text 逐字相等；旧 expected_text → 409 DRAFT_CHANGED
            ObjectNode newD1Entry = mapper.readValue("""
                    {
                      "identifier": "def/m/d1",
                      "name": "草稿一改",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "一改" }
                      ]
                    }
                    """, ObjectNode.class);
            String verifiedNewD1 = service.verifyDraft(mapper.writeValueAsBytes(
                    mapper.createObjectNode()
                            .put("mode", "save")
                            .put("design", "MySQL防覆盖设计")
                            .set("entry", newD1Entry)))
                    .get("canonical_text").textValue();

            ObjectNode okSave = mapper.createObjectNode();
            okSave.put("design", "MySQL防覆盖设计");
            okSave.set("entry", newD1Entry);
            okSave.put("expected_text", d1Base);
            service.saveDraft(mapper.writeValueAsBytes(okSave));

            String readBackD1 = service.getTypeDetail("def/m/d1", "draft").get("canonical_text").textValue();
            assertThat(readBackD1).isEqualTo(verifiedNewD1);

            JsonNode afterSaveState = LibraryStateExporter.read(mysqlDataSource);
            ObjectNode staleSave = okSave.deepCopy();
            ((ObjectNode) staleSave.get("entry")).put("name", "试图覆盖");
            assertThatThrownBy(() -> service.saveDraft(mapper.writeValueAsBytes(staleSave)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("DRAFT_CHANGED");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    afterSaveState, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            // 2) 删除草稿：旧 expected_text → 409 DRAFT_CHANGED；最新 readBackD1 → 200 成功
            ObjectNode badDel = mapper.createObjectNode()
                    .put("design", "MySQL防覆盖设计")
                    .put("identifier", "def/m/d1")
                    .put("expected_text", d1Base);
            assertThatThrownBy(() -> service.deleteDraft(mapper.writeValueAsBytes(badDel)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("DRAFT_CHANGED");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    afterSaveState, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            ObjectNode okDel = mapper.createObjectNode()
                    .put("design", "MySQL防覆盖设计")
                    .put("identifier", "def/m/d1")
                    .put("expected_text", readBackD1);
            service.deleteDraft(mapper.writeValueAsBytes(okDel));

            // 3) 放弃设计：旧草稿清单 ["def/m/d1", "def/m/d2"] → 409 DESIGN_CHANGED；当前 ["def/m/d2"] → 200 成功
            JsonNode afterDelState = LibraryStateExporter.read(mysqlDataSource);
            ObjectNode badAbandon = mapper.createObjectNode().put("design", "MySQL防覆盖设计");
            badAbandon.putArray("expected_drafts").add("def/m/d1").add("def/m/d2");
            assertThatThrownBy(() -> service.abandonDesign(mapper.writeValueAsBytes(badAbandon)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("DESIGN_CHANGED");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    afterDelState, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            ObjectNode okAbandon = mapper.createObjectNode().put("design", "MySQL防覆盖设计");
            okAbandon.putArray("expected_drafts").add("def/m/d2");
            ObjectNode abandonRes = service.abandonDesign(mapper.writeValueAsBytes(okAbandon));
            assertThat(abandonRes.path("status").asText()).isEqualTo("已放弃");
        }
    }

    @Test
    void previewIncludeConceptsAndFinalizeExpectedGuardOnMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (var ignored = openCleanMySqlSession(true)) {
            String seedJson = """
                    {
                      "finalized": [
                        {
                          "identifier": "def/m9b/ext",
                          "version": 1,
                          "name": "MySQL外部",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "一" }
                          ]
                        },
                        {
                          "identifier": "def/m9b/low",
                          "version": 1,
                          "name": "MySQL底层",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "底一" }
                          ]
                        },
                        {
                          "identifier": "def/m9b/up",
                          "version": 1,
                          "name": "MySQL上层",
                          "sentence": "{l}。",
                          "fields": [
                            { "identifier": "l", "name": "底", "quantity": "必填", "type": "def/m9b/low@1" }
                          ]
                        }
                      ],
                      "designs": [
                        {
                          "name": "MySQL定稿依据设计",
                          "status": "进行中",
                          "types": [
                            {
                              "identifier": "def/m9b/low",
                              "name": "MySQL底层二",
                              "sentence": "{v}。",
                              "fields": [
                                { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "底二" }
                              ]
                            },
                            {
                              "identifier": "def/m9b/dyn_wrap",
                              "name": "MySQL动态复合",
                              "sentence": "{spec} {dyn}。",
                              "fields": [
                                { "identifier": "spec", "name": "规格", "quantity": "必填", "type": "def/core/value_type_def", "description": "值类型定义说明" },
                                { "identifier": "dyn", "name": "动态项", "quantity": "必填", "type": "{spec}", "description": "动态项说明" }
                              ]
                            }
                          ]
                        },
                        {
                          "name": "MySQL旁路草稿设计",
                          "status": "进行中"
                        }
                      ]
                    }
                    """;
            LibraryStateSeeder.seed(mysqlDataSource, mapper.readTree(seedJson));
            TypeLibraryService service = new TypeLibraryService(mysqlDataSource);

            // 1. include_concepts 预演返回各概念详情与动态字段“运行时核验”
            ObjectNode prev = service.previewDesign(
                    "{\"design\":\"MySQL定稿依据设计\",\"include_concepts\":true}"
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(prev.path("finalized").asBoolean()).isTrue();
            assertThat(prev.path("concepts")).hasSize(2);
            JsonNode dynField = prev.path("concepts").get(1).path("dynamic_fields").get(0);
            assertThat(dynField.path("runtime_check").asBoolean()).isTrue();
            assertThat(dynField.path("kind_label").asText()).isEqualTo("值类型定义");

            // 构造 expected
            var expectedArr = mapper.createArrayNode();
            for (JsonNode c : prev.path("concepts")) {
                expectedArr.add(mapper.createObjectNode()
                        .put("identifier", c.get("identifier").asText())
                        .put("canonical_text", c.get("canonical_text").asText())
                        .put("version", c.get("target_version").asInt())
                        .put("check_passed", c.get("check_result").get("passed").asBoolean()));
            }

            // 2. 草稿顺序/清单变了 或 版本变了 → FINALIZE_PREVIEW_STALE，MySQL 库状态不变
            JsonNode snapshotBeforeStale = LibraryStateExporter.read(mysqlDataSource);
            ObjectNode wrongVerFin = mapper.createObjectNode().put("design", "MySQL定稿依据设计");
            var badExpected = expectedArr.deepCopy();
            ((ObjectNode) badExpected.get(0)).put("version", 99);
            wrongVerFin.set("expected", badExpected);
            assertThatThrownBy(() -> service.finalizeDesign(mapper.writeValueAsBytes(wrongVerFin)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .extracting(e -> ((TypeLibraryApiException) e).errorCode())
                    .isEqualTo("FINALIZE_PREVIEW_STALE");
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    snapshotBeforeStale, LibraryStateExporter.read(mysqlDataSource))).isTrue();

            // 3. 仅上层级联状态改变（给 def/m9b/up 建草稿使级联由“已升级”变成“已有草稿”）→ 带原 expected 仍定稿成功
            service.createDraft(
                    "{\"design\":\"MySQL旁路草稿设计\",\"identifier\":\"def/m9b/up\"}"
                            .getBytes(StandardCharsets.UTF_8));
            ObjectNode okFin = mapper.createObjectNode().put("design", "MySQL定稿依据设计");
            okFin.set("expected", expectedArr);
            ObjectNode finResult = service.finalizeDesign(mapper.writeValueAsBytes(okFin));
            assertThat(finResult.path("finalized").asBoolean()).isTrue();
            Map<String, Integer> actualVers = new LinkedHashMap<>();
            for (JsonNode v : finResult.path("versions")) {
                actualVers.put(v.get("identifier").asText(), v.get("version").asInt());
            }
            assertThat(actualVers)
                    .containsEntry("def/m9b/low", 2)
                    .containsEntry("def/m9b/dyn_wrap", 1);
            assertThat(finResult.path("cascade").get(0).path("result").asText()).isEqualTo("已有草稿");
        }
    }

    @Test
    void finalizeWithExpectedReportsStorageConflictInsteadOfPreviewStaleOnRealMySql() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (var ignored = openCleanMySqlSession(true)) {
            // 场景一：草稿校验原文恰好 2000 字符（落库合法、静态检查通过、expected 完全匹配），
            // 定稿 V2 锁定补上 "@1" 后变为 2002 字符超过 MySQL type_check.content VARCHAR(2000) 上限 -> 409 STORAGE_CONFLICT
            String prefix = "{x} 不属于 def/m9b_sc/low 且 {x} 不等于 \"";
            String filler = "检".repeat(2000 - prefix.length() - 1);
            String exact2000Check = prefix + filler + "\"";
            assertThat(exact2000Check.length()).isEqualTo(2000);

            ObjectNode seed1 = (ObjectNode) mapper.readTree("""
                    {
                      "designs": [
                        {
                          "name": "MySQL带依据定稿超长",
                          "status": "进行中",
                          "types": [
                            {
                              "identifier": "def/m9b_sc/low",
                              "name": "底层",
                              "sentence": "{x}。",
                              "fields": [
                                { "identifier": "x", "name": "项名", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                              ]
                            },
                            {
                              "identifier": "def/m9b_sc/high",
                              "name": "上层",
                              "sentence": "{x}。",
                              "fields": [
                                { "identifier": "x", "name": "项名", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                              ],
                              "type_checks": [
                                { "scope": "本身", "form": "表达式", "content": "" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """);
            ((ObjectNode) seed1.path("designs").get(0).path("types").get(1).path("type_checks").get(0))
                    .put("content", exact2000Check);

            JsonNode before1 = LibraryStateSeeder.seed(mysqlDataSource, seed1);
            TypeLibraryService service = new TypeLibraryService(mysqlDataSource);

            String lowCanonical = service.getTypeDetail("def/m9b_sc/low", "draft").get("canonical_text").asText();
            String highCanonical = service.getTypeDetail("def/m9b_sc/high", "draft").get("canonical_text").asText();

            ObjectNode finReq1 = mapper.createObjectNode().put("design", "MySQL带依据定稿超长");
            var expected1 = finReq1.putArray("expected");
            expected1.add(mapper.createObjectNode()
                    .put("identifier", "def/m9b_sc/low")
                    .put("canonical_text", lowCanonical)
                    .put("version", 1)
                    .put("check_passed", true));
            expected1.add(mapper.createObjectNode()
                    .put("identifier", "def/m9b_sc/high")
                    .put("canonical_text", highCanonical)
                    .put("version", 1)
                    .put("check_passed", true));

            assertThatThrownBy(() -> service.finalizeDesign(mapper.writeValueAsBytes(finReq1)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .satisfies(ex -> {
                        TypeLibraryApiException apiEx = (TypeLibraryApiException) ex;
                        assertThat(apiEx.status().value()).isEqualTo(409);
                        assertThat(apiEx.errorCode())
                                .isNotEqualTo("FINALIZE_PREVIEW_STALE")
                                .isEqualTo("STORAGE_CONFLICT");
                    });
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    before1, LibraryStateExporter.read(mysqlDataSource))).isTrue();
        }

        try (var ignored = openCleanMySqlSession(true)) {
            // 场景二：真实先经 include_concepts:true 预演通过拿到 expected（设计名 126 字符 <= 128），
            // 随后外部上层定稿引用 low@1；带原 expected 定稿时本设计新版本已写入事务，级联阶段建 "级联：<126字>" 超出
            // type_design.name VARCHAR(128) -> 409 STORAGE_CONFLICT（不误报 FINALIZE_PREVIEW_STALE），整单回滚库状态严格不变
            String longDesignName = "长".repeat(126);
            ObjectNode seed2 = (ObjectNode) mapper.readTree("""
                    {
                      "finalized": [
                        {
                          "identifier": "def/m9b_sc2/low",
                          "version": 1,
                          "name": "底层初版",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "数值", "quantity": "必填", "type": "def/core/number", "description": "初版数值" }
                          ]
                        }
                      ],
                      "designs": [
                        {
                          "name": "",
                          "status": "进行中",
                          "types": [
                            {
                              "identifier": "def/m9b_sc2/low",
                              "name": "底层改文本",
                              "sentence": "{v}。",
                              "fields": [
                                { "identifier": "v", "name": "文本", "quantity": "必填", "type": "def/core/text", "description": "二版改文本" }
                              ]
                            }
                          ]
                        },
                        {
                          "name": "补建上层",
                          "status": "进行中",
                          "types": [
                            {
                              "identifier": "def/m9b_sc2/up",
                              "name": "上层数值校验",
                              "sentence": "{l}。",
                              "fields": [
                                { "identifier": "l", "name": "底", "quantity": "必填", "type": "def/m9b_sc2/low@1" }
                              ],
                              "type_checks": [
                                { "scope": "本身", "form": "表达式", "content": "{l.v} 不高于 10" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """);
            ((ObjectNode) seed2.path("designs").get(0)).put("name", longDesignName);
            LibraryStateSeeder.seed(mysqlDataSource, seed2);
            TypeLibraryService service = new TypeLibraryService(mysqlDataSource);

            ObjectNode prevReq = mapper.createObjectNode()
                    .put("design", longDesignName)
                    .put("include_concepts", true);
            ObjectNode prevResp = service.previewDesign(mapper.writeValueAsBytes(prevReq));
            assertThat(prevResp.path("finalized").asBoolean()).isTrue();

            var expected2 = mapper.createArrayNode();
            for (JsonNode c : prevResp.path("concepts")) {
                expected2.add(mapper.createObjectNode()
                        .put("identifier", c.get("identifier").asText())
                        .put("canonical_text", c.get("canonical_text").asText())
                        .put("version", c.get("target_version").asInt())
                        .put("check_passed", c.get("check_result").get("passed").asBoolean()));
            }

            // 定稿「补建上层」，此时库中有了引用 low@1 的已定稿上层 def/m9b_sc2/up@1
            service.finalizeDesign("{\"design\":\"补建上层\"}".getBytes(StandardCharsets.UTF_8));
            JsonNode before2 = LibraryStateExporter.read(mysqlDataSource);

            ObjectNode finReq2 = mapper.createObjectNode().put("design", longDesignName);
            finReq2.set("expected", expected2);
            assertThatThrownBy(() -> service.finalizeDesign(mapper.writeValueAsBytes(finReq2)))
                    .isInstanceOf(TypeLibraryApiException.class)
                    .satisfies(ex -> {
                        TypeLibraryApiException apiEx = (TypeLibraryApiException) ex;
                        assertThat(apiEx.status().value()).isEqualTo(409);
                        assertThat(apiEx.errorCode())
                                .isNotEqualTo("FINALIZE_PREVIEW_STALE")
                                .isEqualTo("STORAGE_CONFLICT");
                    });
            assertThat(me.mzj.baton.lang.cases.JsonResultComparator.equalsStrict(
                    before2, LibraryStateExporter.read(mysqlDataSource))).isTrue();
        }
    }

    private static DbCapabilities.SandboxSession openCleanMySqlSession(boolean seedBuiltins) throws SQLException {
        return openCleanMySqlSession(mysqlDataSource, seedBuiltins);
    }

    public static DbCapabilities.SandboxSession openCleanMySqlSession(DataSource ds, boolean seedBuiltins)
            throws SQLException {
        try (Connection conn = ds.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        if (seedBuiltins) {
            new JdbcTypeCatalog(ds).storeBuiltinPackage(BuiltinTypes.packageDef());
        }
        return new DbCapabilities.SandboxSession() {
            @Override
            public DataSource dataSource() {
                return ds;
            }

            @Override
            public void close() {
                // 表在下一次 open 或测试结束时清理
            }
        };
    }

    public static void dropExistingTypeAndRunTablesIfPresent(Connection conn) throws SQLException {
        List<String> dropOrder = List.of(
                "run_annotation_evidence",
                "run_annotation",
                "run_unassigned",
                "run_value_source",
                "run_field_value",
                "run_field_state",
                "run_problem_step",
                "run_problem_material",
                "run_problem",
                "run_instance_material",
                "run_instance",
                "run_material_doc",
                "run_plan",
                "ai_cache",
                "ai_call_log",
                "run_execution",
                "run_ident",
                "type_literal_ref",
                "type_field_arg",
                "type_field_check",
                "type_check",
                "type_version_cause",
                "type_field",
                "type_param",
                "type_version",
                "type_design",
                "type_def",
                "ai_model_instance",
                "ai_provider_config",
                "requirement"
        );
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("SET FOREIGN_KEY_CHECKS = 0");
            try {
                for (String table : dropOrder) {
                    stmt.execute("DROP TABLE IF EXISTS " + table);
                }
            } finally {
                stmt.execute("SET FOREIGN_KEY_CHECKS = 1");
            }
        }
    }

    private static String resolveConfig(String sysProp, String envName, String defaultValue) {
        String v = System.getProperty(sysProp);
        if (v != null && !v.isEmpty()) {
            return v;
        }
        String env = System.getenv(envName);
        if (env != null && !env.isEmpty()) {
            return env;
        }
        return defaultValue;
    }

    private record SimpleMySqlDataSource(String url, String username, String password) implements DataSource {

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            throw new SQLException("不支持 unwrap 到 " + iface.getName());
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return iface.isInstance(this);
        }
    }
}
