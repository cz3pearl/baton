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

    @Test
    void guideAnswerAndMarkMissingTempPassOnRealMySql() throws Exception {
        TypeLibraryLock sharedLock = new TypeLibraryLock();
        TypeLibraryService typeService = new TypeLibraryService(mysqlDataSource, sharedLock);
        ExecutionPlanService execService = new ExecutionPlanService(mysqlDataSource, sharedLock);
        assertSame(typeService.sharedLock(), execService.sharedLock());

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(querySingleText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(querySingleText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        importAndFinalizeSamplesAndGoal(typeService);

        try (LocalOpenAiStub stub = new LocalOpenAiStub(MySqlExecutionRuntimeTest::handleMySqlGuideTeamPrompt)) {
            insertStandaloneEncryptedDefaultModel(mysqlDataSource, stub.baseUrl());

            // 1) team@1 子实例 members[2]#name 缺失 -> guideQuestion（业务表零写入）-> 含 🚀 answer 写 run_annotation 并局部重建完结
            String teamAnswerId = previewAndPrepare(execService, "mysql_guide_team", "def/sample/list/team@1");
            ObjectNode pausedTeamRt = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            teamAnswerId,
                            "mysql_guide_team",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀先锋团队：组员甲（担任负责人林晓峰🚀，30岁，正式会员）；组员乙（姓名待补，29岁，非会员）。"
                    )
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(pausedTeamRt);
            assertThat(pausedTeamRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(pausedTeamRt.path("annotations")).isEmpty();

            long identBeforeGuide = queryCount("run_ident");
            long docBeforeGuide = queryCount("run_material_doc");
            long instBeforeGuide = queryCount("run_instance");
            long probBeforeGuide = queryCount("run_problem");
            long annBeforeGuide = queryCount("run_annotation");

            ObjectNode guideResp = execService.guideQuestion(MAPPER.writeValueAsBytes(
                    buildResumeBody(teamAnswerId, "mysql_guide_team", "def/sample/list/team@1", "执行中")
            ));
            assertThat(guideResp.path("guide").path("asking_field").asText()).isEqualTo("name");
            assertThat(guideResp.path("guide").path("fill_mode").asText()).isEqualTo("抽取");
            String probId = guideResp.path("guide").path("problem_id").asText();
            String askingInstId = guideResp.path("guide").path("asking_instance_id").asText();
            String questionText = guideResp.path("guide").path("question").asText();
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(guideResp.path("runtime"));

            // 验证 guideQuestion 零业务表改动
            assertThat(queryCount("run_ident")).isEqualTo(identBeforeGuide);
            assertThat(queryCount("run_material_doc")).isEqualTo(docBeforeGuide);
            assertThat(queryCount("run_instance")).isEqualTo(instBeforeGuide);
            assertThat(queryCount("run_problem")).isEqualTo(probBeforeGuide);
            assertThat(queryCount("run_annotation")).isEqualTo(annBeforeGuide);

            ObjectNode answerReq = NF.objectNode();
            answerReq.put("execution_id", teamAnswerId);
            answerReq.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_guide_team")
                    .put("entry_type", "def/sample/list/team@1")
                    .put("status", "执行中"));
            answerReq.put("problem_id", probId);
            answerReq.put("asking_field", "name");
            answerReq.put("question_text", questionText);
            answerReq.put("answer_text", "🚀MySQL补充回执：第二位组员姓名为陈予安🚀。");

            ObjectNode answeredRt = execService.answer(MAPPER.writeValueAsBytes(answerReq));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(answeredRt);
            assertThat(answeredRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(answeredRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(answeredRt.path("annotations")).hasSize(1);
            JsonNode ann0 = answeredRt.path("annotations").get(0);
            assertThat(ann0.path("annotation_id").asText()).isEqualTo("a1");
            assertThat(ann0.path("impact_status").asText()).isEqualTo("NO_PROPAGATE");
            assertThat(ann0.path("impact_reason").asText())
                    .isEqualTo("仅补充第二位组员自身姓名，无需向上传递");
            assertThat(ann0.path("asking_instance_id").asText()).isEqualTo(askingInstId);
            assertThat(ann0.path("regen_start_instance_id").asText()).isEqualTo(askingInstId);
            assertThat(ann0.path("material_doc").asText()).isEqualTo("src/d2");
            assertThat(queryCount("run_annotation")).isEqualTo(1L);
            assertThat(queryCount("run_annotation_evidence")).isZero();

            String newMemberInstId = ann0.path("new_start_instance_id").asText();
            JsonNode rebuiltMember = null;
            for (JsonNode inst : answeredRt.path("instances")) {
                if (newMemberInstId.equals(inst.path("instance_id").asText())) {
                    rebuiltMember = inst;
                    break;
                }
            }
            assertThat(rebuiltMember).isNotNull();
            JsonNode rebuiltNameRes = rebuiltMember.path("fields").get(0).path("result");
            assertThat(rebuiltNameRes.path("value").asText()).isEqualTo("陈予安");
            assertThat(rebuiltNameRes.path("source").path("kind").asText()).isEqualTo("用户补充");
            String suppPos = rebuiltNameRes.path("source").path("materials").get(0).asText();
            assertThat(new SrcRuntimeService(mysqlDataSource).readDoc(teamAnswerId, suppPos).text())
                    .isEqualTo("陈予安🚀");

            // 1b) team@1 子实例回答同时新增团队成员 -> PROPAGATED 上浮至父 team 重建、多段 quotes 按需派发与 run_annotation_evidence 落表
            String teamPropId = previewAndPrepare(execService, "mysql_prop_team", "def/sample/list/team@1");
            ObjectNode pausedPropRt = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            teamPropId,
                            "mysql_prop_team",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀极光团队：组员甲（担任负责人林晓峰🚀，30岁，正式会员）；组员乙（姓名待补，29岁，非会员）。"
                    )
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(pausedPropRt);
            assertThat(pausedPropRt.path("execution").path("status").asText()).isEqualTo("执行中");

            ObjectNode propGuideResp = execService.guideQuestion(MAPPER.writeValueAsBytes(
                    buildResumeBody(teamPropId, "mysql_prop_team", "def/sample/list/team@1", "执行中")
            ));
            String propProbId = propGuideResp.path("guide").path("problem_id").asText();
            String propAskingInstId = propGuideResp.path("guide").path("asking_instance_id").asText();
            String propQuestionText = propGuideResp.path("guide").path("question").asText();

            ObjectNode propAnswerReq = NF.objectNode();
            propAnswerReq.put("execution_id", teamPropId);
            propAnswerReq.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_prop_team")
                    .put("entry_type", "def/sample/list/team@1")
                    .put("status", "执行中"));
            propAnswerReq.put("problem_id", propProbId);
            propAnswerReq.put("asking_field", "name");
            propAnswerReq.put("question_text", propQuestionText);
            propAnswerReq.put(
                    "answer_text",
                    "🚀MySQL组织增补：第二位组员姓名为陈予安🚀；同时新增组员丙（周子瑜🚀，28岁，正式会员）并入极光团队。"
            );

            ObjectNode propAnsweredRt = execService.answer(MAPPER.writeValueAsBytes(propAnswerReq));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(propAnsweredRt);
            assertThat(propAnsweredRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(propAnsweredRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            String newPropRootId = propAnsweredRt.path("active_root_instance_id").asText();
            assertThat(newPropRootId).isNotBlank().isNotEqualTo(teamPropId);
            assertThat(propAnsweredRt.path("rendered_root").asText())
                    .contains("极光团队")
                    .contains("林晓峰")
                    .contains("陈予安")
                    .contains("周子瑜");

            assertThat(propAnsweredRt.path("annotations")).hasSize(1);
            JsonNode propAnn = propAnsweredRt.path("annotations").get(0);
            assertThat(propAnn.path("annotation_id").asText()).isEqualTo("a1");
            assertThat(propAnn.path("impact_status").asText()).isEqualTo("PROPAGATED");
            assertThat(propAnn.path("asking_instance_id").asText()).isEqualTo(propAskingInstId);
            assertThat(propAnn.path("target_instance_id").asText()).isEqualTo(teamPropId);
            assertThat(propAnn.path("target_position").asText()).isEqualTo("inst/mysql_prop_team[" + teamPropId + "]");
            assertThat(propAnn.path("regen_start_instance_id").asText()).isEqualTo(teamPropId);
            assertThat(propAnn.path("new_start_instance_id").asText()).isEqualTo(newPropRootId);
            assertThat(propAnn.path("impact_reason").asText())
                    .isEqualTo("补充回答除确认第二位组员姓名外还新增第三位团队成员，需向上传递至团队实例重新列项");
            assertThat(propAnn.path("evidence_positions")).hasSize(2);
            SrcRuntimeService mysqlSrc = new SrcRuntimeService(mysqlDataSource);
            assertThat(mysqlSrc.readDoc(teamPropId, propAnn.path("evidence_positions").get(0).asText()).text())
                    .isEqualTo("同时新增组员丙（周子瑜🚀，28岁，正式会员）");
            assertThat(mysqlSrc.readDoc(teamPropId, propAnn.path("evidence_positions").get(1).asText()).text())
                    .isEqualTo("并入极光团队");
            assertThat(queryCount("run_annotation")).isEqualTo(2L);
            assertThat(queryCount("run_annotation_evidence")).isEqualTo(2L);

            // 2) team@1 members 列表缺失 -> markMissingTemp 级联置 leader、deputies 为暂缺，且 256 字符超宽整单回滚
            String teamMissId = previewAndPrepare(execService, "mysql_miss_team", "def/sample/list/team@1");
            ObjectNode pausedMissRt = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            teamMissId,
                            "mysql_miss_team",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀空编团队：星火筹备组，成员名单暂未确定，团队标签含研发。"
                    )
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(pausedMissRt);
            assertThat(pausedMissRt.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode guideMiss = execService.guideQuestion(MAPPER.writeValueAsBytes(
                    buildResumeBody(teamMissId, "mysql_miss_team", "def/sample/list/team@1", "执行中")
            ));
            String missProbId = guideMiss.path("guide").path("problem_id").asText();

            ObjectNode tooLongMissReq = NF.objectNode();
            tooLongMissReq.put("execution_id", teamMissId);
            tooLongMissReq.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_miss_team")
                    .put("entry_type", "def/sample/list/team@1")
                    .put("status", "执行中"));
            tooLongMissReq.put("problem_id", missProbId);
            tooLongMissReq.put("provided_by", "人".repeat(256));
            tooLongMissReq.put("provide_when", "下周五前");
            assertApiError(
                    () -> execService.markMissingTemp(MAPPER.writeValueAsBytes(tooLongMissReq)),
                    409,
                    "STORAGE_CONFLICT"
            );

            ObjectNode validMissReq = tooLongMissReq.deepCopy();
            validMissReq.put("provided_by", "人力资源中心");
            ObjectNode afterMissRt = execService.markMissingTemp(MAPPER.writeValueAsBytes(validMissReq));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(afterMissRt);
            assertThat(afterMissRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(afterMissRt.path("annotations")).isEmpty();
            for (JsonNode fld : afterMissRt.path("instances").get(0).path("fields")) {
                String fn = fld.path("field").asText();
                if ("members".equals(fn) || "leader".equals(fn) || "deputies".equals(fn)) {
                    assertThat(fld.path("status").asText()).isEqualTo("暂缺");
                    assertThat(fld.path("provided_by").asText()).isEqualTo("人力资源中心");
                    assertThat(fld.path("provide_when").asText()).isEqualTo("下周五前");
                } else if ("team_name".equals(fn) || "tags".equals(fn)) {
                    assertThat(fld.path("status").asText()).isEqualTo("已确认");
                }
            }

            // 3) DATETIME 字面时间跨 JVM 时区零偏移核对
            try (Connection conn = mysqlDataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE run_material_doc SET created_at = '2026-11-20 08:09:10' "
                        + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = '" + teamAnswerId + "') "
                        + "AND doc_no = 2");
            }
            TimeZone origTz = TimeZone.getDefault();
            try {
                for (String tzId : List.of("UTC", "America/New_York", "Asia/Shanghai")) {
                    TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                    ObjectNode tzRt = execService.getExecutionRuntime(teamAnswerId);
                    assertThat(tzRt.path("material_docs").get(1).path("created_at").asText())
                            .isEqualTo("2026-11-20T08:09:10");
                }
            } finally {
                TimeZone.setDefault(origTz);
            }
        }

        // 4) 真实 MySQL InnoDB 并发 answer / mark-missing-temp 竞争与高频 GET /runtime 零死锁零撕裂
        String concSummary = CrossModuleRuntimeConcurrencyVerifier.verifyConcurrentGuideAnswerAndMissingTemp(
                mysqlDataSource,
                CrossModuleRuntimeConcurrencyVerifier.directServiceClient(typeService, execService),
                stubBaseUrl -> insertStandaloneEncryptedDefaultModel(mysqlDataSource, stubBaseUrl),
                3,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlExecutionRuntimeTest] " + concSummary);
        assertThat(concSummary).contains("并发回答与记暂缺严格 1 胜 1 报 409、运行态快照读取零死锁零撕裂");
    }

    @Test
    @Tag("mysql")
    void endingJudgmentAndConfirmMissingTempPassOnRealMySql() throws Exception {
        TypeLibraryLock sharedLock = new TypeLibraryLock();
        TypeLibraryService typeService = new TypeLibraryService(mysqlDataSource, sharedLock);
        ExecutionPlanService execService = new ExecutionPlanService(mysqlDataSource, sharedLock);
        assertSame(typeService.sharedLock(), execService.sharedLock());

        try (Connection conn = mysqlDataSource.getConnection()) {
            assertThat(querySingleText(conn, "SELECT @@sql_mode")).contains("STRICT_TRANS_TABLES");
            assertThat(querySingleText(conn, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        new JdbcTypeCatalog(mysqlDataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        importAndFinalizeSamplesAndGoal(typeService);

        String multiExecId;
        String multiMember2Pos;
        ArrayNode multiExpectedMissing;
        ArrayNode multiExpectedDeferred;
        String zeroDefExecId;
        ArrayNode zeroDefExpectedMissing;
        String abandonExecId;
        ArrayNode abandonExpectedMissing;
        ArrayNode abandonExpectedDeferred;

        try (LocalOpenAiStub stub = new LocalOpenAiStub(MySqlExecutionRuntimeTest::handleMySqlStep64Prompt)) {
            insertStandaloneEncryptedDefaultModel(mysqlDataSource, stub.baseUrl());

            // 1a) start 列表重复置受阻 -> 自动收口为 已结束 / 未完成（无受阻子实例 已完成，含受阻父实例 处理中）
            String blkStartId = previewAndPrepare(execService, "mysql_blk_start", "def/sample/list/team@1");
            ObjectNode blkStartRt = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            blkStartId,
                            "mysql_blk_start",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀磐石团队：磐石攻坚组；组员甲（担任负责人林晓峰🚀，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。"
                    )
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(blkStartRt);
            assertThat(blkStartRt.has("pending_missing_confirmation")).isFalse();
            assertThat(blkStartRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(blkStartRt.path("execution").path("outcome").asText()).isEqualTo("未完成");
            assertThat(blkStartRt.path("instances").get(0).path("status").asText()).isEqualTo("处理中");
            assertThat(blkStartRt.path("instances").get(1).path("status").asText()).isEqualTo("已完成");

            // 1b) 受阻 + 待引导 -> 最后一条待引导经 markMissingTemp 消去后直接收口为 已结束 / 未完成 且无 pending_missing_confirmation
            String blkMissId = previewAndPrepare(execService, "mysql_blk_miss", "def/sample/list/team@1");
            ObjectNode blkMissPaused = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            blkMissId,
                            "mysql_blk_miss",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀星陨团队：星陨攻坚组；组员甲（担任负责人但姓名待补，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。"
                    )
            ));
            assertThat(blkMissPaused.path("execution").path("status").asText()).isEqualTo("执行中");
            String blkMissProbId = blkMissPaused.path("problems")
                    .get(blkMissPaused.path("problems").size() - 1)
                    .path("problem_id")
                    .asText();
            ObjectNode blkMissReq = NF.objectNode();
            blkMissReq.put("execution_id", blkMissId);
            blkMissReq.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_blk_miss")
                    .put("entry_type", "def/sample/list/team@1")
                    .put("status", "执行中"));
            blkMissReq.put("problem_id", blkMissProbId);
            blkMissReq.put("provided_by", "人事档案室");
            blkMissReq.put("provide_when", "下周补交");
            ObjectNode blkAfterMissRt = execService.markMissingTemp(MAPPER.writeValueAsBytes(blkMissReq));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(blkAfterMissRt);
            assertThat(blkAfterMissRt.has("pending_missing_confirmation")).isFalse();
            assertThat(blkAfterMissRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(blkAfterMissRt.path("execution").path("outcome").asText()).isEqualTo("未完成");

            // 2) 构造 3 条仅剩暂缺收敛的执行（两层树确认完成、0 暂缓校验确认完成、放弃置未完成）
            multiExecId = previewAndPrepare(execService, "mysql_confirm_multi", "def/sample/list/team@1");
            ObjectNode multiPaused = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            multiExecId,
                            "mysql_confirm_multi",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀启明团队：启明攻坚组；组员甲（担任负责人林晓峰🚀，30岁，正式会员）；组员乙（姓名待补，29岁，会员待核）；团队标签含研发。"
                    )
            ));
            multiMember2Pos = multiPaused.path("instances").get(2).path("position").asText();
            ObjectNode g1 = execService.guideQuestion(MAPPER.writeValueAsBytes(
                    buildResumeBody(multiExecId, "mysql_confirm_multi", "def/sample/list/team@1", "执行中")
            ));
            ObjectNode mReq1 = NF.objectNode();
            mReq1.put("execution_id", multiExecId);
            mReq1.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_confirm_multi")
                    .put("entry_type", "def/sample/list/team@1")
                    .put("status", "执行中"));
            mReq1.put("problem_id", g1.path("guide").path("problem_id").asText());
            mReq1.put("provided_by", "人力资源部");
            mReq1.put("provide_when", "入职次日");
            execService.markMissingTemp(MAPPER.writeValueAsBytes(mReq1));

            ObjectNode g2 = execService.guideQuestion(MAPPER.writeValueAsBytes(
                    buildResumeBody(multiExecId, "mysql_confirm_multi", "def/sample/list/team@1", "执行中")
            ));
            ObjectNode mReq2 = mReq1.deepCopy();
            mReq2.put("problem_id", g2.path("guide").path("problem_id").asText());
            mReq2.put("provided_by", "会员运营组");
            mReq2.put("provide_when", "月底核账前");
            ObjectNode multiPendingRt = execService.markMissingTemp(MAPPER.writeValueAsBytes(mReq2));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(multiPendingRt);
            assertThat(multiPendingRt.has("pending_missing_confirmation")).isTrue();
            multiExpectedMissing = (ArrayNode) multiPendingRt
                    .path("pending_missing_confirmation").path("missing_fields").deepCopy();
            multiExpectedDeferred = (ArrayNode) multiPendingRt
                    .path("pending_missing_confirmation").path("deferred_checks").deepCopy();
            assertThat(multiExpectedMissing).hasSize(2);
            assertThat(multiExpectedDeferred).isNotEmpty();

            zeroDefExecId = previewAndPrepare(execService, "mysql_zero_def", "def/goal/restriction@1");
            ObjectNode zeroPaused = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            zeroDefExecId,
                            "mysql_zero_def",
                            "def/goal/restriction@1",
                            "已就绪",
                            "MySQL🚀限制档：严禁修改正式库业务数据，性质待确认。"
                    )
            ));
            String zeroProbId = zeroPaused.path("problems")
                    .get(zeroPaused.path("problems").size() - 1)
                    .path("problem_id")
                    .asText();
            ObjectNode zeroMissReq = NF.objectNode();
            zeroMissReq.put("execution_id", zeroDefExecId);
            zeroMissReq.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_zero_def")
                    .put("entry_type", "def/goal/restriction@1")
                    .put("status", "执行中"));
            zeroMissReq.put("problem_id", zeroProbId);
            zeroMissReq.put("provided_by", "法务合规部");
            zeroMissReq.put("provide_when", "评审会后");
            ObjectNode zeroPendingRt = execService.markMissingTemp(MAPPER.writeValueAsBytes(zeroMissReq));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(zeroPendingRt);
            assertThat(zeroPendingRt.path("pending_missing_confirmation").path("deferred_checks")).isEmpty();
            zeroDefExpectedMissing = (ArrayNode) zeroPendingRt
                    .path("pending_missing_confirmation").path("missing_fields").deepCopy();

            abandonExecId = previewAndPrepare(execService, "mysql_abandon_team", "def/sample/list/team@1");
            ObjectNode abandonPaused = execService.start(MAPPER.writeValueAsBytes(
                    buildSingleRawDocStartBody(
                            abandonExecId,
                            "mysql_abandon_team",
                            "def/sample/list/team@1",
                            "已就绪",
                            "MySQL🚀空编团队：远航筹备组，成员名单暂未确定，团队标签含研发。"
                    )
            ));
            String abandonProbId = abandonPaused.path("problems")
                    .get(abandonPaused.path("problems").size() - 1)
                    .path("problem_id")
                    .asText();
            ObjectNode abandonMissReq = NF.objectNode();
            abandonMissReq.put("execution_id", abandonExecId);
            abandonMissReq.set("expected_current", NF.objectNode()
                    .put("stage", "mysql_abandon_team")
                    .put("entry_type", "def/sample/list/team@1")
                    .put("status", "执行中"));
            abandonMissReq.put("problem_id", abandonProbId);
            abandonMissReq.put("provided_by", "组织人事部");
            abandonMissReq.put("provide_when", "2027-02-01前");
            ObjectNode abandonPendingRt = execService.markMissingTemp(MAPPER.writeValueAsBytes(abandonMissReq));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(abandonPendingRt);
            abandonExpectedMissing = (ArrayNode) abandonPendingRt
                    .path("pending_missing_confirmation").path("missing_fields").deepCopy();
            abandonExpectedDeferred = (ArrayNode) abandonPendingRt
                    .path("pending_missing_confirmation").path("deferred_checks").deepCopy();
        }

        // 3) 关闭本地 OpenAI 桩并删除 MySQL 中全部 AI 模型实例与通道配置（保留执行自身的 ai_call_log 留痕）后，验证防过期 409、确认完成与放弃零模型依赖
        try (Connection conn = mysqlDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM ai_model_instance");
            stmt.executeUpdate("DELETE FROM ai_provider_config");
        }
        assertThat(queryCount("ai_model_instance")).isZero();
        assertThat(queryCount("ai_provider_config")).isZero();
        long identBeforeConfirm = queryCount("run_ident");
        long aiLogBeforeConfirm = queryCount("ai_call_log");

        // 3a) 漏报与多报触发 409 MISSING_CONFIRMATION_STALE
        ArrayNode underMissing = NF.arrayNode().add(multiMember2Pos + "/name");
        assertApiError(
                () -> execService.confirmMissingTemp(MAPPER.writeValueAsBytes(
                        buildConfirmBody(
                                multiExecId, "mysql_confirm_multi", "def/sample/list/team@1", "执行中",
                                "确认完成", underMissing, multiExpectedDeferred
                        )
                )),
                409,
                "MISSING_CONFIRMATION_STALE"
        );
        assertApiError(
                () -> execService.confirmMissingTemp(MAPPER.writeValueAsBytes(
                        buildConfirmBody(
                                multiExecId, "mysql_confirm_multi", "def/sample/list/team@1", "执行中",
                                "确认完成", multiExpectedMissing, NF.arrayNode()
                        )
                )),
                409,
                "MISSING_CONFIRMATION_STALE"
        );

        // 3b) 多层树 "确认完成" 与 0 暂缓校验 "确认完成"
        ObjectNode multiDoneRt = execService.confirmMissingTemp(MAPPER.writeValueAsBytes(
                buildConfirmBody(
                        multiExecId, "mysql_confirm_multi", "def/sample/list/team@1", "执行中",
                        "确认完成", multiExpectedMissing, multiExpectedDeferred
                )
        ));
        CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(multiDoneRt);
        assertThat(multiDoneRt.has("pending_missing_confirmation")).isFalse();
        assertThat(multiDoneRt.path("execution").path("status").asText()).isEqualTo("已结束");
        assertThat(multiDoneRt.path("execution").path("outcome").asText()).isEqualTo("完成");
        for (JsonNode inst : multiDoneRt.path("instances")) {
            assertThat(inst.path("status").asText()).isEqualTo("已完成");
        }

        ObjectNode zeroDoneRt = execService.confirmMissingTemp(MAPPER.writeValueAsBytes(
                buildConfirmBody(
                        zeroDefExecId, "mysql_zero_def", "def/goal/restriction@1", "执行中",
                        "确认完成", zeroDefExpectedMissing, NF.arrayNode()
                )
        ));
        CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(zeroDoneRt);
        assertThat(zeroDoneRt.path("execution").path("status").asText()).isEqualTo("已结束");
        assertThat(zeroDoneRt.path("execution").path("outcome").asText()).isEqualTo("完成");
        assertThat(zeroDoneRt.path("instances").get(0).path("status").asText()).isEqualTo("已完成");

        // 3c) "放弃" 保持实例处理中并流转为 已结束 / 未完成
        ObjectNode abandonDoneRt = execService.confirmMissingTemp(MAPPER.writeValueAsBytes(
                buildConfirmBody(
                        abandonExecId, "mysql_abandon_team", "def/sample/list/team@1", "执行中",
                        "放弃", abandonExpectedMissing, abandonExpectedDeferred
                )
        ));
        CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(abandonDoneRt);
        assertThat(abandonDoneRt.has("pending_missing_confirmation")).isFalse();
        assertThat(abandonDoneRt.path("execution").path("status").asText()).isEqualTo("已结束");
        assertThat(abandonDoneRt.path("execution").path("outcome").asText()).isEqualTo("未完成");
        assertThat(abandonDoneRt.path("instances").get(0).path("status").asText()).isEqualTo("处理中");

        assertThat(queryCount("run_ident")).isEqualTo(identBeforeConfirm);
        assertThat(queryCount("ai_call_log")).isEqualTo(aiLogBeforeConfirm);

        // 4) 真实 MySQL InnoDB 行锁多线程并发 confirm-missing-temp（确认完成 vs 放弃及重复确认）互斥与高频 GET /runtime 零撕裂
        String confirmConcSummary = CrossModuleRuntimeConcurrencyVerifier.verifyConcurrentConfirmMissingTemp(
                mysqlDataSource,
                CrossModuleRuntimeConcurrencyVerifier.directServiceClient(typeService, execService),
                stubBaseUrl -> insertStandaloneEncryptedDefaultModel(mysqlDataSource, stubBaseUrl),
                3,
                "MySQL(" + targetDbName + ")"
        );
        System.out.println("[MySqlExecutionRuntimeTest] " + confirmConcSummary);
        assertThat(confirmConcSummary)
                .contains("并发暂缺人工确认（确认完成 vs 放弃及重复确认）严格 1 胜其余报 409、运行态快照读取零死锁零撕裂");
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

    private static ObjectNode buildSingleRawDocStartBody(
            String executionId,
            String stage,
            String entryType,
            String status,
            String docContent
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", stage)
                .put("entry_type", entryType)
                .put("status", status));
        ArrayNode rawDocs = NF.arrayNode();
        rawDocs.add(docContent);
        req.set("raw_docs", rawDocs);
        return req;
    }

    private static StubResponse handleMySqlGuideTeamPrompt(LocalOpenAiStub.StubRequest req) {
        JsonNode in = req.input();
        StringBuilder matJoined = new StringBuilder();
        for (JsonNode m : in.path("materials")) {
            matJoined.append(m.asText("")).append('\n');
        }
        String matAll = matJoined.toString();
        String mat0 = in.path("materials").path(0).asText("");

        return switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "团队名称" -> {
                        if (matAll.contains("极光团队")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "极光").put("quote", "🚀极光团队"));
                        }
                        yield matAll.contains("先锋团队")
                                ? StubResponse.chatJson(NF.objectNode()
                                        .put("found", true).put("value", "先锋").put("quote", "🚀先锋团队"))
                                : StubResponse.chatJson(NF.objectNode()
                                        .put("found", true).put("value", "星火筹备").put("quote", "星火筹备组"));
                    }
                    case "姓名" -> {
                        if (mat0.contains("周子瑜🚀") && !mat0.contains("第二位组员")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "周子瑜").put("quote", "周子瑜🚀"));
                        }
                        if (matAll.contains("陈予安🚀") && !mat0.contains("组员甲")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "陈予安").put("quote", "陈予安🚀"));
                        }
                        if (mat0.contains("林晓峰🚀") && !mat0.contains("组员乙")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "林晓峰").put("quote", "林晓峰🚀"));
                        }
                        yield StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                    }
                    case "年龄" -> {
                        if (mat0.contains("30岁")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "30").put("quote", "30岁"));
                        }
                        if (mat0.contains("29岁")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "29").put("quote", "29岁"));
                        }
                        if (mat0.contains("28岁")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "28").put("quote", "28岁"));
                        }
                        yield StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                    }
                    default -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "是否会员" -> mat0.contains("正式会员")
                            ? StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("selected", "是").put("quote", "正式会员"))
                            : StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("selected", "否").put("quote", "非会员"));
                    case "负责人" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("selected", "1").put("quote", "担任负责人林晓峰🚀"));
                    case "标签" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("selected", "研发").put("quote", "研发"));
                    default -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                ArrayNode items = NF.arrayNode();
                if ("成员".equals(fname) && mat0.contains("组员甲")) {
                    items.add(NF.objectNode().put("quote", "组员甲（担任负责人林晓峰🚀，30岁，正式会员）"));
                    if (matAll.contains("同时新增组员丙")) {
                        ArrayNode m2Quotes = NF.arrayNode();
                        m2Quotes.add("组员乙（姓名待补，29岁，非会员）");
                        m2Quotes.add("第二位组员姓名为陈予安🚀");
                        ObjectNode m2Item = NF.objectNode();
                        m2Item.set("quotes", m2Quotes);
                        items.add(m2Item);
                        items.add(NF.objectNode().put("quote", "新增组员丙（周子瑜🚀，28岁，正式会员）"));
                    } else {
                        items.add(NF.objectNode().put("quote", "组员乙（姓名待补，29岁，非会员）"));
                    }
                } else if ("标签".equals(fname) && mat0.contains("团队标签含研发")) {
                    items.add(NF.objectNode().put("quote", "团队标签含研发"));
                }
                ObjectNode out = NF.objectNode();
                out.set("items", items);
                yield StubResponse.chatJson(out);
            }
            case "列全核验" -> StubResponse.chatJson(NF.objectNode()
                    .put("complete", true).put("has_duplicate", false).put("reason", "列表项核验完整"));
            case "推断" -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "成员归属同一团队");
                yield StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> StubResponse.chatJson(NF.objectNode()
                    .put("conclusion", "是").put("reason", "无冲突"));
            case "生成引导问题" -> {
                ObjectNode out = NF.objectNode();
                out.put("question", "请补充" + in.path("field").path("name").asText("") + "的具体信息。");
                if ("选择".equals(in.path("field").path("fill_mode").asText(""))) {
                    out.set("options", in.path("field").path("options").deepCopy());
                }
                yield StubResponse.chatJson(out);
            }
            case "影响范围判定" -> {
                String annTxt = in.path("annotation_text").asText("");
                if (annTxt.contains("同时新增组员丙")) {
                    ObjectNode out = NF.objectNode();
                    out.put("propagate", true);
                    out.put("target_position", in.path("instances").get(1).path("position").asText());
                    ArrayNode ev = NF.arrayNode();
                    ev.add("同时新增组员丙（周子瑜🚀，28岁，正式会员）");
                    ev.add("并入极光团队");
                    out.set("evidence_quotes", ev);
                    out.put("reason", "补充回答除确认第二位组员姓名外还新增第三位团队成员，需向上传递至团队实例重新列项");
                    yield StubResponse.chatJson(out);
                }
                yield StubResponse.chatJson(NF.objectNode()
                        .put("propagate", false)
                        .put("reason", "仅补充第二位组员自身姓名，无需向上传递"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("MySQL guide 测试未预期调用种类: " + req.callKind());
        };
    }

    private static ObjectNode buildConfirmBody(
            String executionId,
            String stage,
            String entryType,
            String status,
            String decision,
            ArrayNode expectedMissingFields,
            ArrayNode expectedDeferredChecks
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", stage)
                .put("entry_type", entryType)
                .put("status", status));
        req.put("decision", decision);
        req.set("expected_missing_fields", expectedMissingFields.deepCopy());
        req.set("expected_deferred_checks", expectedDeferredChecks.deepCopy());
        return req;
    }

    private static StubResponse handleMySqlStep64Prompt(LocalOpenAiStub.StubRequest req) {
        JsonNode in = req.input();
        StringBuilder joined = new StringBuilder();
        for (JsonNode m : in.path("materials")) {
            joined.append(m.asText("")).append('\n');
        }
        String matAll = joined.toString();
        String mat0 = in.path("materials").path(0).asText("");

        return switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "团队名称" -> {
                        if (matAll.contains("磐石攻坚组")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "磐石攻坚").put("quote", "磐石攻坚组"));
                        }
                        if (matAll.contains("星陨攻坚组")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "星陨攻坚").put("quote", "星陨攻坚组"));
                        }
                        if (matAll.contains("启明攻坚组")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "启明攻坚").put("quote", "启明攻坚组"));
                        }
                        yield StubResponse.chatJson(NF.objectNode()
                                .put("found", true).put("value", "远航筹备").put("quote", "远航筹备组"));
                    }
                    case "姓名" -> (matAll.contains("林晓峰🚀") && !mat0.contains("组员乙"))
                            ? StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "林晓峰").put("quote", "林晓峰🚀"))
                            : StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                    case "年龄" -> {
                        if (mat0.contains("30岁")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "30").put("quote", "30岁"));
                        }
                        if (mat0.contains("29岁")) {
                            yield StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("value", "29").put("quote", "29岁"));
                        }
                        yield StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                    }
                    case "内容" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true)
                            .put("value", "严禁修改正式库业务数据")
                            .put("quote", "严禁修改正式库业务数据"));
                    default -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "是否会员" -> mat0.contains("正式会员")
                            ? StubResponse.chatJson(NF.objectNode()
                                    .put("found", true).put("selected", "是").put("quote", "正式会员"))
                            : StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                    case "负责人" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("selected", "1").put("quote", "担任负责人"));
                    case "标签" -> StubResponse.chatJson(NF.objectNode()
                            .put("found", true).put("selected", "研发").put("quote", "研发"));
                    default -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
                };
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                ArrayNode items = NF.arrayNode();
                if ("成员".equals(fname)) {
                    if (mat0.contains("组员甲（担任负责人林晓峰🚀，30岁，正式会员）；组员乙（姓名待补，29岁，会员待核）")) {
                        items.add(NF.objectNode().put("quote", "组员甲（担任负责人林晓峰🚀，30岁，正式会员）"));
                        items.add(NF.objectNode().put("quote", "组员乙（姓名待补，29岁，会员待核）"));
                    } else if (mat0.contains("组员甲（担任负责人林晓峰🚀，30岁，正式会员）")) {
                        items.add(NF.objectNode().put("quote", "组员甲（担任负责人林晓峰🚀，30岁，正式会员）"));
                    } else if (mat0.contains("组员甲（担任负责人但姓名待补，30岁，正式会员）")) {
                        items.add(NF.objectNode().put("quote", "组员甲（担任负责人但姓名待补，30岁，正式会员）"));
                    }
                } else if ("标签".equals(fname)) {
                    if (mat0.contains("【DUP_TAGS】")) {
                        items.add(NF.objectNode().put("quote", "首次研发标记"));
                        items.add(NF.objectNode().put("quote", "二次研发标记"));
                    } else if (mat0.contains("团队标签含研发")) {
                        items.add(NF.objectNode().put("quote", "团队标签含研发"));
                    }
                }
                ObjectNode out = NF.objectNode();
                out.set("items", items);
                yield StubResponse.chatJson(out);
            }
            case "列全核验" -> {
                String fname = in.path("field").path("name").asText("");
                if ("标签".equals(fname) && in.path("items").size() == 2) {
                    ObjectNode dupOut = NF.objectNode();
                    dupOut.put("complete", true);
                    dupOut.put("has_duplicate", true);
                    ArrayNode groups = NF.arrayNode();
                    groups.add(NF.arrayNode().add(1).add(2));
                    dupOut.set("duplicate_groups", groups);
                    dupOut.put("reason", "首次与二次研发标记均指同一研发标签，存在重复");
                    yield StubResponse.chatJson(dupOut);
                }
                yield StubResponse.chatJson(NF.objectNode()
                        .put("complete", true).put("has_duplicate", false).put("reason", "列表项核验完整"));
            }
            case "推断" -> StubResponse.chatJson(NF.objectNode().put("found", false).put("result", "没有"));
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "符合自然语言字段校验要求");
                yield StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> StubResponse.chatJson(NF.objectNode()
                    .put("conclusion", "是").put("reason", "无冲突"));
            case "生成引导问题" -> {
                ObjectNode out = NF.objectNode();
                out.put("question", "请补充" + in.path("field").path("name").asText("") + "的具体信息。");
                if ("选择".equals(in.path("field").path("fill_mode").asText(""))) {
                    out.set("options", in.path("field").path("options").deepCopy());
                }
                yield StubResponse.chatJson(out);
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("MySQL step64 测试未预期调用种类: " + req.callKind());
        };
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
