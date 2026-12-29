package me.mzj.baton.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest;
import me.mzj.baton.lang.db.MySqlTypeCatalogTest.CheckMySqlContext;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.security.ApiKeyCryptoService;
import me.mzj.baton.typelibrary.TypeLibraryLock;
import me.mzj.baton.typelibrary.TypeLibraryService;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.CrossModuleRuntimeConcurrencyVerifier;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.LocalOpenAiStub;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * 真实临时 MySQL 库（{@code @Tag("mysql")}，强制校验 {@code baton_check_} 库名前缀白名单与 MySQL 严格模式）上的步骤 5.9
 * 执行启动、增量续跑、运行态一致性快照与跨模块共享公平锁并发验证：
 * <ol>
 *   <li>验证双参兼容构造函数 {@link ExecutionPlanService#ExecutionPlanService(DataSource, TypeLibraryLock)} 采用
 *       {@link ApiKeyCryptoService#withRawKeyMaterial(String)} 纯内存密钥材料独立装配真实 {@code RealModelInvocationBackend}
 *       → {@code AiService} → {@code OpenAiHttpClient} 链路，全程零触碰宿主机 {@code ~/.baton/master.key}；</li>
 *   <li>在真实 MySQL InnoDB 上验证阶段 7 动态类型计划（{@code 409 DYNAMIC_TYPE_NOT_SUPPORTED}）、未绑定入口参数
 *       （{@code 409 ENTRY_PARAMS_UNBOUND}）与模型前置保护整单回滚零副作用，以及含四字节表情 {@code 🚀} 的中途 {@code 502}
 *       失败提交留痕、{@code resume} 增量续跑命中 {@code ai_cache} 与 {@code DATETIME} 字面时间跨时区零偏移；</li>
 *   <li>在真实 MySQL InnoDB 上验证同一 {@code "已就绪"} 执行双线程并发 {@code start} 严格 1 胜 1 报
 *       {@code 409 EXECUTION_STATE_CHANGED} 零多余文档与实例残留，以及跨模块多线程混合读写高并发交错零死锁、零撕裂与 {@code V9}
 *       计划快照逐字节不变性。</li>
 * </ol>
 */
@Tag("mysql")
class MySqlExecutionRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static DataSource mysqlDataSource;
    private static String targetDbName;

    @BeforeAll
    static void initMySqlSchema() throws SQLException {
        CheckMySqlContext ctx = MySqlTypeCatalogTest.initSharedCheckMySqlSchema("MySqlExecutionRuntimeTest");
        mysqlDataSource = ctx.dataSource();
        targetDbName = ctx.dbName();
    }

    @AfterAll
    static void cleanUpMySqlTables() throws SQLException {
        if (mysqlDataSource != null) {
            try (Connection conn = mysqlDataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
        }
    }

    @Test
    void standaloneTwoArgConstructorIsolatesInMemoryMasterKeyAndRunsStartResumeRuntimeOnMySql() throws Exception {
        Path hostMasterKey = Path.of(System.getProperty("user.home", "."), ".baton", "master.key");
        boolean existedBefore = Files.exists(hostMasterKey);
        FileTime mtimeBefore = existedBefore ? Files.getLastModifiedTime(hostMasterKey) : null;
        byte[] bytesBefore = existedBefore ? Files.readAllBytes(hostMasterKey) : null;

        TypeLibraryLock sharedLock = new TypeLibraryLock();
        TypeLibraryService typeService = new TypeLibraryService(mysqlDataSource, sharedLock);
        ExecutionPlanService execService = new ExecutionPlanService(mysqlDataSource, sharedLock);
        assertSame(typeService.sharedLock(), execService.sharedLock());
        assertThat(sharedLock.isFair()).isTrue();

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(querySingleText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(querySingleText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        importAndFinalizeSamplesAndGoal(typeService);

        AtomicInteger balanceCallAttempts = new AtomicInteger();
        try (LocalOpenAiStub stub = new LocalOpenAiStub(req -> {
            String fieldName = req.input().path("field").path("name").asText("");
            if ("抽取".equals(req.callKind()) && "账户余额".equals(fieldName)) {
                if (balanceCallAttempts.incrementAndGet() == 1) {
                    return StubResponse.httpError(500, "MySQL 本地桩模拟中途首次 HTTP 500 故障");
                }
            }
            return handleMySqlPersonPrompt(req);
        })) {
            // 使用 STANDALONE_RAW_KEY_MATERIAL 加密存入临时 MySQL 库，验证双参构造函数纯内存密钥解密调用通过
            insertStandaloneEncryptedDefaultModel(mysqlDataSource, stub.baseUrl());

            // 1) 前置整单回滚验证：动态类型计划（def/goal/goal@1）与未绑定入口参数（def/sample/param/task@1）零脏写
            String goalId = previewAndPrepare(execService, "mysql_goal", "def/goal/goal@1");
            String taskId = previewAndPrepare(execService, "mysql_task", "def/sample/param/task@1");
            long identBefore = queryCount("run_ident");

            assertApiError(
                    () -> execService.start(MAPPER.writeValueAsBytes(
                            buildStartBody(goalId, "mysql_goal", "def/goal/goal@1", "已就绪", "动态计划前置回滚测试")
                    )),
                    409,
                    "DYNAMIC_TYPE_NOT_SUPPORTED"
            );
            assertApiError(
                    () -> execService.start(MAPPER.writeValueAsBytes(
                            buildStartBody(taskId, "mysql_task", "def/sample/param/task@1", "已就绪", "未绑定参数前置回滚测试")
                    )),
                    409,
                    "ENTRY_PARAMS_UNBOUND"
            );
            assertThat(queryCount("run_ident")).isEqualTo(identBefore);
            assertThat(queryCount("run_material_doc")).isZero();
            assertThat(queryCount("run_instance")).isZero();
            assertThat(queryCount("ai_call_log")).isZero();

            // 2) 含 🚀 多文档执行中途 502 提交已确认字段与 FAILED 日志 -> resume 增量续跑完结 + DATETIME 跨时区零偏移
            String personId = previewAndPrepare(execService, "mysql_person", "def/sample/basic/person@1");
            assertApiError(
                    () -> execService.start(MAPPER.writeValueAsBytes(
                            buildStartBody(
                                    personId,
                                    "mysql_person",
                                    "def/sample/basic/person@1",
                                    "已就绪",
                                    "MySQL🚀人员档案：林晓峰🚀，30岁，身高1.78米，生于1996-05-10，正式会员，账户余额600元。"
                            )
                    )),
                    502,
                    "AI_INVOCATION_FAILED"
            );

            ObjectNode midRuntime = execService.getExecutionRuntime(personId);
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(midRuntime);
            assertThat(midRuntime.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(midRuntime.path("ai_call_summary").path("failed_calls").asInt()).isEqualTo(1);

            ObjectNode doneRuntime = execService.resume(MAPPER.writeValueAsBytes(
                    buildResumeBody(personId, "mysql_person", "def/sample/basic/person@1", "执行中")
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(doneRuntime);
            assertThat(doneRuntime.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(doneRuntime.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(doneRuntime.path("rendered_root").asText())
                    .isEqualTo("林晓峰，30岁，身高1.78米，生于1996-05-10，是否会员：是，账户余额600元，没有昵称。");

            // 核对 🚀 之后的 1-based Unicode 码点切片在 MySQL utf8mb4 下精确对齐
            JsonNode nameResult = doneRuntime.path("instances").get(0).path("fields").get(0).path("result");
            String namePos = nameResult.path("source").path("materials").get(0).asText();
            assertThat(new SrcRuntimeService(mysqlDataSource).readDoc(personId, namePos).text())
                    .isEqualTo("林晓峰🚀");

            // 核对 MySQL DATETIME 列在不同 JVM TimeZone 下字面零偏移
            try (Connection conn = mysqlDataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE run_execution SET created_at = '2026-10-11 12:13:14', "
                        + "updated_at = '2026-10-11 12:13:15', ended_at = '2026-10-11 12:13:16' "
                        + "WHERE ident = '" + personId + "'");
                stmt.executeUpdate("UPDATE run_material_doc SET created_at = '2026-10-11 12:13:17' "
                        + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = '" + personId + "')");
                stmt.executeUpdate("UPDATE ai_call_log SET created_at = '2026-10-11 12:13:18' "
                        + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = '" + personId + "')");
            }
            TimeZone origTz = TimeZone.getDefault();
            try {
                for (String tzId : List.of("UTC", "America/New_York", "Asia/Shanghai")) {
                    TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                    ObjectNode tzRt = execService.getExecutionRuntime(personId);
                    assertThat(tzRt.path("execution").path("created_at").asText()).isEqualTo("2026-10-11T12:13:14");
                    assertThat(tzRt.path("execution").path("ended_at").asText()).isEqualTo("2026-10-11T12:13:16");
                    assertThat(tzRt.path("material_docs").get(0).path("created_at").asText())
                            .isEqualTo("2026-10-11T12:13:17");
                    assertThat(tzRt.path("ai_call_logs").get(0).path("created_at").asText())
                            .isEqualTo("2026-10-11T12:13:18");
                }
            } finally {
                TimeZone.setDefault(origTz);
            }
        }

        // 核对宿主机 ~/.baton/master.key 状态完全未变
        assertThat(Files.exists(hostMasterKey)).isEqualTo(existedBefore);
        if (existedBefore) {
            assertThat(Files.getLastModifiedTime(hostMasterKey)).isEqualTo(mtimeBefore);
            assertThat(Files.readAllBytes(hostMasterKey)).isEqualTo(bytesBefore);
        }
        System.out.printf(
                "[MySqlExecutionRuntimeTest] MySQL (%s) 双参构造函数纯内存密钥隔离与端到端 start/resume/runtime 验证通过%n",
                targetDbName
        );
    }

    @Test
    void concurrentDualStartAndCrossModuleInterleavedRuntimeReadWritePassOnRealMySql() throws Exception {
        TypeLibraryLock sharedLock = new TypeLibraryLock();
        TypeLibraryService typeService = new TypeLibraryService(mysqlDataSource, sharedLock);
        ExecutionPlanService execService = new ExecutionPlanService(mysqlDataSource, sharedLock);
        assertSame(typeService.sharedLock(), execService.sharedLock());

        String summary = CrossModuleRuntimeConcurrencyVerifier.verifyAll(
                mysqlDataSource,
                CrossModuleRuntimeConcurrencyVerifier.directServiceClient(typeService, execService),
                stubBaseUrl -> insertStandaloneEncryptedDefaultModel(mysqlDataSource, stubBaseUrl),
                6,
                8,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlExecutionRuntimeTest] " + summary);
        assertThat(summary).contains("并发双启动互斥、跨模块运行态读写零死锁零撕裂与 V9 快照不变性全部通过");
    }

    // ==================== 内部辅助 ====================

    private static void insertStandaloneEncryptedDefaultModel(DataSource ds, String stubBaseUrl) throws SQLException {
        ApiKeyCryptoService standaloneCrypto = ApiKeyCryptoService.withRawKeyMaterial(
                ExecutionPlanService.STANDALONE_RAW_KEY_MATERIAL
        );
        String encryptedApiKey = standaloneCrypto.encrypt("mysql-standalone-stub-key-987654");
        assertThat(encryptedApiKey).startsWith(ApiKeyCryptoService.CIPHERTEXT_PREFIX);

        try (Connection conn = ds.getConnection()) {
            long providerId;
            try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO ai_provider_config
                        (config_key, name, provider_type, base_url, api_key, command_path,
                         timeout_seconds, max_tokens, enabled, description)
                    VALUES (?, ?, 'openai', ?, ?, NULL, 30, 2048, 1, ?)
                    """,
                    Statement.RETURN_GENERATED_KEYS
            )) {
                ps.setString(1, "mysql-local-openai-stub");
                ps.setString(2, "MySQL 本地确定性 OpenAI HTTP 桩");
                ps.setString(3, stubBaseUrl);
                ps.setString(4, encryptedApiKey);
                ps.setString(5, "纯内存密钥加密验证");
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    providerId = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO ai_model_instance
                        (instance_key, name, provider_config_id, model_id, is_default, enabled, description)
                    VALUES (?, ?, ?, ?, 1, 1, ?)
                    """
            )) {
                ps.setString(1, "mysql-openai-default");
                ps.setString(2, "MySQL 默认本地模型实例");
                ps.setLong(3, providerId);
                ps.setString(4, "gpt-4o-mini-stub");
                ps.setString(5, "步骤 5.9 临时库测试默认模型");
                ps.executeUpdate();
            }
        }
    }

    private static StubResponse handleMySqlPersonPrompt(LocalOpenAiStub.StubRequest req) {
        JsonNode in = req.input();
        return switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "姓名" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("value", "林晓峰").put("quote", "林晓峰🚀"));
                    case "年龄" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("value", "30").put("quote", "30岁"));
                    case "身高" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("value", "1.78").put("quote", "身高1.78米"));
                    case "生日" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("value", "1996-05-10").put("quote", "生于1996-05-10"));
                    case "账户余额" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("value", "600").put("quote", "账户余额600元"));
                    default -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "选择" -> StubResponse.chatJson(NF.objectNode()
                    .put("found", true).put("selected", "是").put("quote", "正式会员"));
            case "列项" -> {
                ObjectNode out = NF.objectNode();
                out.set("items", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            case "列全核验" -> StubResponse.chatJson(NF.objectNode()
                    .put("complete", true).put("has_duplicate", false).put("reason", "无昵称"));
            case "类型校验（自然语言）" -> StubResponse.chatJson(NF.objectNode()
                    .put("conclusion", "是").put("reason", "年龄与出生日期一致"));
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("MySQL 测试未预期调用种类: " + req.callKind());
        };
    }

    private static void importAndFinalizeSamplesAndGoal(TypeLibraryService typeService) throws Exception {
        Path samplesDir = findRepoRoot().resolve("docs/design/types");
        for (String fileName : List.of("samples.json", "goal.json")) {
            String raw = Files.readString(samplesDir.resolve(fileName), StandardCharsets.UTF_8);
            ObjectNode prevReq = NF.objectNode().put("text", raw);
            ObjectNode prevResp = typeService.previewImport(MAPPER.writeValueAsBytes(prevReq));
            ObjectNode impReq = NF.objectNode();
            impReq.put("text", raw);
            impReq.set("preview", prevResp);
            typeService.confirmImport(MAPPER.writeValueAsBytes(impReq));
            ObjectNode finReq = NF.objectNode().put("design", prevResp.path("design").asText());
            ObjectNode finResp = typeService.finalizeDesign(MAPPER.writeValueAsBytes(finReq));
            assertThat(finResp.path("finalized").asBoolean()).isTrue();
        }
    }

    private static String previewAndPrepare(
            ExecutionPlanService execService,
            String stage,
            String entryType
    ) throws Exception {
        ObjectNode prev = execService.preview(
                MAPPER.writeValueAsBytes(NF.objectNode().put("entry_type", entryType))
        );
        assertThat(prev.path("linked").asBoolean()).isTrue();
        ObjectNode prepReq = NF.objectNode();
        prepReq.put("stage", stage);
        prepReq.put("entry_type", entryType);
        prepReq.set("expected_preview", NF.objectNode()
                .put("entry_type", entryType)
                .put("plan_json", prev.path("plan_json").asText()));
        ObjectNode prep = execService.prepare(MAPPER.writeValueAsBytes(prepReq));
        return prep.path("execution").path("execution_id").asText();
    }

    private static ObjectNode buildStartBody(
            String executionId,
            String stage,
            String entryType,
            String status,
            String doc1
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", stage)
                .put("entry_type", entryType)
                .put("status", status));
        ArrayNode rawDocs = NF.arrayNode();
        rawDocs.add(doc1);
        rawDocs.add(NF.objectNode().put("source", "用户补充").put("content", "补充🚀确认：数据已核实。"));
        req.set("raw_docs", rawDocs);
        return req;
    }

    private static ObjectNode buildResumeBody(
            String executionId,
            String stage,
            String entryType,
            String status
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", stage)
                .put("entry_type", entryType)
                .put("status", status));
        return req;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertApiError(ThrowingRunnable action, int expectedHttpStatus, String expectedCode) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ExecutionPlanApiException.class)
                .satisfies(ex -> {
                    ExecutionPlanApiException apiEx = (ExecutionPlanApiException) ex;
                    assertThat(apiEx.status().value()).isEqualTo(expectedHttpStatus);
                    assertThat(apiEx.errorCode()).isEqualTo(expectedCode);
                });
    }

    private static long queryCount(String table) throws SQLException {
        try (Connection conn = mysqlDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String querySingleText(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("docs/design/types"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("未找到包含 docs/design/types 的仓库根目录");
    }
}
