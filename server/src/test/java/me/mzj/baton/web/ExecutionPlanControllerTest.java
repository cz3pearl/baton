package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.ai.AiConfigManagementService;
import me.mzj.baton.ai.AiConfigManagementService.InstanceUpsertCommand;
import me.mzj.baton.ai.AiConfigManagementService.ProviderUpsertCommand;
import me.mzj.baton.ai.model.ModelInstanceView;
import me.mzj.baton.ai.model.ProviderConfigView;
import me.mzj.baton.execution.ExecutionPlanApiErrorCode;
import me.mzj.baton.execution.ExecutionPlanErrorMapper;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionPlanValidator;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.InstanceRenderContext;
import me.mzj.baton.lang.run.InstanceSentenceRenderer;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.security.ApiTokenAuthFilter;
import me.mzj.baton.security.BatonSecurityProperties;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.CrossModuleRuntimeConcurrencyVerifier;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.LocalOpenAiStub;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubRequest;
import me.mzj.baton.web.ExecutionPlanConcurrencyTest.LocalOpenAiStub.StubResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 链接与执行计划 HTTP 接口集成测试（计划 3.4，对齐 {@code docs/design/execution-plan-api.md}）：
 * <ul>
 *   <li>使用独立 H2 内存库 {@code baton_exec_api_test}，与正式库及其他测试完全隔离；</li>
 *   <li>核对 16 项错误码字面表与枚举全集及 {@link ExecutionPlanErrorMapper} 一一对应；</li>
 *   <li>核对 {@code samples.json}（12 个类型）+ {@code goal.json}（6 个类型）全部 18 个样例定稿类型端到端接口与内核同源一致；</li>
 *   <li>核对 {@code L1}/{@code L2} 未通过返回 {@code HTTP 200} + {@code linked: false} 且零 {@code run_ident} 消耗；</li>
 *   <li>核对 {@code V9} 标为不再推荐 + 级联升版 + 作废执行后 {@code GET /api/executions/plan} 返回 {@code plan_json} 逐字节不变；</li>
 *   <li>核对准备执行（{@code expected_preview}）与作废执行（{@code expected_current}）确认依据格式反例与 {@code 409} 防并发覆盖；</li>
 *   <li>核对全部 14 类严格输入反例、65 字符 {@code stage} 报 {@code 409 STORAGE_CONFLICT} 整单回滚零标识消耗、{@code "已创建"} 无计划态与令牌鉴权。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:baton_exec_api_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
class ExecutionPlanControllerTest {

    private static final String ISOLATED_DB_NAME = "baton_exec_api_test";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    /**
     * 字面“错误码 → HTTP 状态码”对照表（严格对应 docs/design/execution-plan-api.md 第二节第 2 小节，全量 37 项）。
     */
    private static final Map<String, Integer> DOC_ERROR_STATUS_TABLE = Map.ofEntries(
            // 400 格式与写法不对（14 项）
            Map.entry("FORMAT_STRUCTURE_INVALID", 400),
            Map.entry("FORMAT_KEY_UNKNOWN", 400),
            Map.entry("FORMAT_KEY_MISSING", 400),
            Map.entry("FORMAT_VALUE_INVALID", 400),
            Map.entry("IDENTIFIER_INVALID", 400),
            Map.entry("TYPE_INVALID", 400),
            Map.entry("TYPE_BUILTIN", 400),
            Map.entry("NOT_FINALIZED", 400),
            Map.entry("EXECUTION_ID_INVALID", 400),
            Map.entry("PROBLEM_ID_INVALID", 400),
            Map.entry("INSTANCE_POSITION_INVALID", 400),
            Map.entry("DEF_POSITION_INVALID", 400),
            Map.entry("MATERIAL_POSITION_INVALID", 400),
            Map.entry("MATERIAL_CONTENT_EMPTY", 400),
            // 404 找不到（7 项）
            Map.entry("VERSION_NOT_FOUND", 404),
            Map.entry("EXECUTION_NOT_FOUND", 404),
            Map.entry("PLAN_NOT_FOUND", 404),
            Map.entry("PROBLEM_NOT_FOUND", 404),
            Map.entry("FIELD_NOT_DECLARED", 404),
            Map.entry("MATERIAL_DOC_NOT_FOUND", 404),
            Map.entry("MODEL_INSTANCE_NOT_FOUND", 404),
            // 409 与现状冲突（14 项）
            Map.entry("STORAGE_CONFLICT", 409),
            Map.entry("EXECUTION_ALREADY_ENDED", 409),
            Map.entry("PLAN_PREVIEW_STALE", 409),
            Map.entry("EXECUTION_STATE_CHANGED", 409),
            Map.entry("EXECUTION_STATE_INVALID", 409),
            Map.entry("DYNAMIC_TYPE_NOT_SUPPORTED", 409),
            Map.entry("ENTRY_PARAMS_UNBOUND", 409),
            Map.entry("ROOT_INSTANCE_NOT_FOUND", 409),
            Map.entry("NO_GUIDANCE_PENDING", 409),
            Map.entry("PROBLEM_NOT_AWAITING_GUIDE", 409),
            Map.entry("MISSING_CONFIRMATION_STALE", 409),
            Map.entry("MATERIAL_RANGE_OUT_OF_BOUNDS", 409),
            Map.entry("DEFAULT_MODEL_NOT_CONFIGURED", 409),
            Map.entry("MODEL_INSTANCE_DISABLED", 409),
            // 502 模型调用或输出不合格（2 项）
            Map.entry("AI_INVOCATION_FAILED", 502),
            Map.entry("AI_OUTPUT_INVALID", 502)
    );

    private static final Set<RunErrorCode> TEST_ONLY_RUN_ERROR_CODES = Set.of(
            RunErrorCode.STEP_SCRIPT_INVALID,
            RunErrorCode.STEP_SCRIPT_NO_MATCH,
            RunErrorCode.FAKE_AI_SCRIPT_INVALID,
            RunErrorCode.FAKE_AI_NO_MATCH
    );

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private BatonSecurityProperties securityProperties;

    @Autowired
    private AiConfigManagementService aiConfigManagementService;

    @BeforeEach
    void verifyIsolatedH2GuardAndResetTables() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            assertThat(meta.getDatabaseProductName()).as("接口测试必须只连接 H2 内存库").isEqualToIgnoringCase("H2");
            assertThat(meta.getURL()).startsWith("jdbc:h2:mem:").contains(ISOLATED_DB_NAME);
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    // ==================== 1. 29 项错误码字面表与枚举全集相等及 4 项测试专用码硬拦截核对 ====================

    @Test
    void docErrorStatusTableCoversAllErrorEnumsAndMatchesMapper() {
        Set<String> allEnumCodes = new LinkedHashSet<>();
        for (LinkErrorCode c : LinkErrorCode.values()) {
            allEnumCodes.add(c.name());
            assertThat(ExecutionPlanErrorMapper.statusOf(c).value())
                    .as("LinkErrorCode." + c.name())
                    .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
        }
        for (ExecutionPlanApiErrorCode c : ExecutionPlanApiErrorCode.values()) {
            allEnumCodes.add(c.name());
            assertThat(ExecutionPlanErrorMapper.statusOf(c).value())
                    .as("ExecutionPlanApiErrorCode." + c.name())
                    .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
        }
        for (RunErrorCode c : RunErrorCode.values()) {
            if (TEST_ONLY_RUN_ERROR_CODES.contains(c)) {
                assertThat(ExecutionPlanErrorMapper.isTestOnlyRunCode(c)).isTrue();
                assertThatThrownBy(() -> ExecutionPlanErrorMapper.statusOf(c))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> ExecutionPlanErrorMapper.statusOfCode(c.name()))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> ExecutionPlanErrorMapper.fromRun(new RunException(c, "test-only")))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> ExecutionPlanErrorMapper.runError(c, "test-only"))
                        .isInstanceOf(IllegalStateException.class);
            } else {
                assertThat(ExecutionPlanErrorMapper.isTestOnlyRunCode(c)).isFalse();
                allEnumCodes.add(c.name());
                assertThat(ExecutionPlanErrorMapper.statusOf(c).value())
                        .as("RunErrorCode." + c.name())
                        .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
            }
        }

        assertThat(TEST_ONLY_RUN_ERROR_CODES).hasSize(4);
        assertThat(DOC_ERROR_STATUS_TABLE).hasSize(37);
        assertThat(DOC_ERROR_STATUS_TABLE.values().stream().filter(s -> s == 400).count()).isEqualTo(14);
        assertThat(DOC_ERROR_STATUS_TABLE.values().stream().filter(s -> s == 404).count()).isEqualTo(7);
        assertThat(DOC_ERROR_STATUS_TABLE.values().stream().filter(s -> s == 409).count()).isEqualTo(14);
        assertThat(DOC_ERROR_STATUS_TABLE.values().stream().filter(s -> s == 502).count()).isEqualTo(2);
        assertThat(DOC_ERROR_STATUS_TABLE.keySet()).isEqualTo(allEnumCodes);
        assertThat(DOC_ERROR_STATUS_TABLE.keySet()).isEqualTo(ExecutionPlanErrorMapper.allReachableCodes());

        for (Map.Entry<String, Integer> entry : DOC_ERROR_STATUS_TABLE.entrySet()) {
            assertThat(ExecutionPlanErrorMapper.statusOfCode(entry.getKey()).value())
                    .as("statusOfCode(" + entry.getKey() + ")")
                    .isEqualTo(entry.getValue());
        }
        assertThatThrownBy(() -> ExecutionPlanErrorMapper.statusOfCode("UNKNOWN_CODE"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ==================== 2. 18 个样例定稿类型端到端接口与内核同源核对 ====================

    @Test
    void allSampleTypesPreviewPrepareListDetailAndPlanMatchReferenceKernel() throws Exception {
        List<String> finalizedTypes = importAndFinalizeSamplesAndGoal();
        assertThat(finalizedTypes).hasSize(18);

        LinkRuntimeService kernelService = new LinkRuntimeService(dataSource);
        List<String> expectedOrderIds = new ArrayList<>();

        for (int i = 0; i < finalizedTypes.size(); i++) {
            String entryType = finalizedTypes.get(i);
            String stage = "sample_stage_" + (i + 1);
            long identBefore = countRows("run_ident");
            long execBefore = countRows("run_execution");
            long planBefore = countRows("run_plan");

            // 1) POST /api/executions/preview：只读零写库
            ObjectNode previewReq = NF.objectNode();
            previewReq.put("entry_type", entryType);
            JsonNode previewResp = postJsonExpectOk("/api/executions/preview", previewReq);

            assertThat(fieldNamesOf(previewResp))
                    .containsExactly("linked", "entry_type", "dependencies", "plan", "plan_json");
            assertThat(previewResp.get("linked").asBoolean()).isTrue();
            assertThat(previewResp.get("entry_type").asText()).isEqualTo(entryType);
            assertThat(countRows("run_ident")).isEqualTo(identBefore);
            assertThat(countRows("run_execution")).isEqualTo(execBefore);
            assertThat(countRows("run_plan")).isEqualTo(planBefore);

            // 与内核同源输出逐项严格对比
            LinkCheckResult kernelCheck = kernelService.checkLink(entryType);
            ObjectNode expectedPlan = ExecutionPlanBuilder.build(kernelCheck);
            String expectedPlanJson = CanonicalJsonPrinter.printJsonNode(expectedPlan);
            ExecutionPlanValidator.validate(previewResp.get("plan"), true);
            assertThat(JsonResultComparator.equalsStrict(expectedPlan, previewResp.get("plan"))).isTrue();
            assertThat(previewResp.get("plan_json").asText()).isEqualTo(expectedPlanJson);

            // 2) POST /api/executions/prepare：带确认依据原子落表
            ObjectNode prepareReq = buildPrepareRequest(stage, entryType, expectedPlanJson);
            JsonNode prepareResp = postJsonExpectOk("/api/executions/prepare", prepareReq);
            assertThat(fieldNamesOf(prepareResp))
                    .containsExactly("linked", "execution", "plan", "plan_json");
            assertThat(prepareResp.get("linked").asBoolean()).isTrue();
            assertThat(JsonResultComparator.equalsStrict(expectedPlan, prepareResp.get("plan"))).isTrue();
            assertThat(prepareResp.get("plan_json").asText()).isEqualTo(expectedPlanJson);

            String expectedExecId = String.format("r%02d", i + 1);
            expectedOrderIds.add(expectedExecId);
            JsonNode execMeta = prepareResp.get("execution");
            assertThat(fieldNamesOf(execMeta)).containsExactly(
                    "execution_id", "root_instance_id", "stage", "entry_type", "entry_type_name",
                    "status", "has_plan", "created_at", "updated_at"
            );
            assertThat(execMeta.get("execution_id").asText()).isEqualTo(expectedExecId);
            assertThat(execMeta.get("root_instance_id").asText()).isEqualTo(expectedExecId);
            assertThat(execMeta.get("stage").asText()).isEqualTo(stage);
            assertThat(execMeta.get("entry_type").asText()).isEqualTo(entryType);
            assertThat(execMeta.get("entry_type_name").asText()).isNotBlank();
            assertThat(execMeta.get("status").asText()).isEqualTo("已就绪");
            assertThat(execMeta.get("has_plan").asBoolean()).isTrue();

            // 3) GET /api/executions/detail 与 GET /api/executions/plan
            JsonNode detailResp = getJsonExpectOk("/api/executions/detail?execution_id=" + expectedExecId);
            assertThat(fieldNamesOf(detailResp)).containsExactly("execution");
            assertThat(JsonResultComparator.equalsStrict(execMeta, detailResp.get("execution"))).isTrue();

            JsonNode planResp = getJsonExpectOk("/api/executions/plan?execution_id=" + expectedExecId);
            assertThat(fieldNamesOf(planResp))
                    .containsExactly("execution", "format_version", "plan_created_at", "plan", "plan_json");
            assertThat(planResp.get("format_version").asText()).isEqualTo("baton-plan/1");
            assertThat(JsonResultComparator.equalsStrict(expectedPlan, planResp.get("plan"))).isTrue();
            assertThat(planResp.get("plan_json").asText()).isEqualTo(expectedPlanJson);
        }

        // 4) GET /api/executions：按 id DESC 最新在前排列，且支持 status 筛选
        JsonNode listAll = getJsonExpectOk("/api/executions");
        assertThat(fieldNamesOf(listAll)).containsExactly("executions");
        assertThat(listAll.get("executions")).hasSize(18);
        assertThat(listAll.get("executions").get(0).get("execution_id").asText()).isEqualTo("r18");
        assertThat(listAll.get("executions").get(17).get("execution_id").asText()).isEqualTo("r01");

        JsonNode listPlanned = getJsonExpectOk("/api/executions?status=已就绪");
        assertThat(listPlanned.get("executions")).hasSize(18);
        JsonNode listEnded = getJsonExpectOk("/api/executions?status=已结束");
        assertThat(listEnded.get("executions")).isEmpty();
        JsonNode listEmptyFilter = getJsonExpectOk("/api/executions?status=");
        assertThat(listEmptyFilter.get("executions")).hasSize(18);

        // 5) 不同 JVM 默认时区下 DATETIME 字面时间零偏移核对
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("UPDATE run_execution SET created_at = '2026-05-06 07:08:09', "
                    + "updated_at = '2026-05-06 07:08:10' WHERE ident = 'r01'");
            stmt.executeUpdate("UPDATE run_plan SET created_at = '2026-05-06 07:08:11' "
                    + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = 'r01')");
        }
        TimeZone origTz = TimeZone.getDefault();
        try {
            for (String tzId : List.of("UTC", "Asia/Shanghai", "America/Los_Angeles")) {
                TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                JsonNode p = getJsonExpectOk("/api/executions/plan?execution_id=r01");
                assertThat(p.path("execution").path("created_at").asText()).isEqualTo("2026-05-06T07:08:09");
                assertThat(p.path("execution").path("updated_at").asText()).isEqualTo("2026-05-06T07:08:10");
                assertThat(p.path("plan_created_at").asText()).isEqualTo("2026-05-06T07:08:11");
            }
        } finally {
            TimeZone.setDefault(origTz);
        }
    }

    // ==================== 3. L1 / L2 链接未通过返回 200 linked:false 零写库 ====================

    @Test
    void linkCheckFailureScenariosReturnHttp200LinkedFalseWithoutConsumingRunIdent() throws Exception {
        // 场景 A & B & C 共用预置：正常叶节点 v1/v2、损坏中间节点（指向草稿与不存在版本）、菱形多版本冲突顶层
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/lchk/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "叶子",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "初版" }
                      ]
                    },
                    {
                      "identifier": "def/lchk/leaf",
                      "version": 2,
                      "upgrade_reason": "自身修改",
                      "name": "叶子",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二版" }
                      ]
                    },
                    {
                      "identifier": "def/lchk/left",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "左支",
                      "sentence": "{a}。",
                      "fields": [
                        { "identifier": "a", "name": "左叶", "quantity": "必填", "type": "def/lchk/leaf@1" }
                      ]
                    },
                    {
                      "identifier": "def/lchk/right",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "右支",
                      "sentence": "{b}。",
                      "fields": [
                        { "identifier": "b", "name": "右叶", "quantity": "必填", "type": "def/lchk/leaf@2" }
                      ]
                    },
                    {
                      "identifier": "def/lchk/diamond",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "菱形冲突入口",
                      "sentence": "{l}，{r}。",
                      "fields": [
                        { "identifier": "l", "name": "左", "quantity": "必填", "type": "def/lchk/left@1" },
                        { "identifier": "r", "name": "右", "quantity": "必填", "type": "def/lchk/right@1" }
                      ]
                    }
                  ],
                  "corrupted_finalized": [
                    {
                      "identifier": "def/lchk/broken",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "锁定损坏入口",
                      "sentence": "{d}。",
                      "fields": [
                        { "identifier": "d", "name": "未锁定字段", "quantity": "必填", "type": "def/lchk/unfinalized_draft" }
                      ]
                    }
                  ]
                }
                """;
        LinkStateSeeder.seed(dataSource, MAPPER.readTree(seedJson), true, "link.check");

        // 1) L1：入口版本自身不存在
        JsonNode l1Missing = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/lchk/leaf@99\"}"));
        assertThat(fieldNamesOf(l1Missing)).containsExactly("linked", "outcome", "problems");
        assertThat(l1Missing.get("linked").asBoolean()).isFalse();
        assertThat(l1Missing.get("outcome").asText()).isEqualTo("执行未开始");
        assertThat(l1Missing.get("problems")).hasSize(1);
        assertThat(l1Missing.get("problems").get(0).get("rule").asText()).isEqualTo("L1");
        assertThat(l1Missing.get("problems").get(0).get("at").asText()).isEqualTo("def/lchk/leaf@99");
        assertThat(l1Missing.get("problems").get(0).get("target").asText()).isEqualTo("def/lchk/leaf@99");

        // 2) L1：已定稿版本内部成员引用未定稿草稿
        JsonNode l1Corrupted = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/lchk/broken@1\"}"));
        assertThat(l1Corrupted.get("linked").asBoolean()).isFalse();
        assertThat(l1Corrupted.get("problems")).hasSize(1);
        assertThat(l1Corrupted.get("problems").get(0).get("rule").asText()).isEqualTo("L1");
        assertThat(l1Corrupted.get("problems").get(0).get("at").asText()).isEqualTo("def/lchk/broken@1#d");
        assertThat(l1Corrupted.get("problems").get(0).get("target").asText()).isEqualTo("def/lchk/unfinalized_draft");

        // 3) L2：菱形依赖同一类型出现两个不同版本
        JsonNode l2Diamond = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/lchk/diamond@1\"}"));
        assertThat(l2Diamond.get("linked").asBoolean()).isFalse();
        assertThat(l2Diamond.get("problems")).hasSize(1);
        JsonNode p = l2Diamond.get("problems").get(0);
        assertThat(fieldNamesOf(p))
                .containsExactly("rule", "kind", "at", "conflict_type", "versions", "hand_to", "outcome");
        assertThat(p.get("rule").asText()).isEqualTo("L2");
        assertThat(p.get("at").asText()).isEqualTo("def/lchk/diamond@1");
        assertThat(p.get("conflict_type").asText()).isEqualTo("def/lchk/leaf");
        assertThat(p.get("versions").get(0).asInt()).isEqualTo(1);
        assertThat(p.get("versions").get(1).asInt()).isEqualTo(2);

        // 零写库与零 run_ident 消耗证明
        assertThat(countRows("run_ident")).isZero();
        assertThat(countRows("run_execution")).isZero();
        assertThat(countRows("run_plan")).isZero();

        JsonNode okPrev = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/lchk/leaf@2\"}"));
        JsonNode okPrep = postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest("ok_stage", "def/lchk/leaf@2", okPrev.get("plan_json").asText()));
        assertThat(okPrep.path("execution").path("execution_id").asText()).isEqualTo("r01");
    }

    // ==================== 4. V9 标为不再推荐 + 级联升版 + 作废后计划快照逐字节不变 ====================

    @Test
    void v9SavedPlanSnapshotRemainsByteIdenticalAfterDeprecationCascadeUpgradeAndVoiding() throws Exception {
        importAndFinalizeSamplesAndGoal();

        // 1) 为 milestone@1 预览并准备执行保存为 r01
        JsonNode prev1 = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/sample/param/milestone@1\"}"));
        String originalPlanJson = prev1.get("plan_json").asText();
        JsonNode originalPlan = prev1.get("plan");
        assertThat(findStaticTypeDeprecated(originalPlan, "def/sample/basic/person@1")).isFalse();

        JsonNode prep1 = postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest("ms_stage", "def/sample/param/milestone@1", originalPlanJson));
        assertThat(prep1.path("execution").path("execution_id").asText()).isEqualTo("r01");

        // 2) 将 person@1 标为不再推荐
        postJsonExpectOk("/api/type-library/versions/deprecate",
                MAPPER.readTree("{\"name\":\"def/sample/basic/person@1\"}"));

        // 3) 新建设计修改 person 并定稿生成 person@2，触发 task@2、milestone@2 自动级联升级
        postJsonExpectOk("/api/type-library/designs", MAPPER.readTree("{\"name\":\"V9演进人员\"}"));
        JsonNode draftCreated = postJsonExpectOk("/api/type-library/drafts",
                MAPPER.readTree("{\"design\":\"V9演进人员\",\"identifier\":\"def/sample/basic/person\"}"));
        ObjectNode updatedPerson = draftCreated.get("entry").deepCopy();
        updatedPerson.put("description", "二版人员说明");
        ObjectNode saveReq = NF.objectNode();
        saveReq.put("design", "V9演进人员");
        saveReq.set("entry", updatedPerson);
        mockMvc.perform(put("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(saveReq)))
                .andExpect(status().isOk());
        JsonNode finResp = postJsonExpectOk("/api/type-library/designs/finalize",
                MAPPER.readTree("{\"design\":\"V9演进人员\"}"));
        assertThat(finResp.path("finalized").asBoolean()).isTrue();

        // 4) 为新级联出的 milestone@2 准备执行 r02，并将 r01 作废（superseded_by = r02）
        JsonNode prev2 = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/sample/param/milestone@2\"}"));
        JsonNode prep2 = postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest("ms_stage", "def/sample/param/milestone@2", prev2.get("plan_json").asText()));
        assertThat(prep2.path("execution").path("execution_id").asText()).isEqualTo("r02");

        ObjectNode voidReq = buildVoidRequest("r01", "r02", "ms_stage", "def/sample/param/milestone@1", "已就绪");
        JsonNode voidResp = postJsonExpectOk("/api/executions/void", voidReq);
        JsonNode voidedMeta = voidResp.get("execution");
        assertThat(fieldNamesOf(voidedMeta)).containsExactly(
                "execution_id", "root_instance_id", "stage", "entry_type", "entry_type_name",
                "status", "outcome", "superseded_by", "has_plan", "created_at", "updated_at", "ended_at"
        );
        assertThat(voidedMeta.get("status").asText()).isEqualTo("已结束");
        assertThat(voidedMeta.get("outcome").asText()).isEqualTo("已作废");
        assertThat(voidedMeta.get("superseded_by").asText()).isEqualTo("r02");
        assertThat(voidedMeta.get("has_plan").asBoolean()).isTrue();

        // 5) 此时实时重跑 milestone@1 预览，person@1.deprecated 已为 true
        JsonNode rePreview = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/sample/param/milestone@1\"}"));
        assertThat(findStaticTypeDeprecated(rePreview.get("plan"), "def/sample/basic/person@1")).isTrue();
        assertThat(rePreview.get("plan_json").asText()).isNotEqualTo(originalPlanJson);

        // 6) 读取已作废执行 r01 的计划快照：必须直接读自 run_plan.plan_json，与保存那一刻逐字节一致（person@1.deprecated 仍为 false）
        JsonNode savedPlanResp = getJsonExpectOk("/api/executions/plan?execution_id=r01");
        assertThat(savedPlanResp.path("execution").path("status").asText()).isEqualTo("已结束");
        assertThat(savedPlanResp.path("execution").path("outcome").asText()).isEqualTo("已作废");
        assertThat(savedPlanResp.path("execution").path("superseded_by").asText()).isEqualTo("r02");
        assertThat(savedPlanResp.get("plan_json").asText()).isEqualTo(originalPlanJson);
        assertThat(JsonResultComparator.equalsStrict(originalPlan, savedPlanResp.get("plan"))).isTrue();
        assertThat(findStaticTypeDeprecated(savedPlanResp.get("plan"), "def/sample/basic/person@1")).isFalse();
    }

    // ==================== 5. 准备执行确认依据 expected_preview 格式反例与 409 防过期核对 ====================

    @Test
    void prepareExecutionConfirmationBasisFormatAndStaleConflictProof() throws Exception {
        importAndFinalizeSamplesAndGoal();
        JsonNode validPrev = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/sample/param/milestone@1\"}"));
        String validPlanJson = validPrev.get("plan_json").asText();

        // ① 格式反例（400）
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\"}",
                400, "FORMAT_KEY_MISSING");
        for (String badPreviewVal : List.of("null", "{}", "[]", "\"str\"", "123", "true")) {
            postRawExpectError("/api/executions/prepare",
                    "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":" + badPreviewVal + "}",
                    400, "FORMAT_STRUCTURE_INVALID");
        }
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":{\"entry_type\":\"def/sample/param/milestone@1\",\"plan_json\":\"{}\",\"extra\":1}}",
                400, "FORMAT_KEY_UNKNOWN");
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":{\"entry_type\":\"def/sample/param/milestone@1\"}}",
                400, "FORMAT_KEY_MISSING");
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":{\"plan_json\":\"{}\"}}",
                400, "FORMAT_KEY_MISSING");
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":{\"entry_type\":null,\"plan_json\":\"{}\"}}",
                400, "FORMAT_STRUCTURE_INVALID");
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":{\"entry_type\":\"def/goal/goal@1\",\"plan_json\":\"{}\"}}",
                400, "FORMAT_VALUE_INVALID");
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":\"s1\",\"entry_type\":\"def/sample/param/milestone@1\",\"expected_preview\":{\"entry_type\":\"def/sample/param/milestone@1\",\"plan_json\":\"   \\n\\t  \"}}",
                400, "FORMAT_VALUE_INVALID");

        // ② 409 PLAN_PREVIEW_STALE 过期冲突（3 种场景，均零标识消耗）
        // 场景 A：篡改 plan_json 内容
        ObjectNode tampered = buildPrepareRequest("s1", "def/sample/param/milestone@1",
                validPlanJson.replace("\"deprecated\": false", "\"deprecated\": true"));
        postJsonExpectError("/api/executions/prepare", tampered, 409, "PLAN_PREVIEW_STALE");

        // 场景 B：目标版本链接校验未通过（L1）
        ObjectNode unlinked = buildPrepareRequest("s1", "def/sample/param/milestone@99", validPlanJson);
        postJsonExpectError("/api/executions/prepare", unlinked, 409, "PLAN_PREVIEW_STALE");

        // 场景 C：预览后依赖版本 person@1 被先行标为不再推荐
        postJsonExpectOk("/api/type-library/versions/deprecate",
                MAPPER.readTree("{\"name\":\"def/sample/basic/person@1\"}"));
        ObjectNode staleAfterDeprecate = buildPrepareRequest("s1", "def/sample/param/milestone@1", validPlanJson);
        postJsonExpectError("/api/executions/prepare", staleAfterDeprecate, 409, "PLAN_PREVIEW_STALE");

        assertThat(countRows("run_ident")).isZero();
        assertThat(countRows("run_execution")).isZero();
        assertThat(countRows("run_plan")).isZero();

        // 刷新预览后提交成功，分配到的第一个标识确为 r01
        JsonNode refreshedPrev = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/sample/param/milestone@1\"}"));
        JsonNode okPrep = postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest("s1", "def/sample/param/milestone@1", refreshedPrev.get("plan_json").asText()));
        assertThat(okPrep.path("execution").path("execution_id").asText()).isEqualTo("r01");
    }

    // ==================== 6. 作废执行确认依据 expected_current 格式反例与 409 防并发覆盖 ====================

    @Test
    void voidExecutionConfirmationBasisFormatAndConcurrentStateChangeProof() throws Exception {
        importAndFinalizeSamplesAndGoal();
        JsonNode prev = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/goal/goal@1\"}"));
        postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest("goal", "def/goal/goal@1", prev.get("plan_json").asText()));
        postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest("goal", "def/goal/goal@1", prev.get("plan_json").asText()));

        // ① 格式反例（400）
        postRawExpectError("/api/executions/void", "{\"execution_id\":\"r01\"}", 400, "FORMAT_KEY_MISSING");
        for (String badCur : List.of("null", "{}", "[]", "\"str\"", "123", "false")) {
            postRawExpectError("/api/executions/void",
                    "{\"execution_id\":\"r01\",\"expected_current\":" + badCur + "}",
                    400, "FORMAT_STRUCTURE_INVALID");
        }
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\",\"extra\":1}}",
                400, "FORMAT_KEY_UNKNOWN");
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\"}}",
                400, "FORMAT_KEY_MISSING");
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":null}}",
                400, "FORMAT_STRUCTURE_INVALID");
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"Bad-Stage\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "FORMAT_VALUE_INVALID");
        for (String badType : List.of("\"def/core/text\"", "\"def/goal/goal\"", "\"{dyn}\"", "123")) {
            postRawExpectError("/api/executions/void",
                    "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":" + badType + ",\"status\":\"已就绪\"}}",
                    400, "FORMAT_VALUE_INVALID");
        }
        for (String badStatus : List.of("\"进行中\"", "\"PLANNED\"", "123")) {
            postRawExpectError("/api/executions/void",
                    "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":" + badStatus + "}}",
                    400, "FORMAT_VALUE_INVALID");
        }

        // ② 409 EXECUTION_STATE_CHANGED 与 409 EXECUTION_ALREADY_ENDED 防覆盖证明
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r01", null, "other_stage", "def/goal/goal@1", "已就绪"),
                409, "EXECUTION_STATE_CHANGED");
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r01", null, "goal", "def/goal/effect@1", "已就绪"),
                409, "EXECUTION_STATE_CHANGED");

        // 第一次合法作废 r01（记录 superseded_by = r02），并固定 ended_at 以验证后续冲突不覆盖
        postJsonExpectOk("/api/executions/void",
                buildVoidRequest("r01", "r02", "goal", "def/goal/goal@1", "已就绪"));
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("UPDATE run_execution SET ended_at = '2026-06-01 12:00:00' WHERE ident = 'r01'");
        }

        // 并发落后者仍携带旧状态 "已就绪"（且不带 superseded_by）请求作废 -> 409 EXECUTION_STATE_CHANGED，原数据零覆盖
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r01", null, "goal", "def/goal/goal@1", "已就绪"),
                409, "EXECUTION_STATE_CHANGED");
        JsonNode afterConflict = getJsonExpectOk("/api/executions/detail?execution_id=r01").get("execution");
        assertThat(afterConflict.get("ended_at").asText()).isEqualTo("2026-06-01T12:00:00");
        assertThat(afterConflict.get("superseded_by").asText()).isEqualTo("r02");

        // 携带当前真实状态 "已结束" 再次请求作废 -> 409 EXECUTION_ALREADY_ENDED，原数据零覆盖
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r01", null, "goal", "def/goal/goal@1", "已结束"),
                409, "EXECUTION_ALREADY_ENDED");
        JsonNode afterAlreadyEnded = getJsonExpectOk("/api/executions/detail?execution_id=r01").get("execution");
        assertThat(afterAlreadyEnded.get("ended_at").asText()).isEqualTo("2026-06-01T12:00:00");
        assertThat(afterAlreadyEnded.get("superseded_by").asText()).isEqualTo("r02");
    }

    // ==================== 7. 全部 14 类输入反例、65 字符列宽回滚原子性、无计划执行与令牌鉴权 ====================

    @Test
    void strictInputNegativeCasesRollbackAtomicityAndAuthGuard() throws Exception {
        importAndFinalizeSamplesAndGoal();
        JsonNode prev = postJsonExpectOk("/api/executions/preview",
                MAPPER.readTree("{\"entry_type\":\"def/goal/goal@1\"}"));
        String validPlanJson = prev.get("plan_json").asText();

        // 1) 底层字节与严格 JSON：空体、非法 UTF-8、UTF-8 BOM、重复键、尾部多余内容、顶层非对象/空对象
        for (String path : List.of("/api/executions/preview", "/api/executions/prepare", "/api/executions/void")) {
            postBytesExpectError(path, new byte[0], 400, "FORMAT_STRUCTURE_INVALID");
            postBytesExpectError(path, new byte[]{(byte) 0xFF, (byte) 0xFE}, 400, "FORMAT_STRUCTURE_INVALID");
            byte[] withBom = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'};
            postBytesExpectError(path, withBom, 400, "FORMAT_STRUCTURE_INVALID");
            for (String nonObj : List.of("[]", "\"x\"", "123", "null", "{}")) {
                postRawExpectError(path, nonObj, 400, "FORMAT_STRUCTURE_INVALID");
            }
        }
        postRawExpectError("/api/executions/preview",
                "{\"entry_type\":\"def/goal/goal@1\",\"entry_type\":\"def/goal/goal@1\"}",
                400, "FORMAT_STRUCTURE_INVALID");
        postRawExpectError("/api/executions/preview",
                "{\"entry_type\":\"def/goal/goal@1\"} 123",
                400, "FORMAT_STRUCTURE_INVALID");

        // 2) 属性值为 null / 空数组 / 空对象
        postRawExpectError("/api/executions/preview", "{\"entry_type\":null}", 400, "FORMAT_STRUCTURE_INVALID");
        postRawExpectError("/api/executions/prepare",
                "{\"stage\":null,\"entry_type\":\"def/goal/goal@1\",\"expected_preview\":{\"entry_type\":\"def/goal/goal@1\",\"plan_json\":\"{}\"}}",
                400, "FORMAT_STRUCTURE_INVALID");
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"superseded_by\":null,\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "FORMAT_STRUCTURE_INVALID");

        // 3) 夹带测试专用 "state" 键或其他未知顶层键
        postRawExpectError("/api/executions/preview",
                "{\"state\":{},\"entry_type\":\"def/goal/goal@1\"}", 400, "FORMAT_KEY_UNKNOWN");
        postRawExpectError("/api/executions/preview",
                "{\"state\":{\"finalized\":[]},\"entry_type\":\"def/goal/goal@1\"}", 400, "FORMAT_KEY_UNKNOWN");
        postRawExpectError("/api/executions/prepare",
                "{\"state\":{\"allocated_ids\":[\"r01\"]},\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"expected_preview\":{\"entry_type\":\"def/goal/goal@1\",\"plan_json\":\"{}\"}}",
                400, "FORMAT_KEY_UNKNOWN");
        postRawExpectError("/api/executions/void",
                "{\"foo\":\"bar\",\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "FORMAT_KEY_UNKNOWN");

        // 4) 缺少必填顶层键
        postRawExpectError("/api/executions/prepare",
                "{\"entry_type\":\"def/goal/goal@1\",\"expected_preview\":{\"entry_type\":\"def/goal/goal@1\",\"plan_json\":\"{}\"}}",
                400, "FORMAT_KEY_MISSING");
        postRawExpectError("/api/executions/void",
                "{\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "FORMAT_KEY_MISSING");

        // 5) stage 词法非法
        for (String badStage : List.of("\"\"", "\"Stage\"", "\"1abc\"", "\"a-b\"", "123", "1e400")) {
            postRawExpectError("/api/executions/prepare",
                    "{\"stage\":" + badStage + ",\"entry_type\":\"def/goal/goal@1\",\"expected_preview\":{\"entry_type\":\"def/goal/goal@1\",\"plan_json\":\"{}\"}}",
                    400, "IDENTIFIER_INVALID");
        }

        // 6) entry_type 词法、内置类型与未定稿边界
        for (String path : List.of("/api/executions/preview", "/api/executions/prepare")) {
            String prefix = path.endsWith("/prepare")
                    ? "{\"stage\":\"goal\",\"expected_preview\":{\"entry_type\":\"x\",\"plan_json\":\"{}\"},\"entry_type\":"
                    : "{\"entry_type\":";
            for (String badType : List.of("\"{scene}\"", "\"abc\"", "123", "1e400")) {
                postRawExpectError(path, prefix + badType + "}", 400, "TYPE_INVALID");
            }
            for (String builtin : List.of("\"def/core/text\"", "\"def/core/composite_type_def\"")) {
                postRawExpectError(path, prefix + builtin + "}", 400, "TYPE_BUILTIN");
            }
            postRawExpectError(path, prefix + "\"def/goal/goal\"}", 400, "NOT_FINALIZED");
        }

        // 7) 65 字符合法 stage 触发 409 STORAGE_CONFLICT 写事务完整回滚，零 run_ident 消耗
        String stage65 = "s" + "a".repeat(64);
        assertThat(stage65).hasSize(65);
        postJsonExpectError("/api/executions/prepare",
                buildPrepareRequest(stage65, "def/goal/goal@1", validPlanJson),
                409, "STORAGE_CONFLICT");
        assertThat(countRows("run_ident")).as("65 字符 stage 列宽超长回滚后 run_ident 必须零新增").isZero();
        assertThat(countRows("run_execution")).isZero();
        assertThat(countRows("run_plan")).isZero();

        // 紧接着 64 字符边界 stage 成功落库并精确拿到 r01
        String stage64 = "s" + "a".repeat(63);
        JsonNode prepOk = postJsonExpectOk("/api/executions/prepare",
                buildPrepareRequest(stage64, "def/goal/goal@1", validPlanJson));
        assertThat(prepOk.path("execution").path("execution_id").asText()).isEqualTo("r01");

        // 8) execution_id 与 superseded_by 边界
        for (String getPath : List.of("/api/executions/detail", "/api/executions/plan")) {
            getExpectError(getPath, 400, "EXECUTION_ID_INVALID");
            getExpectError(getPath + "?execution_id=", 400, "EXECUTION_ID_INVALID");
            getExpectError(getPath + "?execution_id=r_1", 400, "EXECUTION_ID_INVALID");
            getExpectError(getPath + "?execution_id=1r", 400, "EXECUTION_ID_INVALID");
            getExpectError(getPath + "?execution_id=r99", 404, "EXECUTION_NOT_FOUND");
            getExpectError(getPath + "?execution_id=r" + "a".repeat(32), 404, "EXECUTION_NOT_FOUND");
        }
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r_1\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "EXECUTION_ID_INVALID");
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"superseded_by\":\"1bad\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "EXECUTION_ID_INVALID");
        postRawExpectError("/api/executions/void",
                "{\"execution_id\":\"r01\",\"superseded_by\":\"r01\",\"expected_current\":{\"stage\":\"goal\",\"entry_type\":\"def/goal/goal@1\",\"status\":\"已就绪\"}}",
                400, "FORMAT_VALUE_INVALID");
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r99", null, "goal", "def/goal/goal@1", "已就绪"),
                404, "EXECUTION_NOT_FOUND");
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r" + "a".repeat(32), null, "goal", "def/goal/goal@1", "已就绪"),
                404, "EXECUTION_NOT_FOUND");
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r01", "r99", stage64, "def/goal/goal@1", "已就绪"),
                404, "EXECUTION_NOT_FOUND");
        postJsonExpectError("/api/executions/void",
                buildVoidRequest("r01", "r" + "a".repeat(32), stage64, "def/goal/goal@1", "已就绪"),
                404, "EXECUTION_NOT_FOUND");

        // 9) 底层预置无计划的 "已创建" 态执行：/detail 返回 200 has_plan:false，/plan 返回 404 PLAN_NOT_FOUND
        ExecutionRecord createdNoPlan = new LinkRuntimeService(dataSource)
                .createExecution("raw_stage", "def/goal/goal@1");
        assertThat(createdNoPlan.executionId()).isEqualTo("r02");
        JsonNode noPlanDetail = getJsonExpectOk("/api/executions/detail?execution_id=r02").get("execution");
        assertThat(noPlanDetail.get("status").asText()).isEqualTo("已创建");
        assertThat(noPlanDetail.get("has_plan").asBoolean()).isFalse();
        assertThat(noPlanDetail.has("outcome")).isFalse();
        assertThat(noPlanDetail.has("ended_at")).isFalse();
        getExpectError("/api/executions/plan?execution_id=r02", 404, "PLAN_NOT_FOUND");

        // 10) 列表状态筛选参数非法
        getExpectError("/api/executions?status=进行中", 400, "FORMAT_VALUE_INVALID");

        // 11) ApiTokenAuthFilter 令牌鉴权保护 /api/executions/*
        String previousToken = securityProperties.getApiToken();
        try {
            securityProperties.setApiToken("step-34-exec-token");
            mockMvc.perform(get("/api/executions"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(post("/api/executions/preview")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"entry_type\":\"def/goal/goal@1\"}"))
                    .andExpect(status().isUnauthorized());

            mockMvc.perform(get("/api/executions")
                            .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "step-34-exec-token"))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/executions")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer step-34-exec-token"))
                    .andExpect(status().isOk());
        } finally {
            securityProperties.setApiToken(previousToken);
        }
    }

    // ==================== 8. 多层复合样例抽取、Unicode 码点、遗漏重生成、未归属消去/上报与待引导暂停 ====================

    @Test
    void startResumeAndRuntimeViewCoverMultiLayerSamplesUnicodeRegenerationAndPause() throws Exception {
        importAndFinalizeSamplesAndGoal();

        try (LocalOpenAiStub stub = new LocalOpenAiStub(this::handleMultiLayerPortfolioPrompt)) {
            ExecutionPlanConcurrencyTest.registerDefaultOpenAiStubModel(aiConfigManagementService, stub.baseUrl());

            // ---------- 子场景 A：def/sample/param/portfolio@1（多层复合树，2 份含 🚀 素材，省略 model_instance） ----------
            String pfExecId = previewAndPrepare("pf_stage", "def/sample/param/portfolio@1");
            assertThat(pfExecId).isEqualTo("r01");

            // 尚未启动时 GET /api/executions/runtime 返回 200 空运行态（省略 active_root_instance_id 与 rendered_root）
            JsonNode preStartRt = getJsonExpectOk("/api/executions/runtime?execution_id=" + pfExecId);
            assertThat(fieldNamesOf(preStartRt)).containsExactly(
                    "execution", "type_metadata", "material_docs", "instances",
                    "problems", "unassigned", "annotations", "ai_call_summary", "ai_call_logs"
            );
            assertThat(preStartRt.path("execution").path("status").asText()).isEqualTo("已就绪");
            assertThat(preStartRt.path("instances")).isEmpty();
            assertThat(preStartRt.path("annotations")).isEmpty();
            assertThat(preStartRt.path("ai_call_summary").path("total_calls").asInt()).isZero();

            String pfDoc1 = "🚀项目集总览：本年度项目集归属星瀚科技统筹推进。核心项目档【🚀天枢引擎专项：由发起组织星瀚科技立项，"
                    + "执行班组｛核心架构组：组员甲（林晓峰🚀，32岁，身高1.78米，生于1994-05-10，正式会员，外号：晓峰）；"
                    + "组员乙（陈予安，29岁，非会员）；由组长林晓峰统管，副组长陈予安协助，班组标签含研发｝承接，"
                    + "当前处在执行期，项目截止日2026-12-31，核定经费120万元，重点方向聚焦研发；"
                    + "下设里程碑一〖首期底座交付节点，到期日2026-11-30，节点成本80万元，"
                    + "含子任务〈完成内核联调工作，指派林晓峰执行，计划收官2026-11-20，按开工后3天提醒〉〗】。";
            String pfDoc2 = "补充🚀纪要：全部时间与经费口径均已按人民币复核确认。";

            ObjectNode pfStartReq = buildStartRawDocsRequest(
                    pfExecId,
                    "pf_stage",
                    "def/sample/param/portfolio@1",
                    "已就绪",
                    pfDoc1,
                    pfDoc2,
                    null // 省略 model_instance -> 自动采用系统默认启用可用模型 local-openai-default
            );
            JsonNode pfStartResp = postJsonExpectOk("/api/executions/start", pfStartReq);
            JsonNode pfGetResp = getJsonExpectOk("/api/executions/runtime?execution_id=" + pfExecId);
            assertThat(JsonResultComparator.equalsStrict(pfStartResp, pfGetResp))
                    .as("/start 返回的 200 运行态对象须与 GET /runtime 完全同构逐项一致")
                    .isTrue();

            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(pfGetResp);
            assertThat(fieldNamesOf(pfGetResp)).containsExactly(
                    "execution", "active_root_instance_id", "rendered_root", "type_metadata",
                    "material_docs", "instances", "problems", "unassigned", "annotations",
                    "ai_call_summary", "ai_call_logs"
            );
            assertThat(pfGetResp.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(pfGetResp.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(pfGetResp.path("active_root_instance_id").asText()).isEqualTo(pfExecId);
            assertThat(pfGetResp.path("instances")).hasSize(7); // portfolio, project, team, 2x person, milestone, task
            assertThat(fieldNamesOf(pfGetResp.get("type_metadata"))).containsExactlyInAnyOrder(
                    "def/sample/param/portfolio@1",
                    "def/sample/param/project@1",
                    "def/sample/list/team@1",
                    "def/sample/basic/person@1",
                    "def/sample/param/milestone@1",
                    "def/sample/param/task@1"
            );

            // 核对嵌套对象固定键序、InstanceSentenceRenderer 单源逐字一致与 🚀 之后 1-based Unicode 码点切片一致
            assertRuntimeSentencesAndUnicodeSlicesMatchSingleSource(pfExecId, pfGetResp);
            assertThat(pfGetResp.path("material_docs")).hasSize(2);
            assertThat(fieldNamesOf(pfGetResp.path("material_docs").get(0)))
                    .containsExactly("doc", "doc_no", "source", "char_count", "created_at", "content");
            assertThat(pfGetResp.path("material_docs").get(0).path("source").asText()).isEqualTo("原始数据");
            assertThat(pfGetResp.path("material_docs").get(1).path("source").asText()).isEqualTo("用户补充");

            assertThat(fieldNamesOf(pfGetResp.get("ai_call_summary"))).containsExactly(
                    "total_calls", "cache_hit_calls", "model_invoked_calls", "succeeded_calls", "failed_calls"
            );
            assertThat(pfGetResp.path("ai_call_logs")).isNotEmpty();
            for (JsonNode log : pfGetResp.path("ai_call_logs")) {
                assertThat(fieldNamesOf(log)).containsExactly(
                        "seq", "log_id", "call_kind", "prompt_version", "instance_key",
                        "provider_type", "model_id", "cache_hit", "fingerprint",
                        "instance_position", "status", "duration_ms", "created_at", "prompt", "reply"
                );
                assertThat(log.path("instance_key").asText()).isEqualTo("local-openai-default");
                assertThat(log.path("provider_type").asText()).isEqualTo("openai");
                assertThat(log.path("model_id").asText()).isEqualTo("gpt-4o-mini-stub");
                assertThat(log.path("duration_ms").asLong()).isGreaterThanOrEqualTo(0L);
            }

            // ---------- 子场景 B：def/sample/list/team@1（子层未归属消去 + 根级未归属上报 + 遗漏触发单次作废重生成 + ai_cache 命中） ----------
            stub.setHandler(this::handleTeamRegenAndUnassignedPrompt);
            String teamExecId = previewAndPrepare("team_stage", "def/sample/list/team@1");
            String teamDoc1 = "【档头🚀待查】🚀星火攻坚团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；"
                    + "组员二（陈予安，非会员，暂无副手）。";
            String teamDoc2 = "补充🚀职能标签说明：本团队标签归属研发。";

            JsonNode teamRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    teamExecId,
                    "team_stage",
                    "def/sample/list/team@1",
                    "已就绪",
                    teamDoc1,
                    teamDoc2,
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(teamRt);
            assertThat(teamRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(teamRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertRuntimeSentencesAndUnicodeSlicesMatchSingleSource(teamExecId, teamRt);

            // 旧根实例（teamExecId）与两个旧成员子实例已被作废，新根实例存活且包含“标签：研发”
            String newActiveRootId = teamRt.path("active_root_instance_id").asText();
            assertThat(newActiveRootId).isNotEqualTo(teamExecId);
            assertThat(teamRt.path("rendered_root").asText()).contains("星火攻坚团队").contains("标签：研发。");

            List<JsonNode> voidedInstances = new ArrayList<>();
            List<JsonNode> activeInstances = new ArrayList<>();
            JsonNode voidedOldRoot = null;
            for (JsonNode inst : teamRt.path("instances")) {
                if (inst.path("voided").asBoolean()) {
                    voidedInstances.add(inst);
                    if (teamExecId.equals(inst.path("instance_id").asText())) {
                        voidedOldRoot = inst;
                    }
                } else {
                    activeInstances.add(inst);
                }
            }
            assertThat(voidedInstances).hasSize(3);
            assertThat(activeInstances).hasSize(3);
            assertThat(voidedOldRoot).isNotNull();
            assertThat(voidedOldRoot.path("void_reason").asText()).isEqualTo("因问题 p1 重新生成");
            assertThat(voidedOldRoot.path("voided_by").asText()).isEqualTo(newActiveRootId);

            // 重生成期间未受遗漏影响的调用命中 ai_cache（cache_hit: true，duration_ms == 0）
            assertThat(teamRt.path("ai_call_summary").path("cache_hit_calls").asInt()).isGreaterThanOrEqualTo(5);
            boolean sawCacheHitLog = false;
            for (JsonNode log : teamRt.path("ai_call_logs")) {
                if (log.path("cache_hit").asBoolean()) {
                    sawCacheHitLog = true;
                    assertThat(log.path("duration_ms").asLong()).isZero();
                }
            }
            assertThat(sawCacheHitLog).isTrue();

            // 未归属汇总（只增不删）：旧子实例与重生成后的新子实例各自产生的“担任负责人”均被对应父层 team#leader 覆盖消去（已消去），
            // 新根实例“【档头🚀待查】”上报为未归属问题（已上报），共 3 条记录
            assertThat(teamRt.path("unassigned")).hasSize(3);
            JsonNode activeEliminatedRow = null;
            JsonNode reportedRow = null;
            int eliminatedCount = 0;
            for (JsonNode u : teamRt.path("unassigned")) {
                if ("已消去".equals(u.path("status").asText())) {
                    eliminatedCount++;
                    if (newActiveRootId.equals(u.path("eliminated_by_instance_id").asText())) {
                        activeEliminatedRow = u;
                    }
                } else if ("已上报".equals(u.path("status").asText())) {
                    reportedRow = u;
                }
            }
            assertThat(eliminatedCount).isEqualTo(2);
            assertThat(activeEliminatedRow).isNotNull();
            assertThat(fieldNamesOf(activeEliminatedRow)).containsExactly(
                    "instance_id", "seq", "position", "status", "eliminated",
                    "eliminated_by_instance_id", "eliminated_by_field"
            );
            assertThat(activeEliminatedRow.path("eliminated").asBoolean()).isTrue();
            assertThat(activeEliminatedRow.path("eliminated_by_instance_id").asText()).isEqualTo(newActiveRootId);
            assertThat(activeEliminatedRow.path("eliminated_by_field").asText()).isEqualTo("leader");
            assertThat(new SrcRuntimeService(dataSource)
                    .readDoc(teamExecId, activeEliminatedRow.path("position").asText()).text())
                    .isEqualTo("担任负责人");

            assertThat(reportedRow).isNotNull();
            assertThat(fieldNamesOf(reportedRow)).containsExactly(
                    "instance_id", "seq", "position", "status", "eliminated", "reported_problem_id"
            );
            assertThat(reportedRow.path("eliminated").asBoolean()).isFalse();
            assertThat(reportedRow.path("instance_id").asText()).isEqualTo(newActiveRootId);
            assertThat(reportedRow.path("reported_problem_id").asText()).isEqualTo("p2");
            assertThat(new SrcRuntimeService(dataSource)
                    .readDoc(teamExecId, reportedRow.path("position").asText()).text())
                    .isEqualTo("【档头🚀待查】");

            assertThat(teamRt.path("problems")).hasSize(2);
            assertThat(teamRt.path("problems").get(0).path("problem_id").asText()).isEqualTo("p1");
            assertThat(teamRt.path("problems").get(0).path("kind").asText()).isEqualTo("遗漏");
            assertThat(teamRt.path("problems").get(0).path("outcome").asText()).isEqualTo("已解决（自动）");
            assertThat(teamRt.path("problems").get(1).path("problem_id").asText()).isEqualTo("p2");
            assertThat(teamRt.path("problems").get(1).path("kind").asText()).isEqualTo("未归属");
            assertThat(teamRt.path("problems").get(1).path("hand_to").asText()).isEqualTo("设计");
            assertThat(teamRt.path("problems").get(1).path("outcome").asText()).isEqualTo("已交给设计");

            // ---------- 子场景 C：还原检查两轮均遗漏 -> 单次作废重生成止损、p1 -> p2（cause_problem_id: "p1"）因果链与待引导暂停 ----------
            stub.setHandler(this::handlePersonTwoRoundOmissionChainPrompt);
            String chainExecId = previewAndPrepare("chain_stage", "def/sample/basic/person@1");
            JsonNode chainRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    chainExecId,
                    "chain_stage",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "🚀人员档案：苏清河，实年35岁，已登记为正式会员。",
                    "补充🚀备注：无其他信息。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(chainRt);
            assertThat(chainRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(chainRt.path("execution").has("outcome")).isFalse();
            assertThat(chainRt.path("instances")).hasSize(2);

            JsonNode chainOldInst = chainRt.path("instances").get(0);
            JsonNode chainNewInst = chainRt.path("instances").get(1);
            assertThat(chainOldInst.path("instance_id").asText()).isEqualTo(chainExecId);
            assertThat(chainOldInst.path("voided").asBoolean()).isTrue();
            assertThat(chainOldInst.path("void_reason").asText()).isEqualTo("因问题 p1 重新生成");
            assertThat(chainOldInst.path("voided_by").asText()).isEqualTo(chainNewInst.path("instance_id").asText());
            assertThat(chainNewInst.path("voided").asBoolean()).isFalse();
            assertThat(chainNewInst.path("status").asText()).isEqualTo("处理中");
            assertThat(chainRt.path("ai_call_summary").path("cache_hit_calls").asInt()).isPositive();

            assertThat(chainRt.path("problems")).hasSize(2);
            JsonNode p1Chain = chainRt.path("problems").get(0);
            JsonNode p2Chain = chainRt.path("problems").get(1);
            assertThat(p1Chain.path("problem_id").asText()).isEqualTo("p1");
            assertThat(p1Chain.path("kind").asText()).isEqualTo("遗漏");
            assertThat(p1Chain.has("outcome")).isFalse();
            assertThat(p1Chain.path("steps").get(0).path("action").asText()).isEqualTo("重新生成实例");
            assertThat(p1Chain.path("steps").get(0).path("result").asText()).isEqualTo("自动重试未解决，引出问题 p2");
            assertThat(p2Chain.path("problem_id").asText()).isEqualTo("p2");
            assertThat(p2Chain.path("kind").asText()).isEqualTo("遗漏");
            assertThat(p2Chain.path("cause_problem_id").asText()).isEqualTo("p1");
            assertThat(p2Chain.path("hand_to").asText()).isEqualTo("用户");
            assertThat(findFieldNode(chainNewInst, "age").path("status").asText()).isEqualTo("待引导");
            assertThat(findFieldNode(chainNewInst, "age").has("blocked_by_problem")).isFalse();
            assertThat(chainRt.path("rendered_root").asText()).contains("（待补：年龄）");

            // ---------- 子场景 D：必填字段缺失 -> 停在 "执行中" 暂停态（字段状态 "待引导"） ----------
            stub.setHandler(this::handlePersonMissingRequiredNamePrompt);
            String pauseExecId = previewAndPrepare("pause_stage", "def/sample/basic/person@1");
            JsonNode pauseRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    pauseExecId,
                    "pause_stage",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "🚀匿名登记卡：未填写姓名，26岁，已确认为正式会员。",
                    "补充🚀回执：等待本人补填姓名。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(pauseRt);
            assertThat(pauseRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(pauseRt.path("execution").has("outcome")).isFalse();
            JsonNode pausedRoot = pauseRt.path("instances").get(0);
            assertThat(pausedRoot.path("status").asText()).isEqualTo("处理中");
            JsonNode nameField = findFieldNode(pausedRoot, "name");
            assertThat(nameField.path("status").asText()).isEqualTo("待引导");
            assertThat(nameField.has("blocked_by_problem")).isFalse();
            assertThat(pauseRt.path("problems")).hasSize(1);
            assertThat(pauseRt.path("problems").get(0).path("kind").asText()).isEqualTo("缺失");
            assertThat(pauseRt.path("problems").get(0).path("hand_to").asText()).isEqualTo("用户");
            assertThat(pauseRt.path("rendered_root").asText()).startsWith("（待补：姓名）");
        }
    }

    // ==================== 9. 调用期 502 失败提交进度留痕与 POST /api/executions/resume 增量续跑完结 ====================

    @Test
    void startMidwayAiFailureCommitsProgressAndResumeCompletesWithCacheHits() throws Exception {
        importAndFinalizeSamplesAndGoal();

        // ---------- 分支 1：HTTP 500 触发 502 AI_INVOCATION_FAILED -> 提交已确认前序字段与 FAILED 日志 -> /resume 增量完结 ----------
        AtomicInteger branch1BirthdayAttempts = new AtomicInteger();
        try (LocalOpenAiStub stub = new LocalOpenAiStub(req -> {
            String fieldName = req.input().path("field").path("name").asText("");
            if ("抽取".equals(req.callKind()) && "生日".equals(fieldName)) {
                if (branch1BirthdayAttempts.incrementAndGet() == 1) {
                    return StubResponse.httpError(500, "模拟上游模型网关 HTTP 500 超时故障");
                }
            }
            return handleSimplePersonPrompt(req);
        })) {
            ExecutionPlanConcurrencyTest.registerDefaultOpenAiStubModel(aiConfigManagementService, stub.baseUrl());
            String exec1 = previewAndPrepare("midway_500_s1", "def/sample/basic/person@1");

            postJsonExpectError(
                    "/api/executions/start",
                    buildStartRawDocsRequest(
                            exec1,
                            "midway_500_s1",
                            "def/sample/basic/person@1",
                            "已就绪",
                            "档案甲🚀：周明远，28岁，身高1.82米，生于1998-03-15，已登记为正式会员，账户余额500元。",
                            "补充🚀说明：无昵称。",
                            "local-openai-default"
                    ),
                    502,
                    "AI_INVOCATION_FAILED"
            );

            // 核对事务已提交：状态为 "执行中"，前序 name/age/height 均已确认落库，末尾留存 FAILED 日志，ai_cache 未写入失败项
            JsonNode after500Rt = getJsonExpectOk("/api/executions/runtime?execution_id=" + exec1);
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(after500Rt);
            assertThat(after500Rt.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode instAfter500 = after500Rt.path("instances").get(0);
            assertThat(findFieldNode(instAfter500, "name").path("status").asText()).isEqualTo("已确认");
            assertThat(findFieldNode(instAfter500, "name").path("result").path("value").asText()).isEqualTo("周明远");
            assertThat(findFieldNode(instAfter500, "age").path("status").asText()).isEqualTo("已确认");
            assertThat(findFieldNode(instAfter500, "height").path("status").asText()).isEqualTo("已确认");
            assertThat(findFieldNode(instAfter500, "birthday").path("status").asText()).isEqualTo("待处理");

            assertThat(after500Rt.path("ai_call_summary").path("total_calls").asInt()).isEqualTo(4);
            assertThat(after500Rt.path("ai_call_summary").path("succeeded_calls").asInt()).isEqualTo(3);
            assertThat(after500Rt.path("ai_call_summary").path("failed_calls").asInt()).isEqualTo(1);
            JsonNode failedLog1 = after500Rt.path("ai_call_logs").get(3);
            assertThat(failedLog1.path("status").asText()).isEqualTo("FAILED");
            assertThat(failedLog1.has("reply")).isFalse();
            assertThat(failedLog1.path("error_message").asText()).contains("500");
            assertThat(countRows("ai_cache")).isEqualTo(3L);

            int callsBeforeResume1 = stub.totalHttpCalls();
            JsonNode resumed1 = postJsonExpectOk(
                    "/api/executions/resume",
                    buildResumeRequest(exec1, "midway_500_s1", "def/sample/basic/person@1", "执行中", null)
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(resumed1);
            assertThat(resumed1.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(resumed1.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(resumed1.path("ai_call_summary").path("failed_calls").asInt()).isEqualTo(1);

            // 验证续跑期间绝未重复请求已确认的 name / age / height
            List<StubRequest> deltaReqs1 = stub.capturedRequests()
                    .subList(callsBeforeResume1, stub.capturedRequests().size());
            assertThat(deltaReqs1)
                    .extracting(r -> r.callKind() + ":" + r.input().path("field").path("name").asText(""))
                    .doesNotContain("抽取:姓名", "抽取:年龄", "抽取:身高");

            // ---------- 分支 2：非法 JSON 触发 502 AI_OUTPUT_INVALID（保留原始 reply、零缓存污染）-> /resume 命中缓存收敛完结 ----------
            String rawBrokenReply = "```json\n{\"broken_non_strict_fence\": true}\n```";
            AtomicInteger branch2MemberBooleanAttempts = new AtomicInteger();
            stub.setHandler(req -> {
                String fieldName = req.input().path("field").path("name").asText("");
                if ("选择".equals(req.callKind()) && "是否会员".equals(fieldName)) {
                    if (branch2MemberBooleanAttempts.incrementAndGet() == 1) {
                        return StubResponse.chatReply(rawBrokenReply);
                    }
                }
                return handleTeamRegenAndUnassignedPrompt(req);
            });

            long cacheBeforeExec2 = countRows("ai_cache");
            String exec2 = previewAndPrepare("midway_invalid_s2", "def/sample/list/team@1");
            postJsonExpectError(
                    "/api/executions/start",
                    buildStartRawDocsRequest(
                            exec2,
                            "midway_invalid_s2",
                            "def/sample/list/team@1",
                            "已就绪",
                            "【档头🚀待查】🚀星火攻坚团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；"
                                    + "组员二（陈予安，非会员，暂无副手）。",
                            "补充🚀职能标签说明：本团队标签归属研发。",
                            null
                    ),
                    502,
                    "AI_OUTPUT_INVALID"
            );

            JsonNode afterInvalidRt = getJsonExpectOk("/api/executions/runtime?execution_id=" + exec2);
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(afterInvalidRt);
            assertThat(afterInvalidRt.path("execution").path("status").asText()).isEqualTo("执行中");

            // 根 team 的 team_name、members 以及首个子 person 的 name/age 已确认落库，未丢失
            JsonNode teamRootAfterInvalid = afterInvalidRt.path("instances").get(0);
            assertThat(findFieldNode(teamRootAfterInvalid, "team_name").path("status").asText()).isEqualTo("已确认");
            assertThat(findFieldNode(teamRootAfterInvalid, "members").path("status").asText()).isEqualTo("已确认");
            JsonNode member1AfterInvalid = afterInvalidRt.path("instances").get(1);
            assertThat(findFieldNode(member1AfterInvalid, "name").path("status").asText()).isEqualTo("已确认");
            assertThat(findFieldNode(member1AfterInvalid, "is_member").path("status").asText()).isEqualTo("待处理");

            // 末尾 FAILED 日志完整保留原始非法 reply，且该非法输出未写入 ai_cache
            int logsAfterInvalidCount = afterInvalidRt.path("ai_call_logs").size();
            JsonNode lastFailedLog = afterInvalidRt.path("ai_call_logs").get(logsAfterInvalidCount - 1);
            assertThat(lastFailedLog.path("status").asText()).isEqualTo("FAILED");
            assertThat(lastFailedLog.path("reply").asText()).isEqualTo(rawBrokenReply);
            assertThat(lastFailedLog.path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");
            long succeededInExec2Start = afterInvalidRt.path("ai_call_summary").path("succeeded_calls").asLong();
            assertThat(countRows("ai_cache") - cacheBeforeExec2).isLessThanOrEqualTo(succeededInExec2Start);
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT COUNT(*) FROM ai_cache WHERE response_json LIKE '%broken_non_strict_fence%'");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getLong(1)).as("不合格模型回复严禁污染 ai_cache").isZero();
            }

            // 携带最新 expected_current (status = "执行中") 调用 /resume：前序已完成字段不重抽，重生成命中 ai_cache 收敛为完成
            JsonNode resumed2 = postJsonExpectOk(
                    "/api/executions/resume",
                    buildResumeRequest(exec2, "midway_invalid_s2", "def/sample/list/team@1", "执行中", null)
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(resumed2);
            assertThat(resumed2.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(resumed2.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(resumed2.path("ai_call_summary").path("cache_hit_calls").asInt()).isPositive();
            assertThat(resumed2.path("ai_call_summary").path("failed_calls").asInt()).isEqualTo(1);
        }
    }

    // ==================== 10. /start、/resume、/runtime 确认依据与全量单点前置反例零副作用核对 ====================

    @Test
    void startAndResumeConfirmationBasisAndPrecheckNegativeCasesLeaveZeroSideEffects() throws Exception {
        importAndFinalizeSamplesAndGoal();

        try (LocalOpenAiStub stub = new LocalOpenAiStub(this::handleSimplePersonPrompt)) {
            ProviderConfigView stubProvider = aiConfigManagementService.createProvider(new ProviderUpsertCommand(
                    "neg-openai-stub",
                    "反例测试本地 OpenAI 桩",
                    "openai",
                    stub.baseUrl(),
                    "neg-stub-api-key-123456",
                    false,
                    null,
                    30,
                    2048,
                    true,
                    "反例测试专用本地通道"
            ));
            ModelInstanceView defaultModel = aiConfigManagementService.createInstance(new InstanceUpsertCommand(
                    "neg-openai-default",
                    "反例测试默认实例",
                    stubProvider.id(),
                    "gpt-4o-mini-stub",
                    true,
                    true,
                    "默认启用实例"
            ));

            // 预备各状态基准执行记录：
            // 1) r01: "已就绪" 正常静态类型 (def/sample/basic/person@1)
            String personPlannedId = previewAndPrepare("person_s1", "def/sample/basic/person@1");
            // 2) r02: "已就绪" 阶段 7 动态类型 (def/goal/goal@1)
            String goalPlannedId = previewAndPrepare("goal_s1", "def/goal/goal@1");
            // 3) r03: "已就绪" 阶段 7 动态类型 (def/sample/dyn/event@1)
            String eventPlannedId = previewAndPrepare("event_s1", "def/sample/dyn/event@1");
            // 4) r04: "已就绪" 带未绑定入口依据参数 (def/sample/param/task@1)
            String taskPlannedId = previewAndPrepare("task_s1", "def/sample/param/task@1");
            // 5) r05: 无计划的 "已创建" 执行 (def/sample/basic/person@1)
            String createdNoPlanId = new LinkRuntimeService(dataSource)
                    .createExecution("created_s1", "def/sample/basic/person@1")
                    .executionId();
            // 6) r06: 含存活根实例且入口带未绑定依据参数的 "执行中" 执行 (def/sample/param/task@1)
            String taskRunningId = previewAndPrepare("task_run_s1", "def/sample/param/task@1");
            new SrcRuntimeService(dataSource).registerDoc(taskRunningId, "原始数据", "任务预置素材", null);
            markExecutionRunningDirectly(taskRunningId);
            new InstRuntimeService(dataSource).createRoot(taskRunningId, List.of("src/d1"));
            // 7) r07: 无存活根实例的 "执行中" 执行 (def/sample/basic/person@1)
            String noRootRunningId = previewAndPrepare("noroot_s1", "def/sample/basic/person@1");
            markExecutionRunningDirectly(noRootRunningId);
            // 8) r08: 已作废的 "已结束" 执行 (def/sample/basic/person@1)
            String voidedId = previewAndPrepare("voided_s1", "def/sample/basic/person@1");
            postJsonExpectOk("/api/executions/void",
                    buildVoidRequest(voidedId, null, "voided_s1", "def/sample/basic/person@1", "已就绪"));
            // 9) r09: 已登记含 🚀 素材（"甲🚀乙"，char_count == 3 码点，UTF-16 length == 4）的 "已就绪" 执行
            String matPlannedId = previewAndPrepare("mat_s1", "def/sample/basic/person@1");
            var regDoc = new SrcRuntimeService(dataSource).registerDoc(matPlannedId, "原始数据", "甲🚀乙", null);
            assertThat(regDoc.charCount()).isEqualTo(3);

            Map<String, Long> baselineCounts = snapshotRuntimeTableCounts();

            // ---------- 1) 向 /preview、/prepare、/void、/start、/resume 传入测试专用键 -> 400 FORMAT_KEY_UNKNOWN ----------
            for (String forbiddenKey : List.of("state", "step_script", "fake_ai", "prompt_version")) {
                postRawExpectError("/api/executions/preview",
                        "{\"" + forbiddenKey + "\":\"x\",\"entry_type\":\"def/sample/basic/person@1\"}",
                        400, "FORMAT_KEY_UNKNOWN");
                postRawExpectError("/api/executions/prepare",
                        "{\"" + forbiddenKey + "\":\"x\",\"stage\":\"s1\",\"entry_type\":\"def/sample/basic/person@1\","
                                + "\"expected_preview\":{\"entry_type\":\"def/sample/basic/person@1\",\"plan_json\":\"{}\"}}",
                        400, "FORMAT_KEY_UNKNOWN");
                postRawExpectError("/api/executions/void",
                        "{\"" + forbiddenKey + "\":\"x\",\"execution_id\":\"" + personPlannedId + "\","
                                + "\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"}}",
                        400, "FORMAT_KEY_UNKNOWN");
                postRawExpectError("/api/executions/start",
                        "{\"" + forbiddenKey + "\":\"x\",\"execution_id\":\"" + personPlannedId + "\","
                                + "\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                                + "\"raw_docs\":[\"测试\"]}",
                        400, "FORMAT_KEY_UNKNOWN");
                postRawExpectError("/api/executions/resume",
                        "{\"" + forbiddenKey + "\":\"x\",\"execution_id\":\"" + taskRunningId + "\","
                                + "\"expected_current\":{\"stage\":\"task_run_s1\",\"entry_type\":\"def/sample/param/task@1\",\"status\":\"执行中\"}}",
                        400, "FORMAT_KEY_UNKNOWN");
            }
            postRawExpectError("/api/executions/resume",
                    "{\"raw_docs\":[\"测试\"],\"execution_id\":\"" + taskRunningId + "\","
                            + "\"expected_current\":{\"stage\":\"task_run_s1\",\"entry_type\":\"def/sample/param/task@1\",\"status\":\"执行中\"}}",
                    400, "FORMAT_KEY_UNKNOWN");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 2) /start、/resume、/runtime 严格 JSON、execution_id 与 expected_current 格式反例（400 / 404） ----------
            for (String path : List.of("/api/executions/start", "/api/executions/resume")) {
                postBytesExpectError(path, new byte[0], 400, "FORMAT_STRUCTURE_INVALID");
                postBytesExpectError(path, new byte[]{(byte) 0xFF, (byte) 0xFE}, 400, "FORMAT_STRUCTURE_INVALID");
                postBytesExpectError(path, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'},
                        400, "FORMAT_STRUCTURE_INVALID");
                for (String nonObj : List.of("[]", "\"x\"", "123", "null", "{}")) {
                    postRawExpectError(path, nonObj, 400, "FORMAT_STRUCTURE_INVALID");
                }
            }
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"raw_docs\":[\"测试\"]}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/resume",
                    "{\"execution_id\":\"" + taskRunningId + "\"}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"1bad\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},\"raw_docs\":[\"测试\"]}",
                    400, "EXECUTION_ID_INVALID");
            postRawExpectError("/api/executions/resume",
                    "{\"execution_id\":\"r_bad\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"}}",
                    400, "EXECUTION_ID_INVALID");

            for (String badCur : List.of("null", "{}", "[]", "\"str\"", "123")) {
                postRawExpectError("/api/executions/start",
                        "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":" + badCur + ",\"raw_docs\":[\"测试\"]}",
                        400, "FORMAT_STRUCTURE_INVALID");
                postRawExpectError("/api/executions/resume",
                        "{\"execution_id\":\"" + taskRunningId + "\",\"expected_current\":" + badCur + "}",
                        400, "FORMAT_STRUCTURE_INVALID");
            }
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\",\"extra\":1},\"raw_docs\":[\"测试\"]}",
                    400, "FORMAT_KEY_UNKNOWN");
            postRawExpectError("/api/executions/resume",
                    "{\"execution_id\":\"" + taskRunningId + "\",\"expected_current\":{\"stage\":\"task_run_s1\",\"entry_type\":\"def/sample/param/task@1\"}}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"Bad-Stage\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},\"raw_docs\":[\"测试\"]}",
                    400, "FORMAT_VALUE_INVALID");
            postRawExpectError("/api/executions/resume",
                    "{\"execution_id\":\"" + taskRunningId + "\",\"expected_current\":{\"stage\":\"task_run_s1\",\"entry_type\":\"def/sample/param/task\",\"status\":\"执行中\"}}",
                    400, "FORMAT_VALUE_INVALID");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"RUNNING\"},\"raw_docs\":[\"测试\"]}",
                    400, "FORMAT_VALUE_INVALID");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},\"raw_docs\":[\"测试\"],\"model_instance\":\"-bad-key\"}",
                    400, "FORMAT_VALUE_INVALID");
            postRawExpectError("/api/executions/resume",
                    "{\"execution_id\":\"" + taskRunningId + "\",\"expected_current\":{\"stage\":\"task_run_s1\",\"entry_type\":\"def/sample/param/task@1\",\"status\":\"执行中\"},\"model_instance\":\"bad space\"}",
                    400, "FORMAT_VALUE_INVALID");

            getExpectError("/api/executions/runtime", 400, "EXECUTION_ID_INVALID");
            getExpectError("/api/executions/runtime?execution_id=", 400, "EXECUTION_ID_INVALID");
            getExpectError("/api/executions/runtime?execution_id=r_1", 400, "EXECUTION_ID_INVALID");
            getExpectError("/api/executions/runtime?execution_id=r99", 404, "EXECUTION_NOT_FOUND");
            getExpectError("/api/executions/runtime?execution_id=r" + "a".repeat(32), 404, "EXECUTION_NOT_FOUND");
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest("r99", "person_s1", "def/sample/basic/person@1", "已就绪", "测试", null, null),
                    404, "EXECUTION_NOT_FOUND");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest("r99", "person_s1", "def/sample/basic/person@1", "执行中", null),
                    404, "EXECUTION_NOT_FOUND");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 3) expected_current 并发过期反例（含无计划 "已创建" 执行优先于 404 PLAN_NOT_FOUND 返回 409 EXECUTION_STATE_CHANGED） ----------
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(taskRunningId, "task_run_s1", "def/sample/param/task@1", "已就绪", "已被启动", null, null),
                    409, "EXECUTION_STATE_CHANGED");
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(voidedId, "voided_s1", "def/sample/basic/person@1", "已就绪", "已被作废", null, null),
                    409, "EXECUTION_STATE_CHANGED");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(voidedId, "voided_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "EXECUTION_STATE_CHANGED");

            // 无计划 "已创建" 执行传入过期 expected_current 调用 /start 与 /resume -> 均优先返回 409 EXECUTION_STATE_CHANGED
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(createdNoPlanId, "created_s1", "def/sample/basic/person@1", "已就绪", "过期依据", null, null),
                    409, "EXECUTION_STATE_CHANGED");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(createdNoPlanId, "created_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "EXECUTION_STATE_CHANGED");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 4) raw_docs 与 materials 互斥、空白/NUL、非法素材位置、不存在文档与 Unicode 码点越界 ----------
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"}}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"raw_docs\":[\"测试\"],\"materials\":[\"src/d1\"]}",
                    400, "FORMAT_STRUCTURE_INVALID");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"raw_docs\":[\"   \\n\\t  \"]}",
                    400, "MATERIAL_CONTENT_EMPTY");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"raw_docs\":[{\"source\":\"原始数据\",\"content\":\"含空字符\\u0000正文\"}]}",
                    400, "MATERIAL_CONTENT_EMPTY");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + personPlannedId + "\",\"expected_current\":{\"stage\":\"person_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"raw_docs\":[{\"source\":\"非法来源\",\"content\":\"正文\"}]}",
                    400, "FORMAT_VALUE_INVALID");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + matPlannedId + "\",\"expected_current\":{\"stage\":\"mat_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"materials\":[\"src/d0\"]}",
                    400, "MATERIAL_POSITION_INVALID");
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + matPlannedId + "\",\"expected_current\":{\"stage\":\"mat_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"materials\":[\"src/d2\"]}",
                    404, "MATERIAL_DOC_NOT_FOUND");
            // "甲🚀乙" UTF-16 length == 4 但 Unicode 码点数 char_count == 3 -> src/d1/1~4 精确报 409 MATERIAL_RANGE_OUT_OF_BOUNDS
            postRawExpectError("/api/executions/start",
                    "{\"execution_id\":\"" + matPlannedId + "\",\"expected_current\":{\"stage\":\"mat_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"已就绪\"},"
                            + "\"materials\":[\"src/d1/1~4\"]}",
                    409, "MATERIAL_RANGE_OUT_OF_BOUNDS");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 5) 阶段 7 动态类型计划前置保护（def/goal/goal@1、def/sample/dyn/event@1） -> 409 DYNAMIC_TYPE_NOT_SUPPORTED ----------
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(goalPlannedId, "goal_s1", "def/goal/goal@1", "已就绪", "目标测试素材", null, null),
                    409, "DYNAMIC_TYPE_NOT_SUPPORTED");
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(eventPlannedId, "event_s1", "def/sample/dyn/event@1", "已就绪", "动态事件测试素材", null, null),
                    409, "DYNAMIC_TYPE_NOT_SUPPORTED");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 6) 未绑定入口依据参数（def/sample/param/task@1）在 /start 与 /resume 上均报 409 ENTRY_PARAMS_UNBOUND ----------
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(taskPlannedId, "task_s1", "def/sample/param/task@1", "已就绪", "任务直接启动测试", null, null),
                    409, "ENTRY_PARAMS_UNBOUND");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(taskRunningId, "task_run_s1", "def/sample/param/task@1", "执行中", null),
                    409, "ENTRY_PARAMS_UNBOUND");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 7) 状态不匹配与存活根实例核对 ----------
            // 无计划 "已创建" 执行携带匹配 expected_current (status: "已创建") -> 404 PLAN_NOT_FOUND
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(createdNoPlanId, "created_s1", "def/sample/basic/person@1", "已创建", "无计划启动", null, null),
                    404, "PLAN_NOT_FOUND");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(createdNoPlanId, "created_s1", "def/sample/basic/person@1", "已创建", null),
                    404, "PLAN_NOT_FOUND");
            // 真实 "执行中" 调 /start、真实 "已就绪" 调 /resume -> 409 EXECUTION_STATE_INVALID
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(noRootRunningId, "noroot_s1", "def/sample/basic/person@1", "执行中", "执行中重调start", null, null),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(personPlannedId, "person_s1", "def/sample/basic/person@1", "已就绪", null),
                    409, "EXECUTION_STATE_INVALID");
            // 无存活根实例的 "执行中" 执行调 /resume -> 409 ROOT_INSTANCE_NOT_FOUND
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(noRootRunningId, "noroot_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "ROOT_INSTANCE_NOT_FOUND");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(baselineCounts);

            // ---------- 8) 模型前置保护（fake-default / 不存在 / 无默认 / 实例停用 / 通道停用 / 清空 API Key） ----------
            // 为 /resume 同步准备一条含存活根实例的正常静态类型 "执行中" 执行（先调一次 /start 让 name 缺失停在待引导）
            stub.setHandler(this::handlePersonMissingRequiredNamePrompt);
            String pausedForModelCheckId = previewAndPrepare("model_chk_s1", "def/sample/basic/person@1");
            JsonNode pausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    pausedForModelCheckId,
                    "model_chk_s1",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "匿名卡片：未写姓名，正式会员。",
                    null,
                    null
            ));
            assertThat(pausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            stub.setHandler(this::handleSimplePersonPrompt);
            Map<String, Long> modelCheckBaseline = snapshotRuntimeTableCounts();

            // 8a) 显式传 "fake-default" 或不存在标识 -> 404 MODEL_INSTANCE_NOT_FOUND
            for (String missingKey : List.of("fake-default", "non-existent-model")) {
                postJsonExpectError("/api/executions/start",
                        buildStartRawDocsRequest(personPlannedId, "person_s1", "def/sample/basic/person@1", "已就绪", "测试", null, missingKey),
                        404, "MODEL_INSTANCE_NOT_FOUND");
                postJsonExpectError("/api/executions/resume",
                        buildResumeRequest(pausedForModelCheckId, "model_chk_s1", "def/sample/basic/person@1", "执行中", missingKey),
                        404, "MODEL_INSTANCE_NOT_FOUND");
            }
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(modelCheckBaseline);

            // 8b) 清空默认实例后省略 model_instance -> 409 DEFAULT_MODEL_NOT_CONFIGURED
            aiConfigManagementService.updateInstance(defaultModel.id(), new InstanceUpsertCommand(
                    null, null, null, null, false, true, null
            ));
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(personPlannedId, "person_s1", "def/sample/basic/person@1", "已就绪", "测试", null, null),
                    409, "DEFAULT_MODEL_NOT_CONFIGURED");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(pausedForModelCheckId, "model_chk_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "DEFAULT_MODEL_NOT_CONFIGURED");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(modelCheckBaseline);

            // 8c) 实例自身停用 -> 409 MODEL_INSTANCE_DISABLED
            aiConfigManagementService.updateInstance(defaultModel.id(), new InstanceUpsertCommand(
                    null, null, null, null, false, false, null
            ));
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(personPlannedId, "person_s1", "def/sample/basic/person@1", "已就绪", "测试", null, "neg-openai-default"),
                    409, "MODEL_INSTANCE_DISABLED");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(pausedForModelCheckId, "model_chk_s1", "def/sample/basic/person@1", "执行中", "neg-openai-default"),
                    409, "MODEL_INSTANCE_DISABLED");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(modelCheckBaseline);

            // 恢复默认启用后，分别测试通道停用与清空 HTTP 通道 API Key 导致 !available -> 409 MODEL_INSTANCE_DISABLED
            aiConfigManagementService.updateInstance(defaultModel.id(), new InstanceUpsertCommand(
                    null, null, null, null, true, true, null
            ));
            aiConfigManagementService.updateProvider(stubProvider.id(), new ProviderUpsertCommand(
                    null, null, null, null, null, false, null, null, null, false, null
            ));
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(personPlannedId, "person_s1", "def/sample/basic/person@1", "已就绪", "测试", null, null),
                    409, "MODEL_INSTANCE_DISABLED");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(pausedForModelCheckId, "model_chk_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "MODEL_INSTANCE_DISABLED");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(modelCheckBaseline);

            // 通道重新启用但清空 API Key -> !available -> 409 MODEL_INSTANCE_DISABLED
            aiConfigManagementService.updateProvider(stubProvider.id(), new ProviderUpsertCommand(
                    null, null, null, null, null, true, null, null, null, true, null
            ));
            postJsonExpectError("/api/executions/start",
                    buildStartRawDocsRequest(personPlannedId, "person_s1", "def/sample/basic/person@1", "已就绪", "测试", null, null),
                    409, "MODEL_INSTANCE_DISABLED");
            postJsonExpectError("/api/executions/resume",
                    buildResumeRequest(pausedForModelCheckId, "model_chk_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "MODEL_INSTANCE_DISABLED");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(modelCheckBaseline);

            // 恢复 API Key 后，用已预登记含 🚀 素材的 matPlannedId 走 materials 分支正常完结，用于时区与鉴权核对
            aiConfigManagementService.updateProvider(stubProvider.id(), new ProviderUpsertCommand(
                    null, null, null, null, "neg-stub-api-key-restored", false, null, null, null, true, null
            ));
            JsonNode okPersonRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    personPlannedId,
                    "person_s1",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "档案丙🚀：陆景行，31岁，身高1.76米，生于1995-07-20，已登记为正式会员，账户余额300元。",
                    null,
                    null
            ));
            assertThat(okPersonRt.path("execution").path("status").asText()).isEqualTo("已结束");

            // ---------- 9) 不同 JVM TimeZone（UTC vs America/New_York）下 runtime 时间戳字面零偏移 ----------
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE run_execution SET created_at = '2026-09-10 11:12:13', "
                        + "updated_at = '2026-09-10 11:12:14', ended_at = '2026-09-10 11:12:15' "
                        + "WHERE ident = '" + personPlannedId + "'");
                stmt.executeUpdate("UPDATE run_material_doc SET created_at = '2026-09-10 11:12:16' "
                        + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = '" + personPlannedId + "')");
                stmt.executeUpdate("UPDATE ai_call_log SET created_at = '2026-09-10 11:12:17' "
                        + "WHERE execution_id = (SELECT id FROM run_execution WHERE ident = '" + personPlannedId + "')");
            }
            TimeZone origTz = TimeZone.getDefault();
            try {
                for (String tzId : List.of("UTC", "America/New_York", "Asia/Shanghai")) {
                    TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                    JsonNode tzRt = getJsonExpectOk("/api/executions/runtime?execution_id=" + personPlannedId);
                    assertThat(tzRt.path("execution").path("created_at").asText()).isEqualTo("2026-09-10T11:12:13");
                    assertThat(tzRt.path("execution").path("updated_at").asText()).isEqualTo("2026-09-10T11:12:14");
                    assertThat(tzRt.path("execution").path("ended_at").asText()).isEqualTo("2026-09-10T11:12:15");
                    assertThat(tzRt.path("material_docs").get(0).path("created_at").asText())
                            .isEqualTo("2026-09-10T11:12:16");
                    for (JsonNode log : tzRt.path("ai_call_logs")) {
                        assertThat(log.path("created_at").asText()).isEqualTo("2026-09-10T11:12:17");
                    }
                }
            } finally {
                TimeZone.setDefault(origTz);
            }

            // ---------- 10) ApiTokenAuthFilter 对 /start、/resume、/runtime 的 401 鉴权拦截 ----------
            String prevToken = securityProperties.getApiToken();
            try {
                securityProperties.setApiToken("step-59-runtime-token");
                mockMvc.perform(post("/api/executions/start")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                        .andExpect(status().isUnauthorized());
                mockMvc.perform(post("/api/executions/resume")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                        .andExpect(status().isUnauthorized());
                mockMvc.perform(get("/api/executions/runtime")
                                .param("execution_id", personPlannedId))
                        .andExpect(status().isUnauthorized());

                mockMvc.perform(get("/api/executions/runtime")
                                .param("execution_id", personPlannedId)
                                .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "step-59-runtime-token"))
                        .andExpect(status().isOk());
                mockMvc.perform(get("/api/executions/runtime")
                                .param("execution_id", personPlannedId)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer step-59-runtime-token"))
                        .andExpect(status().isOk());
            } finally {
                securityProperties.setApiToken(prevToken);
            }
        }
    }

    // ==================== 11. 步骤 6.2 引导提问、补充回答重生成、记暂缺级联、中途 502 续跑与全量错误契约 ====================

    @Test
    void guideQuestionAnswerAndMarkMissingTempEndToEndAndErrorContracts() throws Exception {
        importAndFinalizeSamplesAndGoal();

        try (LocalOpenAiStub stub = new LocalOpenAiStub(this::handleStep62GuideTeamAndPersonPrompt)) {
            ProviderConfigView stubProvider = aiConfigManagementService.createProvider(new ProviderUpsertCommand(
                    "step62-openai-stub",
                    "步骤 6.2 本地确定性 OpenAI 桩",
                    "openai",
                    stub.baseUrl(),
                    "step62-stub-api-key-123456",
                    false,
                    null,
                    30,
                    2048,
                    true,
                    "步骤 6.2 测试专用回环通道"
            ));
            ModelInstanceView defaultModel = aiConfigManagementService.createInstance(new InstanceUpsertCommand(
                    "step62-openai-default",
                    "步骤 6.2 默认启用模型实例",
                    stubProvider.id(),
                    "gpt-4o-mini-stub",
                    true,
                    true,
                    "默认启用实例"
            ));

            // ---------- 1) 复合列表子实例抽取型引导提问（零业务表改动） + 含 🚀 补充回答局部重生成 + 选择型引导提问与回答完结 ----------
            String teamExecId = previewAndPrepare("team_guide_s1", "def/sample/list/team@1");
            JsonNode pausedTeamRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    teamExecId,
                    "team_guide_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀先锋攻坚团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；组员二（姓名未填，29岁，非会员）。",
                    null,
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(pausedTeamRt);
            assertThat(pausedTeamRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(pausedTeamRt.path("annotations")).isEmpty();
            assertThat(pausedTeamRt.path("instances")).hasSize(3); // team + member1 + member2
            String member1IdBefore = pausedTeamRt.path("instances").get(1).path("instance_id").asText();
            String member2IdBefore = pausedTeamRt.path("instances").get(2).path("instance_id").asText();
            assertThat(pausedTeamRt.path("instances").get(1).path("status").asText()).isEqualTo("已完成");
            assertThat(pausedTeamRt.path("instances").get(2).path("status").asText()).isEqualTo("处理中");

            Map<String, Long> beforeGuideCounts = snapshotRuntimeTableCounts();
            JsonNode guideResp1 = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(teamExecId, "team_guide_s1", "def/sample/list/team@1", "执行中", null)
            );
            assertThat(fieldNamesOf(guideResp1)).containsExactly("guide", "runtime");
            JsonNode guide1 = guideResp1.get("guide");
            assertThat(fieldNamesOf(guide1)).containsExactly(
                    "execution_id",
                    "problem_id",
                    "asking_instance_id",
                    "asking_position",
                    "asking_field",
                    "fill_mode",
                    "asked_questions",
                    "question"
            );
            assertThat(guide1.path("execution_id").asText()).isEqualTo(teamExecId);
            assertThat(guide1.path("asking_instance_id").asText()).isEqualTo(member2IdBefore);
            assertThat(guide1.path("asking_field").asText()).isEqualTo("name");
            assertThat(guide1.path("fill_mode").asText()).isEqualTo("抽取");
            assertThat(guide1.path("asked_questions")).isEmpty();
            assertThat(guide1.path("question").asText()).isNotBlank();
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(guideResp1.get("runtime"));

            // 验证 POST /api/executions/guide-question 仅写 ai_cache 与 ai_call_log，业务表零改动
            Map<String, Long> afterGuideCounts = snapshotRuntimeTableCounts();
            for (String bizTable : List.of(
                    "run_ident", "run_execution", "run_plan", "run_material_doc",
                    "run_instance", "run_field_state", "run_field_value",
                    "run_value_source", "run_problem", "run_unassigned",
                    "run_annotation", "run_annotation_evidence"
            )) {
                assertThat(afterGuideCounts.get(bizTable))
                        .as("guide-question 不得修改业务表 " + bizTable)
                        .isEqualTo(beforeGuideCounts.get(bizTable));
            }
            assertThat(afterGuideCounts.get("ai_call_log")).isEqualTo(beforeGuideCounts.get("ai_call_log") + 1);
            assertThat(afterGuideCounts.get("ai_cache")).isEqualTo(beforeGuideCounts.get("ai_cache") + 1);

            String teamProbId = guide1.path("problem_id").asText();
            String teamQuestionText = guide1.path("question").asText();
            ObjectNode teamAnswerReq = buildAnswerRequest(
                    teamExecId,
                    "team_guide_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    teamProbId,
                    "name",
                    teamQuestionText,
                    "🚀补充登记回执：第二位成员姓名为陈予安🚀。",
                    null
            );
            JsonNode teamAnsweredRt = postJsonExpectOk("/api/executions/answer", teamAnswerReq);
            JsonNode teamGetAfterAnswer = getJsonExpectOk("/api/executions/runtime?execution_id=" + teamExecId);
            assertThat(JsonResultComparator.equalsStrict(teamAnsweredRt, teamGetAfterAnswer)).isTrue();
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(teamAnsweredRt);

            assertThat(teamAnsweredRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(teamAnsweredRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(teamAnsweredRt.path("active_root_instance_id").asText()).isEqualTo(teamExecId);
            assertThat(teamAnsweredRt.path("annotations")).hasSize(1);
            JsonNode annTeam = teamAnsweredRt.path("annotations").get(0);
            assertThat(fieldNamesOf(annTeam)).containsExactly(
                    "annotation_id",
                    "annotation_no",
                    "execution_id",
                    "asking_instance_id",
                    "asking_position",
                    "asking_field",
                    "problem_id",
                    "material_doc",
                    "question_text",
                    "impact_status",
                    "impact_reason",
                    "regen_start_instance_id",
                    "new_start_instance_id"
            );
            assertThat(annTeam.path("annotation_id").asText()).isEqualTo("a1");
            assertThat(annTeam.path("impact_status").asText()).isEqualTo("NO_PROPAGATE");
            assertThat(annTeam.path("impact_reason").asText())
                    .isEqualTo("补充回答仅针对当前提问实例自身字段，无需向上传递");
            assertThat(annTeam.path("asking_instance_id").asText()).isEqualTo(member2IdBefore);
            assertThat(annTeam.path("regen_start_instance_id").asText()).isEqualTo(member2IdBefore);
            assertThat(annTeam.path("material_doc").asText()).isEqualTo("src/d2");
            String member2RebuiltId = annTeam.path("new_start_instance_id").asText();
            assertThat(member2RebuiltId).isNotEqualTo(member2IdBefore);

            // 验证兄弟子实例 members[1] 零作废保持原标识，仅 members[2] 局部重建，且含 🚀 补充文档码点切片对齐
            assertThat(teamAnsweredRt.path("instances")).hasSize(4);
            assertThat(teamAnsweredRt.path("instances").get(1).path("instance_id").asText()).isEqualTo(member1IdBefore);
            assertThat(teamAnsweredRt.path("instances").get(1).path("voided").asBoolean()).isFalse();
            assertThat(teamAnsweredRt.path("instances").get(2).path("instance_id").asText()).isEqualTo(member2IdBefore);
            assertThat(teamAnsweredRt.path("instances").get(2).path("voided").asBoolean()).isTrue();
            assertThat(teamAnsweredRt.path("instances").get(2).path("void_reason").asText())
                    .isEqualTo("用户补充回答触发本实例重新生成");
            JsonNode member2RebuiltNode = teamAnsweredRt.path("instances").get(3);
            assertThat(member2RebuiltNode.path("instance_id").asText()).isEqualTo(member2RebuiltId);
            assertThat(member2RebuiltNode.path("voided").asBoolean()).isFalse();
            assertThat(member2RebuiltNode.path("status").asText()).isEqualTo("已完成");
            JsonNode rebuiltNameField = findFieldNode(member2RebuiltNode, "name");
            assertThat(rebuiltNameField.path("result").path("value").asText()).isEqualTo("陈予安");
            assertThat(rebuiltNameField.path("result").path("source").path("kind").asText()).isEqualTo("用户补充");
            String suppMatPos = rebuiltNameField.path("result").path("source").path("materials").get(0).asText();
            assertThat(suppMatPos).startsWith("src/d2/");
            assertThat(new SrcRuntimeService(dataSource).readDoc(teamExecId, suppMatPos).text())
                    .isEqualTo("陈予安🚀");
            assertRuntimeSentencesAndUnicodeSlicesMatchSingleSource(teamExecId, teamAnsweredRt);

            JsonNode settledTeamProb = findProblemById(teamAnsweredRt, teamProbId);
            assertThat(settledTeamProb.path("outcome").asText()).isEqualTo("已解决（用户补充）");

            // 选择型引导提问（带 options）与回答完结（person@1#is_member 布尔枚举 ["是", "否"]）
            String selExecId = previewAndPrepare("person_sel_s1", "def/sample/basic/person@1");
            JsonNode selPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    selExecId,
                    "person_sel_s1",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "🚀人员卡：沈清澜，27岁，会员身份尚未核实。",
                    null,
                    null
            ));
            assertThat(selPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode selGuideResp = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(selExecId, "person_sel_s1", "def/sample/basic/person@1", "执行中", null)
            );
            JsonNode selGuide = selGuideResp.get("guide");
            assertThat(fieldNamesOf(selGuide)).containsExactly(
                    "execution_id",
                    "problem_id",
                    "asking_instance_id",
                    "asking_position",
                    "asking_field",
                    "fill_mode",
                    "asked_questions",
                    "question",
                    "options"
            );
            assertThat(selGuide.path("asking_field").asText()).isEqualTo("is_member");
            assertThat(selGuide.path("fill_mode").asText()).isEqualTo("选择");
            assertThat(selGuide.path("options")).hasSize(2);
            assertThat(selGuide.path("options").get(0).asText()).isEqualTo("是");
            assertThat(selGuide.path("options").get(1).asText()).isEqualTo("否");

            JsonNode selDoneRt = postJsonExpectOk("/api/executions/answer", buildAnswerRequest(
                    selExecId,
                    "person_sel_s1",
                    "def/sample/basic/person@1",
                    "执行中",
                    selGuide.path("problem_id").asText(),
                    "is_member",
                    selGuide.path("question").asText(),
                    "🚀核实结论：该人员确认为正式会员。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(selDoneRt);
            assertThat(selDoneRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(selDoneRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(selDoneRt.path("annotations")).hasSize(1);
            assertThat(selDoneRt.path("annotations").get(0).path("impact_status").asText())
                    .isEqualTo("NO_PROPAGATE");
            assertThat(selDoneRt.path("annotations").get(0).path("impact_reason").asText()).isNotBlank();

            // ---------- 1b) PROPAGATED 向上传递至父 team 重生成、多段 quotes 按需派发（无关兄弟 100% 命中 ai_cache）、旁支未结问题连带结案与 🚀 码点切片对齐 ----------
            String propTeamExecId = previewAndPrepare("team_prop_s1", "def/sample/list/team@1");
            JsonNode propPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    propTeamExecId,
                    "team_prop_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀星曜攻坚团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；组员二（姓名未填，29岁，非会员）；组员三（陆景行，26岁，会员待核）。",
                    null,
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(propPausedRt);
            assertThat(propPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(propPausedRt.path("instances")).hasSize(4); // team + 3 members
            String propOldMember2Id = propPausedRt.path("instances").get(2).path("instance_id").asText();
            String propOldMember3Id = propPausedRt.path("instances").get(3).path("instance_id").asText();
            assertThat(propPausedRt.path("instances").get(1).path("status").asText()).isEqualTo("已完成");
            assertThat(propPausedRt.path("instances").get(2).path("status").asText()).isEqualTo("处理中");
            assertThat(propPausedRt.path("instances").get(3).path("status").asText()).isEqualTo("处理中");

            assertThat(findFieldNode(propPausedRt.path("instances").get(3), "is_member")
                    .path("status").asText()).isEqualTo("待引导");
            String siblingMember3Pos = propPausedRt.path("instances").get(3).path("position").asText() + "/is_member";
            JsonNode siblingMember3Prob = findProblemByPosition(propPausedRt, siblingMember3Pos);
            String siblingMember3ProbId = siblingMember3Prob.path("problem_id").asText();
            assertThat(siblingMember3ProbId).isNotBlank();
            assertThat(siblingMember3Prob.has("outcome")).isFalse();

            JsonNode propGuide = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(propTeamExecId, "team_prop_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");
            assertThat(propGuide.path("asking_instance_id").asText()).isEqualTo(propOldMember2Id);
            assertThat(propGuide.path("asking_field").asText()).isEqualTo("name");
            String propAnsweredProbId = propGuide.path("problem_id").asText();
            assertThat(propAnsweredProbId).isNotEqualTo(siblingMember3ProbId);

            int stubHttpBeforePropAnswer = stub.totalHttpCalls();
            JsonNode propDoneRt = postJsonExpectOk("/api/executions/answer", buildAnswerRequest(
                    propTeamExecId,
                    "team_prop_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    propAnsweredProbId,
                    "name",
                    propGuide.path("question").asText(),
                    "🚀组织增补回执：组员二姓名为陈予安🚀；第三位成员已办妥正式会员🚀；同时新增组员四（周子瑜🚀，28岁，正式会员）加入星曜编组。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(propDoneRt);
            assertThat(propDoneRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(propDoneRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            String propNewRootId = propDoneRt.path("active_root_instance_id").asText();
            assertThat(propNewRootId).isNotBlank().isNotEqualTo(propTeamExecId);
            assertThat(propDoneRt.path("rendered_root").asText())
                    .contains("星曜攻坚团队")
                    .contains("林晓峰")
                    .contains("陈予安")
                    .contains("陆景行")
                    .contains("周子瑜");

            // 验证 PROPAGATED 注解 16 键结构与含 🚀 补充文档中的 evidence_positions Unicode 码点切片精确对齐
            assertThat(propDoneRt.path("annotations")).hasSize(1);
            JsonNode propAnn = propDoneRt.path("annotations").get(0);
            assertThat(fieldNamesOf(propAnn)).containsExactly(
                    "annotation_id",
                    "annotation_no",
                    "execution_id",
                    "asking_instance_id",
                    "asking_position",
                    "asking_field",
                    "problem_id",
                    "material_doc",
                    "question_text",
                    "impact_status",
                    "target_instance_id",
                    "target_position",
                    "evidence_positions",
                    "impact_reason",
                    "regen_start_instance_id",
                    "new_start_instance_id"
            );
            assertThat(propAnn.path("impact_status").asText()).isEqualTo("PROPAGATED");
            assertThat(propAnn.path("asking_instance_id").asText()).isEqualTo(propOldMember2Id);
            assertThat(propAnn.path("target_instance_id").asText()).isEqualTo(propTeamExecId);
            assertThat(propAnn.path("target_position").asText()).isEqualTo("inst/team_prop_s1[" + propTeamExecId + "]");
            assertThat(propAnn.path("regen_start_instance_id").asText()).isEqualTo(propTeamExecId);
            assertThat(propAnn.path("new_start_instance_id").asText()).isEqualTo(propNewRootId);
            assertThat(propAnn.path("evidence_positions")).hasSize(2);
            SrcRuntimeService propSrc = new SrcRuntimeService(dataSource);
            assertThat(propSrc.readDoc(propTeamExecId, propAnn.path("evidence_positions").get(0).asText()).text())
                    .isEqualTo("第三位成员已办妥正式会员🚀");
            assertThat(propSrc.readDoc(propTeamExecId, propAnn.path("evidence_positions").get(1).asText()).text())
                    .isEqualTo("同时新增组员四（周子瑜🚀，28岁，正式会员）");

            // 验证多段 quotes 按需派发（members[1] 仅收 src/d1 记“原文”且 100% 命中 ai_cache；members[2]/members[3] 收跨文档 2 段记“用户补充”）
            JsonNode propNewRootNode = null;
            for (JsonNode inst : propDoneRt.path("instances")) {
                if (propTeamExecId.equals(inst.path("instance_id").asText())) {
                    assertThat(inst.path("voided").asBoolean()).isTrue();
                    assertThat(inst.path("void_reason").asText())
                            .isEqualTo("影响范围判定向上传递触发终点祖先重新生成");
                } else if (propNewRootId.equals(inst.path("instance_id").asText())) {
                    propNewRootNode = inst;
                }
            }
            assertThat(propNewRootNode).isNotNull();
            JsonNode propMembersItems = findFieldNode(propNewRootNode, "members").path("items");
            assertThat(propMembersItems).hasSize(4);
            assertThat(propMembersItems.get(0).path("source").path("kind").asText()).isEqualTo("原文");
            assertThat(propMembersItems.get(0).path("source").path("materials")).hasSize(1);
            assertThat(propMembersItems.get(1).path("source").path("kind").asText()).isEqualTo("用户补充");
            assertThat(propMembersItems.get(1).path("source").path("materials")).hasSize(2);
            assertThat(propMembersItems.get(2).path("source").path("kind").asText()).isEqualTo("用户补充");
            assertThat(propMembersItems.get(2).path("source").path("materials")).hasSize(2);
            assertThat(propMembersItems.get(3).path("source").path("kind").asText()).isEqualTo("用户补充");
            assertThat(propMembersItems.get(3).path("source").path("materials")).hasSize(1);

            List<StubRequest> propDeltaCalls = stub.capturedRequests()
                    .subList(stubHttpBeforePropAnswer, stub.capturedRequests().size());
            assertThat(propDeltaCalls)
                    .as("未受波及的新建 members[1]（林晓峰）因仅被派发原 src/d1 单段引文，不得发起任何 HTTP 模型重抽")
                    .noneMatch(r -> "抽取".equals(r.callKind())
                            && r.input().path("materials").size() == 1
                            && r.input().path("materials").get(0).asText("").contains("林晓峰🚀"));

            // 验证当次回答问题与被作废子树上的旁支未结问题（members[3]#is_member）一并连带结案
            assertThat(findProblemById(propDoneRt, propAnsweredProbId).path("outcome").asText())
                    .isEqualTo("已解决（用户补充）");
            assertThat(findProblemById(propDoneRt, siblingMember3ProbId).path("outcome").asText())
                    .isEqualTo("已解决（用户补充）");
            assertRuntimeSentencesAndUnicodeSlicesMatchSingleSource(propTeamExecId, propDoneRt);

            // ---------- 1c) PROPAGATED 向上传递重生成中途 502 留痕 + POST /api/executions/resume 续跑命中 ai_cache 收敛完结 ----------
            String propMidExecId = previewAndPrepare("team_prop_mid502_s1", "def/sample/list/team@1");
            JsonNode propMidPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    propMidExecId,
                    "team_prop_mid502_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀曜石攻坚团队成立：组员一（担任负责人林晓峰🚀，30岁，正式会员）；组员二（姓名未填，29岁，非会员）；组员三（陆景行，26岁，会员待核）。",
                    null,
                    null
            ));
            String propMidSiblingPos = propMidPausedRt.path("instances").get(3).path("position").asText() + "/is_member";
            String propMidSiblingProbId = findProblemByPosition(propMidPausedRt, propMidSiblingPos)
                    .path("problem_id").asText();
            JsonNode propMidGuide = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(propMidExecId, "team_prop_mid502_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");
            String propMidAnsweredProbId = propMidGuide.path("problem_id").asText();

            AtomicInteger propReconFailOnce = new AtomicInteger();
            stub.setHandler(req -> {
                if ("还原检查".equals(req.callKind())
                        && req.input().path("rendered_sentence").asText("").startsWith("曜石攻坚团队，")
                        && req.input().path("rendered_sentence").asText("").contains("周子瑜")
                        && propReconFailOnce.incrementAndGet() == 1) {
                    return StubResponse.httpError(500, "模拟 PROPAGATED 向上传递重生成终态还原检查首次 HTTP 500 故障");
                }
                return handleStep62GuideTeamAndPersonPrompt(req);
            });

            postJsonExpectError(
                    "/api/executions/answer",
                    buildAnswerRequest(
                            propMidExecId,
                            "team_prop_mid502_s1",
                            "def/sample/list/team@1",
                            "执行中",
                            propMidAnsweredProbId,
                            "name",
                            propMidGuide.path("question").asText(),
                            "🚀组织增补回执：组员二姓名为陈予安🚀；第三位成员已办妥正式会员🚀；同时新增组员四（周子瑜🚀，28岁，正式会员）加入曜石编组。",
                            null
                    ),
                    502,
                    "AI_INVOCATION_FAILED"
            );

            JsonNode afterProp502Rt = getJsonExpectOk("/api/executions/runtime?execution_id=" + propMidExecId);
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(afterProp502Rt);
            assertThat(afterProp502Rt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(afterProp502Rt.path("material_docs")).hasSize(2);
            assertThat(afterProp502Rt.path("annotations")).isEmpty();
            assertThat(afterProp502Rt.path("instances").get(0).path("voided").asBoolean()).isTrue();
            assertThat(afterProp502Rt.path("instances").get(0).path("void_reason").asText())
                    .isEqualTo("影响范围判定向上传递触发终点祖先重新生成");

            stub.setHandler(this::handleStep62GuideTeamAndPersonPrompt);
            JsonNode resumedPropRt = postJsonExpectOk(
                    "/api/executions/resume",
                    buildResumeRequest(propMidExecId, "team_prop_mid502_s1", "def/sample/list/team@1", "执行中", null)
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(resumedPropRt);
            assertThat(resumedPropRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(resumedPropRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(findProblemById(resumedPropRt, propMidAnsweredProbId).path("outcome").asText())
                    .isEqualTo("已解决（用户补充）");
            assertThat(findProblemById(resumedPropRt, propMidSiblingProbId).path("outcome").asText())
                    .isEqualTo("已解决（用户补充）");

            // 多字段矛盾（schedule@1#类型校验4：start_at 与 end_at）两轮谱系轮询引导与回答完结
            stub.setHandler(this::handleStep62ScheduleContradictionPrompt);
            String schedExecId = previewAndPrepare("sched_guide_s1", "def/sample/time/schedule@1");
            JsonNode schedPaused1 = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    schedExecId,
                    "sched_guide_s1",
                    "def/sample/time/schedule@1",
                    "已就绪",
                    "🚀历史排期：架构复盘会，从2025-05-10开始，到2025-05-12结束，非全天。",
                    null,
                    null
            ));
            assertThat(schedPaused1.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode schedGuide1 = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(schedExecId, "sched_guide_s1", "def/sample/time/schedule@1", "执行中", null)
            ).get("guide");
            assertThat(schedGuide1.path("asking_field").asText()).isEqualTo("start_at");
            assertThat(schedGuide1.path("asked_questions")).isEmpty();

            // 第 1 轮回答仅修好 start_at (2026-05-10)，end_at 为 2028-02-01 仍违反 #类型校验4 -> 衍生新问题串联谱系
            JsonNode schedPaused2 = postJsonExpectOk("/api/executions/answer", buildAnswerRequest(
                    schedExecId,
                    "sched_guide_s1",
                    "def/sample/time/schedule@1",
                    "执行中",
                    schedGuide1.path("problem_id").asText(),
                    "start_at",
                    schedGuide1.path("question").asText(),
                    "🚀首轮调整：开始日期改为2026-05-10，结束日期暂填2028-02-01。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(schedPaused2);
            assertThat(schedPaused2.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(schedPaused2.path("annotations")).hasSize(1);

            // 第 2 轮引导：沿 cause_problem_id 谱系自动推进问 end_at，且 asked_questions 包含 a1 问题原文
            JsonNode schedGuide2 = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(schedExecId, "sched_guide_s1", "def/sample/time/schedule@1", "执行中", null)
            ).get("guide");
            assertThat(schedGuide2.path("asking_field").asText()).isEqualTo("end_at");
            assertThat(schedGuide2.path("asked_questions")).hasSize(1);
            assertThat(schedGuide2.path("asked_questions").get(0).asText())
                    .isEqualTo(schedGuide1.path("question").asText());

            JsonNode schedDone = postJsonExpectOk("/api/executions/answer", buildAnswerRequest(
                    schedExecId,
                    "sched_guide_s1",
                    "def/sample/time/schedule@1",
                    "执行中",
                    schedGuide2.path("problem_id").asText(),
                    "end_at",
                    schedGuide2.path("question").asText(),
                    "🚀二轮确认：结束日期最终改为2026-05-12。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(schedDone);
            assertThat(schedDone.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(schedDone.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(schedDone.path("annotations")).hasSize(2);
            assertThat(schedDone.path("annotations").get(0).path("annotation_id").asText()).isEqualTo("a1");
            assertThat(schedDone.path("annotations").get(1).path("annotation_id").asText()).isEqualTo("a2");

            // ---------- 2) POST /api/executions/mark-missing-temp 记暂缺级联 + NO_GUIDANCE_PENDING 先于模型检查 ----------
            stub.setHandler(this::handleStep62GuideTeamAndPersonPrompt);
            String missExecId = previewAndPrepare("team_miss_s1", "def/sample/list/team@1");
            JsonNode missPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    missExecId,
                    "team_miss_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀筹备团队档：远航筹备组，成员花名册尚未定稿，团队标签归属研发。",
                    null,
                    null
            ));
            assertThat(missPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode missGuide = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(missExecId, "team_miss_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");
            assertThat(missGuide.path("asking_field").asText()).isEqualTo("members");
            String missProbId = missGuide.path("problem_id").asText();

            JsonNode afterMissRt = postJsonExpectOk("/api/executions/mark-missing-temp", buildMarkMissingTempRequest(
                    missExecId,
                    "team_miss_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    missProbId,
                    "组织人事部",
                    "2027-01-20前",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(afterMissRt);
            assertThat(afterMissRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(afterMissRt.path("execution").has("outcome")).isFalse();
            assertThat(afterMissRt.path("annotations")).isEmpty();
            assertThat(findProblemById(afterMissRt, missProbId).path("outcome").asText()).isEqualTo("暂缺");

            JsonNode missTeamRoot = afterMissRt.path("instances").get(0);
            for (String cascadedField : List.of("members", "leader", "deputies")) {
                JsonNode fNode = findFieldNode(missTeamRoot, cascadedField);
                assertThat(fNode.path("status").asText()).isEqualTo("暂缺");
                assertThat(fNode.path("provided_by").asText()).isEqualTo("组织人事部");
                assertThat(fNode.path("provide_when").asText()).isEqualTo("2027-01-20前");
            }
            assertThat(findFieldNode(missTeamRoot, "team_name").path("status").asText()).isEqualTo("已确认");
            assertThat(findFieldNode(missTeamRoot, "tags").path("status").asText()).isEqualTo("已确认");
            assertThat(afterMissRt.path("rendered_root").asText())
                    .contains("（待补：成员）")
                    .contains("（待补：负责人）")
                    .contains("（待补：副手）");

            // 此时 missExecId 处于 "执行中" 但已无任何活跃待引导问题：停用默认模型或指定不存在模型调用 /guide-question，
            // 必须严格先于模型可用性检查返回 409 NO_GUIDANCE_PENDING
            aiConfigManagementService.updateInstance(defaultModel.id(), new InstanceUpsertCommand(
                    null, null, null, null, false, false, null
            ));
            postJsonExpectError(
                    "/api/executions/guide-question",
                    buildResumeRequest(missExecId, "team_miss_s1", "def/sample/list/team@1", "执行中", "non-existent-model"),
                    409,
                    "NO_GUIDANCE_PENDING"
            );
            aiConfigManagementService.updateInstance(defaultModel.id(), new InstanceUpsertCommand(
                    null, null, null, null, true, true, null
            ));

            // ---------- 3) answer 中途 502 留痕后 POST /api/executions/resume 命中 ai_cache 收敛完结 ----------
            String midwayAnsExecId = previewAndPrepare("ans_mid502_s1", "def/sample/basic/person@1");
            JsonNode midwayPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    midwayAnsExecId,
                    "ans_mid502_s1",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "🚀中途测试卡：顾怀瑾（昵称阿瑾），31岁，身高1.79米，会员状态待确认。",
                    null,
                    null
            ));
            assertThat(midwayPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode midwayGuide = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(midwayAnsExecId, "ans_mid502_s1", "def/sample/basic/person@1", "执行中", null)
            ).get("guide");
            String midwayProbId = midwayGuide.path("problem_id").asText();

            AtomicInteger midwayVerifyFailOnce = new AtomicInteger();
            stub.setHandler(req -> {
                if ("列全核验".equals(req.callKind()) && midwayVerifyFailOnce.incrementAndGet() == 1) {
                    return StubResponse.httpError(500, "模拟 answer 重生成列表核验首次 HTTP 500 故障");
                }
                return handleStep62GuideTeamAndPersonPrompt(req);
            });

            postJsonExpectError(
                    "/api/executions/answer",
                    buildAnswerRequest(
                            midwayAnsExecId,
                            "ans_mid502_s1",
                            "def/sample/basic/person@1",
                            "执行中",
                            midwayProbId,
                            "is_member",
                            midwayGuide.path("question").asText(),
                            "🚀补充确认：本人确认为正式会员。",
                            null
                    ),
                    502,
                    "AI_INVOCATION_FAILED"
            );

            JsonNode afterAnswer502Rt = getJsonExpectOk("/api/executions/runtime?execution_id=" + midwayAnsExecId);
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(afterAnswer502Rt);
            assertThat(afterAnswer502Rt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(afterAnswer502Rt.path("material_docs")).hasSize(2);
            assertThat(afterAnswer502Rt.path("material_docs").get(1).path("source").asText()).isEqualTo("用户补充");
            assertThat(afterAnswer502Rt.path("annotations")).as("answer 中途 502 未收敛时 annotations 须保持为空").isEmpty();
            assertThat(afterAnswer502Rt.path("instances")).hasSize(2);
            assertThat(afterAnswer502Rt.path("instances").get(0).path("voided").asBoolean()).isTrue();
            assertThat(afterAnswer502Rt.path("instances").get(1).path("voided").asBoolean()).isFalse();
            assertThat(afterAnswer502Rt.path("ai_call_summary").path("failed_calls").asInt()).isEqualTo(1);
            int cacheHitsBeforeResume = afterAnswer502Rt.path("ai_call_summary").path("cache_hit_calls").asInt();

            int httpCallsBeforeResume = stub.totalHttpCalls();
            JsonNode resumedAfterAnswer502 = postJsonExpectOk(
                    "/api/executions/resume",
                    buildResumeRequest(midwayAnsExecId, "ans_mid502_s1", "def/sample/basic/person@1", "执行中", null)
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(resumedAfterAnswer502);
            assertThat(resumedAfterAnswer502.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(resumedAfterAnswer502.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(findProblemById(resumedAfterAnswer502, midwayProbId).path("outcome").asText())
                    .isEqualTo("已解决（用户补充）");
            assertThat(resumedAfterAnswer502.path("ai_call_summary").path("cache_hit_calls").asInt())
                    .isGreaterThan(cacheHitsBeforeResume);
            List<StubRequest> deltaResumeCalls = stub.capturedRequests()
                    .subList(httpCallsBeforeResume, stub.capturedRequests().size());
            assertThat(deltaResumeCalls)
                    .extracting(StubRequest::callKind)
                    .doesNotContain("选择", "列项");

            // ---------- 4) 3 个新接口的全量第 1–3 层错误码反例、测试专用键禁入与 401 鉴权拦截 ----------
            stub.setHandler(this::handleStep62GuideTeamAndPersonPrompt);
            String errPausedId = previewAndPrepare("err_guide_s1", "def/sample/basic/person@1");
            JsonNode errPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    errPausedId,
                    "err_guide_s1",
                    "def/sample/basic/person@1",
                    "已就绪",
                    "🚀反例基准卡：莫言川，25岁，会员身份待确认。",
                    null,
                    null
            ));
            assertThat(errPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            String activeErrProbId = errPausedRt.path("problems")
                    .get(errPausedRt.path("problems").size() - 1)
                    .path("problem_id")
                    .asText();

            String plannedOnlyId = previewAndPrepare("err_planned_s1", "def/sample/basic/person@1");
            String createdNoPlanId = new LinkRuntimeService(dataSource)
                    .createExecution("err_created_s1", "def/sample/basic/person@1")
                    .executionId();
            String noRootRunningId = previewAndPrepare("err_noroot_s1", "def/sample/basic/person@1");
            markExecutionRunningDirectly(noRootRunningId);
            String dynRunningId = previewAndPrepare("err_dyn_s1", "def/goal/goal@1");
            markExecutionRunningDirectly(dynRunningId);
            String paramRunningId = previewAndPrepare("err_param_s1", "def/sample/param/task@1");
            new SrcRuntimeService(dataSource).registerDoc(paramRunningId, "原始数据", "未绑定参数测试", null);
            markExecutionRunningDirectly(paramRunningId);
            new InstRuntimeService(dataSource).createRoot(paramRunningId, List.of("src/d1"));

            Map<String, Long> errBaseline = snapshotRuntimeTableCounts();

            // 4a) 底层字节、严格 JSON 与测试专用键禁入（state / step_script / fake_ai / prompt_version / root_params）
            List<String> newPaths = List.of(
                    "/api/executions/guide-question",
                    "/api/executions/answer",
                    "/api/executions/mark-missing-temp"
            );
            for (String path : newPaths) {
                postBytesExpectError(path, new byte[0], 400, "FORMAT_STRUCTURE_INVALID");
                postBytesExpectError(path, new byte[]{(byte) 0xFF, (byte) 0xFE}, 400, "FORMAT_STRUCTURE_INVALID");
                postBytesExpectError(path, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'},
                        400, "FORMAT_STRUCTURE_INVALID");
                for (String nonObj : List.of("[]", "\"x\"", "123", "null", "{}")) {
                    postRawExpectError(path, nonObj, 400, "FORMAT_STRUCTURE_INVALID");
                }
            }
            for (String forbiddenKey : List.of(
                    "state", "step_script", "fake_ai", "prompt_version", "root_params", "unknown_extra"
            )) {
                ObjectNode gBad = buildResumeRequest(
                        errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中", null
                );
                gBad.put(forbiddenKey, "forbidden");
                postJsonExpectError("/api/executions/guide-question", gBad, 400, "FORMAT_KEY_UNKNOWN");

                ObjectNode aBad = buildAnswerRequest(
                        errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                        activeErrProbId, "is_member", "请问是否会员？", "是会员", null
                );
                aBad.put(forbiddenKey, "forbidden");
                postJsonExpectError("/api/executions/answer", aBad, 400, "FORMAT_KEY_UNKNOWN");

                ObjectNode mBad = buildMarkMissingTempRequest(
                        errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                        activeErrProbId, "法务部", "下周三前", null
                );
                mBad.put(forbiddenKey, "forbidden");
                postJsonExpectError("/api/executions/mark-missing-temp", mBad, 400, "FORMAT_KEY_UNKNOWN");
            }
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(errBaseline);

            // 4b) 必填键缺失与第 2 层参数词法反例（400）
            postRawExpectError("/api/executions/guide-question",
                    "{\"execution_id\":\"" + errPausedId + "\"}", 400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/answer",
                    "{\"execution_id\":\"" + errPausedId + "\",\"expected_current\":{\"stage\":\"err_guide_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"},"
                            + "\"asking_field\":\"is_member\",\"question_text\":\"问题\",\"answer_text\":\"回答\"}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/answer",
                    "{\"execution_id\":\"" + errPausedId + "\",\"expected_current\":{\"stage\":\"err_guide_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"},"
                            + "\"problem_id\":\"" + activeErrProbId + "\",\"question_text\":\"问题\",\"answer_text\":\"回答\"}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError("/api/executions/mark-missing-temp",
                    "{\"execution_id\":\"" + errPausedId + "\",\"expected_current\":{\"stage\":\"err_guide_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"},"
                            + "\"provided_by\":\"法务部\",\"provide_when\":\"明日\"}",
                    400, "FORMAT_KEY_MISSING");

            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest("1bad", "err_guide_s1", "def/sample/basic/person@1", "执行中", null),
                    400, "EXECUTION_ID_INVALID");
            for (String badProbId : List.of("\"1\"", "\"p0\"", "\"p01\"", "\"p_1\"", "123")) {
                postRawExpectError("/api/executions/answer",
                        "{\"execution_id\":\"" + errPausedId + "\",\"expected_current\":{\"stage\":\"err_guide_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"},"
                                + "\"problem_id\":" + badProbId + ",\"asking_field\":\"is_member\",\"question_text\":\"问题\",\"answer_text\":\"回答\"}",
                        400, "PROBLEM_ID_INVALID");
                postRawExpectError("/api/executions/mark-missing-temp",
                        "{\"execution_id\":\"" + errPausedId + "\",\"expected_current\":{\"stage\":\"err_guide_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"},"
                                + "\"problem_id\":" + badProbId + ",\"provided_by\":\"法务部\",\"provide_when\":\"明日\"}",
                        400, "PROBLEM_ID_INVALID");
            }
            for (String badField : List.of("\"1bad\"", "\"BadField\"", "\"a-b\"", "123")) {
                postRawExpectError("/api/executions/answer",
                        "{\"execution_id\":\"" + errPausedId + "\",\"expected_current\":{\"stage\":\"err_guide_s1\",\"entry_type\":\"def/sample/basic/person@1\",\"status\":\"执行中\"},"
                                + "\"problem_id\":\"" + activeErrProbId + "\",\"asking_field\":" + badField + ",\"question_text\":\"问题\",\"answer_text\":\"回答\"}",
                        400, "IDENTIFIER_INVALID");
            }
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "is_member", "   \t  ", "回答", null),
                    400, "FORMAT_VALUE_INVALID");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "is_member", "含换行\n问题", "回答", null),
                    400, "FORMAT_VALUE_INVALID");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "is_member", "合法问题", "   \n\t  ", null),
                    400, "MATERIAL_CONTENT_EMPTY");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "is_member", "合法问题", "含空字符\u0000正文", null),
                    400, "MATERIAL_CONTENT_EMPTY");
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "含\"双引号\"部门", "下周", null),
                    400, "FORMAT_VALUE_INVALID");
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "法务部", "含换行\n时间", null),
                    400, "FORMAT_VALUE_INVALID");
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中", "-bad-model"),
                    400, "FORMAT_VALUE_INVALID");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(errBaseline);

            // 4c) 第 3 层门卫、问题防串位、字段归属与存储冲突回滚反例（404 / 409 / 400）
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest("r99", "err_guide_s1", "def/sample/basic/person@1", "执行中", null),
                    404, "EXECUTION_NOT_FOUND");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest("r99", "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            "p1", "is_member", "问题", "回答", null),
                    404, "EXECUTION_NOT_FOUND");
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest("r99", "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            "p1", "法务部", "明日", null),
                    404, "EXECUTION_NOT_FOUND");

            // expected_current 失配优先于 PLAN_NOT_FOUND / EXECUTION_STATE_INVALID 返回 409 EXECUTION_STATE_CHANGED
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(createdNoPlanId, "err_created_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "EXECUTION_STATE_CHANGED");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(plannedOnlyId, "err_planned_s1", "def/sample/basic/person@1", "执行中",
                            "p1", "is_member", "问题", "回答", null),
                    409, "EXECUTION_STATE_CHANGED");
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest(selExecId, "person_sel_s1", "def/sample/basic/person@1", "执行中",
                            "p1", "法务部", "明日", null),
                    409, "EXECUTION_STATE_CHANGED");

            // 无计划 "已创建" 态携带匹配 expected_current -> 404 PLAN_NOT_FOUND
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(createdNoPlanId, "err_created_s1", "def/sample/basic/person@1", "已创建", null),
                    404, "PLAN_NOT_FOUND");
            // "已就绪" 或 "已结束" 态携带匹配 expected_current -> 409 EXECUTION_STATE_INVALID
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(plannedOnlyId, "err_planned_s1", "def/sample/basic/person@1", "已就绪", null),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(selExecId, "person_sel_s1", "def/sample/basic/person@1", "已结束",
                            "p1", "is_member", "问题", "回答", null),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest(selExecId, "person_sel_s1", "def/sample/basic/person@1", "已结束",
                            "p1", "法务部", "明日", null),
                    409, "EXECUTION_STATE_INVALID");

            // 动态类型计划、未绑定入口参数与无存活根实例
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(dynRunningId, "err_dyn_s1", "def/goal/goal@1", "执行中", null),
                    409, "DYNAMIC_TYPE_NOT_SUPPORTED");
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(paramRunningId, "err_param_s1", "def/sample/param/task@1", "执行中", null),
                    409, "ENTRY_PARAMS_UNBOUND");
            postJsonExpectError("/api/executions/guide-question",
                    buildResumeRequest(noRootRunningId, "err_noroot_s1", "def/sample/basic/person@1", "执行中", null),
                    409, "ROOT_INSTANCE_NOT_FOUND");

            // 问题不存在、非活跃待引导、字段未声明、字段不属于目标问题待引导字段集合（且先于模型检查）
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            "p99", "is_member", "问题", "回答", "non-existent-model"),
                    404, "PROBLEM_NOT_FOUND");
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            "p99", "法务部", "明日", "non-existent-model"),
                    404, "PROBLEM_NOT_FOUND");
            // 若 errPausedRt 存在被接替的 p1（cause_problem_id -> p2），传 p1 必报 409 PROBLEM_NOT_AWAITING_GUIDE
            if (errPausedRt.path("problems").size() >= 2) {
                String supersededProbId = errPausedRt.path("problems").get(0).path("problem_id").asText();
                postJsonExpectError("/api/executions/answer",
                        buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                                supersededProbId, "is_member", "问题", "回答", "non-existent-model"),
                        409, "PROBLEM_NOT_AWAITING_GUIDE");
                postJsonExpectError("/api/executions/mark-missing-temp",
                        buildMarkMissingTempRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                                supersededProbId, "法务部", "明日", "non-existent-model"),
                        409, "PROBLEM_NOT_AWAITING_GUIDE");
            }
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "no_such_field", "问题", "回答", "non-existent-model"),
                    404, "FIELD_NOT_DECLARED");
            postJsonExpectError("/api/executions/answer",
                    buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "name", "问题", "回答", "non-existent-model"),
                    400, "FORMAT_VALUE_INVALID");

            // 模型不存在 / 无默认 / 停用 / 256 字符超列宽
            for (String missingModel : List.of("fake-default", "no-such-model")) {
                postJsonExpectError("/api/executions/guide-question",
                        buildResumeRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中", missingModel),
                        404, "MODEL_INSTANCE_NOT_FOUND");
                postJsonExpectError("/api/executions/answer",
                        buildAnswerRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                                activeErrProbId, "is_member", "问题", "回答", missingModel),
                        404, "MODEL_INSTANCE_NOT_FOUND");
                postJsonExpectError("/api/executions/mark-missing-temp",
                        buildMarkMissingTempRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                                activeErrProbId, "法务部", "明日", missingModel),
                        404, "MODEL_INSTANCE_NOT_FOUND");
            }
            postJsonExpectError("/api/executions/mark-missing-temp",
                    buildMarkMissingTempRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中",
                            activeErrProbId, "法".repeat(256), "明日", null),
                    409, "STORAGE_CONFLICT");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(errBaseline);

            // 4d) guide-question 选择模式输出篡改 options 顺序 -> 502 AI_OUTPUT_INVALID（业务表零改动，仅记 FAILED 日志）
            stub.setHandler(req -> {
                if ("生成引导问题".equals(req.callKind())) {
                    ObjectNode tampered = NF.objectNode();
                    tampered.put("question", "篡改候选项顺序的违规回复");
                    ArrayNode reversed = NF.arrayNode();
                    reversed.add("否");
                    reversed.add("是");
                    tampered.set("options", reversed);
                    return StubResponse.chatJson(tampered);
                }
                return handleStep62GuideTeamAndPersonPrompt(req);
            });
            postJsonExpectError(
                    "/api/executions/guide-question",
                    buildResumeRequest(errPausedId, "err_guide_s1", "def/sample/basic/person@1", "执行中", null),
                    502,
                    "AI_OUTPUT_INVALID"
            );
            Map<String, Long> afterBadGuideOut = snapshotRuntimeTableCounts();
            assertThat(afterBadGuideOut.get("run_annotation")).isEqualTo(errBaseline.get("run_annotation"));
            assertThat(afterBadGuideOut.get("ai_cache")).isEqualTo(errBaseline.get("ai_cache"));
            assertThat(afterBadGuideOut.get("ai_call_log")).isEqualTo(errBaseline.get("ai_call_log") + 1);

            // 4e) ApiTokenAuthFilter 对 3 个新接口的 401 鉴权拦截
            String prevToken = securityProperties.getApiToken();
            try {
                securityProperties.setApiToken("step-62-guide-token");
                for (String path : newPaths) {
                    mockMvc.perform(post(path)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{}"))
                            .andExpect(status().isUnauthorized());
                }
            } finally {
                securityProperties.setApiToken(prevToken);
            }
        }
    }

    // ==================== 阶段 5 确定性本地 OpenAI 桩响应与单源核对辅助 ====================

    private String previewAndPrepare(String stage, String entryType) throws Exception {
        JsonNode prev = postJsonExpectOk(
                "/api/executions/preview",
                NF.objectNode().put("entry_type", entryType)
        );
        assertThat(prev.path("linked").asBoolean()).isTrue();
        JsonNode prep = postJsonExpectOk(
                "/api/executions/prepare",
                buildPrepareRequest(stage, entryType, prev.path("plan_json").asText())
        );
        return prep.path("execution").path("execution_id").asText();
    }

    private static ObjectNode buildStartRawDocsRequest(
            String executionId,
            String expectedStage,
            String expectedEntryType,
            String expectedStatus,
            String rawDoc1,
            String rawDoc2OrNull,
            String modelInstanceOrNull
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        ObjectNode exp = NF.objectNode();
        exp.put("stage", expectedStage);
        exp.put("entry_type", expectedEntryType);
        exp.put("status", expectedStatus);
        req.set("expected_current", exp);

        ArrayNode docs = NF.arrayNode();
        docs.add(rawDoc1);
        if (rawDoc2OrNull != null) {
            docs.add(NF.objectNode()
                    .put("source", "用户补充")
                    .put("content", rawDoc2OrNull));
        }
        req.set("raw_docs", docs);
        if (modelInstanceOrNull != null) {
            req.put("model_instance", modelInstanceOrNull);
        }
        return req;
    }

    private static ObjectNode buildResumeRequest(
            String executionId,
            String expectedStage,
            String expectedEntryType,
            String expectedStatus,
            String modelInstanceOrNull
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        ObjectNode exp = NF.objectNode();
        exp.put("stage", expectedStage);
        exp.put("entry_type", expectedEntryType);
        exp.put("status", expectedStatus);
        req.set("expected_current", exp);
        if (modelInstanceOrNull != null) {
            req.put("model_instance", modelInstanceOrNull);
        }
        return req;
    }

    private static ObjectNode buildAnswerRequest(
            String executionId,
            String expectedStage,
            String expectedEntryType,
            String expectedStatus,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstanceOrNull
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", expectedStage)
                .put("entry_type", expectedEntryType)
                .put("status", expectedStatus));
        req.put("problem_id", problemId);
        req.put("asking_field", askingField);
        req.put("question_text", questionText);
        req.put("answer_text", answerText);
        if (modelInstanceOrNull != null) {
            req.put("model_instance", modelInstanceOrNull);
        }
        return req;
    }

    private static ObjectNode buildMarkMissingTempRequest(
            String executionId,
            String expectedStage,
            String expectedEntryType,
            String expectedStatus,
            String problemId,
            String providedBy,
            String provideWhen,
            String modelInstanceOrNull
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", expectedStage)
                .put("entry_type", expectedEntryType)
                .put("status", expectedStatus));
        req.put("problem_id", problemId);
        req.put("provided_by", providedBy);
        req.put("provide_when", provideWhen);
        if (modelInstanceOrNull != null) {
            req.put("model_instance", modelInstanceOrNull);
        }
        return req;
    }

    private static JsonNode findProblemById(JsonNode rt, String problemId) {
        for (JsonNode p : rt.path("problems")) {
            if (problemId.equals(p.path("problem_id").asText())) {
                return p;
            }
        }
        throw new IllegalStateException("未找到问题记录: " + problemId);
    }

    private static JsonNode findProblemByPosition(JsonNode rt, String position) {
        for (JsonNode p : rt.path("problems")) {
            if (position.equals(p.path("position").asText())) {
                return p;
            }
        }
        throw new IllegalStateException("未找到位置对应的问题记录: " + position);
    }

    private StubResponse handleStep62GuideTeamAndPersonPrompt(StubRequest req) {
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
                        if (matAll.contains("星曜攻坚团队")) {
                            yield StubResponse.chatJson(foundExtract("星曜攻坚", "🚀星曜攻坚团队成立"));
                        }
                        if (matAll.contains("曜石攻坚团队")) {
                            yield StubResponse.chatJson(foundExtract("曜石攻坚", "🚀曜石攻坚团队成立"));
                        }
                        yield matAll.contains("先锋攻坚团队")
                                ? StubResponse.chatJson(foundExtract("先锋攻坚", "🚀先锋攻坚团队成立"))
                                : StubResponse.chatJson(foundExtract("远航筹备", "远航筹备组"));
                    }
                    case "姓名" -> {
                        if (mat0.contains("周子瑜🚀") && !mat0.contains("组员二")) {
                            yield StubResponse.chatJson(foundExtract("周子瑜", "周子瑜🚀"));
                        }
                        if (matAll.contains("陈予安🚀") && !mat0.contains("组员一")) {
                            yield StubResponse.chatJson(foundExtract("陈予安", "陈予安🚀"));
                        }
                        if (mat0.contains("陆景行") && !mat0.contains("组员一")) {
                            yield StubResponse.chatJson(foundExtract("陆景行", "陆景行"));
                        }
                        if (mat0.contains("林晓峰🚀") && !mat0.contains("组员二")) {
                            yield StubResponse.chatJson(foundExtract("林晓峰", "林晓峰🚀"));
                        }
                        if (mat0.contains("沈清澜")) {
                            yield StubResponse.chatJson(foundExtract("沈清澜", "沈清澜"));
                        }
                        if (mat0.contains("顾怀瑾")) {
                            yield StubResponse.chatJson(foundExtract("顾怀瑾", "顾怀瑾"));
                        }
                        if (mat0.contains("莫言川")) {
                            yield StubResponse.chatJson(foundExtract("莫言川", "莫言川"));
                        }
                        yield StubResponse.chatJson(notFoundReply());
                    }
                    case "年龄" -> {
                        for (String age : List.of("30", "29", "28", "27", "26", "31", "25")) {
                            if (mat0.contains(age + "岁")) {
                                yield StubResponse.chatJson(foundExtract(age, age + "岁"));
                            }
                        }
                        yield StubResponse.chatJson(notFoundReply());
                    }
                    case "身高" -> mat0.contains("身高1.79米")
                            ? StubResponse.chatJson(foundExtract("1.79", "身高1.79米"))
                            : StubResponse.chatJson(notFoundReply());
                    case "昵称" -> mat0.contains("阿瑾")
                            ? StubResponse.chatJson(foundExtract("阿瑾", "阿瑾"))
                            : StubResponse.chatJson(notFoundReply());
                    default -> StubResponse.chatJson(notFoundReply());
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "是否会员" -> {
                        if (mat0.contains("组员一") && mat0.contains("组员二")) {
                            yield StubResponse.chatJson(notFoundReply());
                        }
                        if (matAll.contains("正式会员🚀")) {
                            yield StubResponse.chatJson(foundSelect("是", "正式会员🚀"));
                        }
                        if (matAll.contains("正式会员")) {
                            yield StubResponse.chatJson(foundSelect("是", "正式会员"));
                        }
                        if (matAll.contains("非会员")) {
                            yield StubResponse.chatJson(foundSelect("否", "非会员"));
                        }
                        yield StubResponse.chatJson(notFoundReply());
                    }
                    case "负责人" -> StubResponse.chatJson(
                            foundSelect(selectMemberKey(in.path("options"), "林晓峰", 1), "担任负责人林晓峰🚀")
                    );
                    case "标签" -> StubResponse.chatJson(foundSelect("研发", "研发"));
                    default -> StubResponse.chatJson(notFoundReply());
                };
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                if ("成员".equals(fname) && mat0.contains("组员一")) {
                    if (matAll.contains("同时新增组员四")) {
                        ArrayNode items = NF.arrayNode();
                        items.add(NF.objectNode().put("quote", "组员一（担任负责人林晓峰🚀，30岁，正式会员）"));
                        ArrayNode m2Quotes = NF.arrayNode();
                        m2Quotes.add("组员二（姓名未填，29岁，非会员）");
                        m2Quotes.add("组员二姓名为陈予安🚀");
                        ObjectNode m2 = NF.objectNode();
                        m2.set("quotes", m2Quotes);
                        items.add(m2);
                        ArrayNode m3Quotes = NF.arrayNode();
                        m3Quotes.add("组员三（陆景行，26岁，会员待核）");
                        m3Quotes.add("第三位成员已办妥正式会员🚀");
                        ObjectNode m3 = NF.objectNode();
                        m3.set("quotes", m3Quotes);
                        items.add(m3);
                        items.add(NF.objectNode().put("quote", "新增组员四（周子瑜🚀，28岁，正式会员）"));
                        ObjectNode out = NF.objectNode();
                        out.set("items", items);
                        yield StubResponse.chatJson(out);
                    }
                    if (mat0.contains("组员三（陆景行")) {
                        yield StubResponse.chatJson(listItemsReply(List.of(
                                "组员一（担任负责人林晓峰🚀，30岁，正式会员）",
                                "组员二（姓名未填，29岁，非会员）",
                                "组员三（陆景行，26岁，会员待核）"
                        )));
                    }
                    yield StubResponse.chatJson(listItemsReply(List.of(
                            "组员一（担任负责人林晓峰🚀，30岁，正式会员）",
                            "组员二（姓名未填，29岁，非会员）"
                    )));
                }
                if ("标签".equals(fname) && mat0.contains("团队标签归属研发")) {
                    yield StubResponse.chatJson(listItemsReply(List.of("团队标签归属研发")));
                }
                if ("昵称".equals(fname) && mat0.contains("昵称阿瑾")) {
                    yield StubResponse.chatJson(listItemsReply(List.of("阿瑾")));
                }
                yield StubResponse.chatJson(listItemsReply(List.of()));
            }
            case "列全核验" -> StubResponse.chatJson(NF.objectNode()
                    .put("complete", true)
                    .put("has_duplicate", false)
                    .put("reason", "列表项核验通过"));
            case "推断" -> StubResponse.chatJson(notFoundReply());
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "成员均归属同一团队");
                yield StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> StubResponse.chatJson(NF.objectNode()
                    .put("conclusion", "是")
                    .put("reason", "无矛盾"));
            case "生成引导问题" -> {
                String fm = in.path("field").path("fill_mode").asText("");
                ObjectNode out = NF.objectNode();
                out.put("question", "请确认字段" + in.path("field").path("name").asText("") + "的具体信息。");
                if ("选择".equals(fm)) {
                    out.set("options", in.path("field").path("options").deepCopy());
                }
                yield StubResponse.chatJson(out);
            }
            case "影响范围判定" -> {
                String annText = in.path("annotation_text").asText("");
                if (annText.contains("同时新增组员四")) {
                    ObjectNode out = NF.objectNode();
                    out.put("propagate", true);
                    out.put("target_position", in.path("instances").get(1).path("position").asText());
                    ArrayNode ev = NF.arrayNode();
                    ev.add("第三位成员已办妥正式会员🚀");
                    ev.add("同时新增组员四（周子瑜🚀，28岁，正式会员）");
                    out.set("evidence_quotes", ev);
                    out.put("reason", "补充回答除确认组员二姓名外还核实旁支组员三会员状态并新增组员四，需向上传递至团队实例重新生成");
                    yield StubResponse.chatJson(out);
                }
                yield StubResponse.chatJson(NF.objectNode()
                        .put("propagate", false)
                        .put("reason", "补充回答仅针对当前提问实例自身字段，无需向上传递"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("step62 guide 测试未知调用种类: " + req.callKind());
        };
    }

    private StubResponse handleStep62ScheduleContradictionPrompt(StubRequest req) {
        JsonNode in = req.input();
        StringBuilder joined = new StringBuilder();
        for (JsonNode m : in.path("materials")) {
            joined.append(m.asText("")).append('\n');
        }
        String matAll = joined.toString();

        return switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "事件名称" -> StubResponse.chatJson(foundExtract("架构复盘会", "架构复盘会"));
                    case "开始" -> matAll.contains("开始日期改为2026-05-10")
                            ? StubResponse.chatJson(foundExtract("2026-05-10", "2026-05-10"))
                            : StubResponse.chatJson(foundExtract("2025-05-10", "2025-05-10"));
                    case "结束" -> {
                        if (matAll.contains("结束日期最终改为2026-05-12")) {
                            yield StubResponse.chatJson(foundExtract("2026-05-12", "结束日期最终改为2026-05-12"));
                        }
                        if (matAll.contains("结束日期暂填2028-02-01")) {
                            yield StubResponse.chatJson(foundExtract("2028-02-01", "2028-02-01"));
                        }
                        yield StubResponse.chatJson(foundExtract("2025-05-12", "2025-05-12"));
                    }
                    default -> StubResponse.chatJson(notFoundReply());
                };
            }
            case "选择" -> StubResponse.chatJson(foundSelect("否", "非全天"));
            case "推断" -> StubResponse.chatJson(notFoundReply());
            case "生成引导问题" -> {
                String fname = in.path("field").path("name").asText("");
                int askedCount = in.path("asked_questions").size();
                yield StubResponse.chatJson(NF.objectNode()
                        .put("question", "请重新确认日程的" + fname + "日期（已追问" + askedCount + "轮）。"));
            }
            case "影响范围判定" -> StubResponse.chatJson(NF.objectNode()
                    .put("propagate", false)
                    .put("reason", "日程属于单层根实例，补充回答不向上传递"));
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("schedule contradiction 测试未知调用种类: " + req.callKind());
        };
    }

    private void markExecutionRunningDirectly(String executionId) {
        JdbcTransactions.write(dataSource, conn -> {
            Long rowId = Objects.requireNonNull(LinkRuntimeService.findExecutionRowIdByIdent(conn, executionId));
            return LinkRuntimeService.markExecutionRunningOnConnection(conn, rowId, executionId);
        });
    }

    private Map<String, Long> snapshotRuntimeTableCounts() throws Exception {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : List.of(
                "run_ident",
                "run_execution",
                "run_plan",
                "run_material_doc",
                "run_instance",
                "run_field_state",
                "run_field_value",
                "run_value_source",
                "run_problem",
                "run_unassigned",
                "run_annotation",
                "run_annotation_evidence",
                "ai_call_log",
                "ai_cache"
        )) {
            counts.put(table, countRows(table));
        }
        return counts;
    }

    private void assertRuntimeSentencesAndUnicodeSlicesMatchSingleSource(String executionId, JsonNode rt) {
        SrcRuntimeService srcService = new SrcRuntimeService(dataSource);
        int rocketAfterSliceChecks = 0;

        for (JsonNode doc : rt.path("material_docs")) {
            String docId = doc.path("doc").asText();
            String content = doc.path("content").asText();
            int charCount = doc.path("char_count").asInt();
            assertThat(content.codePointCount(0, content.length())).isEqualTo(charCount);
            MaterialReadResult fullRead = srcService.readDoc(executionId, docId);
            assertThat(fullRead.text()).isEqualTo(content);
            assertThat(fullRead.charCount()).isEqualTo(charCount);
        }

        Map<Integer, String> docContentByNo = new LinkedHashMap<>();
        for (JsonNode doc : rt.path("material_docs")) {
            docContentByNo.put(doc.path("doc_no").asInt(), doc.path("content").asText());
        }

        for (JsonNode inst : rt.path("instances")) {
            for (JsonNode m : inst.path("materials")) {
                rocketAfterSliceChecks += assertMaterialPositionMatchesCodePointSlice(
                        srcService, executionId, m.path("position").asText(), docContentByNo
                );
            }
            for (JsonNode fld : inst.path("fields")) {
                if (fld.has("result")) {
                    for (JsonNode mp : fld.path("result").path("source").path("materials")) {
                        rocketAfterSliceChecks += assertMaterialPositionMatchesCodePointSlice(
                                srcService, executionId, mp.asText(), docContentByNo
                        );
                    }
                }
                if (fld.has("items")) {
                    for (JsonNode item : fld.path("items")) {
                        for (JsonNode mp : item.path("source").path("materials")) {
                            rocketAfterSliceChecks += assertMaterialPositionMatchesCodePointSlice(
                                    srcService, executionId, mp.asText(), docContentByNo
                            );
                        }
                    }
                }
            }
        }
        for (JsonNode ann : rt.path("annotations")) {
            if (ann.has("evidence_positions")) {
                for (JsonNode ep : ann.path("evidence_positions")) {
                    rocketAfterSliceChecks += assertMaterialPositionMatchesCodePointSlice(
                            srcService, executionId, ep.asText(), docContentByNo
                    );
                }
            }
        }
        assertThat(rocketAfterSliceChecks)
                .as("必须至少包含多处位于四字节表情 🚀 之后的 1-based Unicode 码点区间切片核对")
                .isGreaterThanOrEqualTo(3);

        JdbcTransactions.read(dataSource, conn -> {
            long execRowId = Objects.requireNonNull(LinkRuntimeService.findExecutionRowIdByIdent(conn, executionId));
            InstanceRenderContext renderCtx = InstanceRenderContext.onConnection(conn, execRowId);
            String activeRootId = rt.path("active_root_instance_id").asText();
            assertThat(rt.path("rendered_root").asText())
                    .isEqualTo(InstanceSentenceRenderer.renderCompositeInstance(renderCtx, activeRootId));
            for (JsonNode inst : rt.path("instances")) {
                String iid = inst.path("instance_id").asText();
                assertThat(inst.path("rendered_sentence").asText())
                        .isEqualTo(InstanceSentenceRenderer.renderCompositeInstance(renderCtx, iid));
            }
            return null;
        });
    }

    private static int assertMaterialPositionMatchesCodePointSlice(
            SrcRuntimeService srcService,
            String executionId,
            String posText,
            Map<Integer, String> docContentByNo
    ) {
        MaterialPosition mp = MaterialPosition.parse(posText);
        MaterialReadResult kernelSlice = srcService.readDoc(executionId, posText);
        String fullDoc = Objects.requireNonNull(docContentByNo.get(mp.doc()));
        int[] codePoints = fullDoc.codePoints().toArray();
        if (!mp.hasRange()) {
            assertThat(kernelSlice.text()).isEqualTo(fullDoc);
            return 0;
        }
        String expectedByCodePoints = new String(codePoints, mp.start() - 1, mp.end() - mp.start() + 1);
        assertThat(kernelSlice.text()).isEqualTo(expectedByCodePoints);
        assertThat(kernelSlice.sliceLength()).isEqualTo(mp.end() - mp.start() + 1);

        int firstRocketCpIdx = -1;
        for (int i = 0; i < codePoints.length; i++) {
            if (codePoints[i] == 0x1F680) {
                firstRocketCpIdx = i + 1; // 1-based
                break;
            }
        }
        return (firstRocketCpIdx > 0 && mp.start() > firstRocketCpIdx) ? 1 : 0;
    }

    private static JsonNode findFieldNode(JsonNode instNode, String fieldIdent) {
        for (JsonNode f : instNode.path("fields")) {
            if (fieldIdent.equals(f.path("field").asText())) {
                return f;
            }
        }
        throw new IllegalStateException("实例 " + instNode.path("instance_id").asText() + " 未找到字段: " + fieldIdent);
    }

    private StubResponse handleMultiLayerPortfolioPrompt(StubRequest req) {
        JsonNode in = req.input();
        String mat0 = in.path("materials").path(0).asText("");
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "所属组织" -> StubResponse.chatJson(foundExtract("星瀚科技", "项目集归属星瀚科技统筹"));
                    case "项目名称" -> StubResponse.chatJson(foundExtract("天枢引擎", "🚀天枢引擎专项"));
                    case "发起方" -> StubResponse.chatJson(foundExtract("星瀚科技", "发起组织星瀚科技立项"));
                    case "截止时间" -> StubResponse.chatJson(foundExtract("2026-12-31", "项目截止日2026-12-31"));
                    case "预算" -> StubResponse.chatJson(foundExtract("120", "核定经费120万元"));
                    case "重点标签" -> StubResponse.chatJson(foundExtract("研发", "重点方向聚焦研发"));
                    case "团队名称" -> StubResponse.chatJson(foundExtract("核心架构", "核心架构组"));
                    case "姓名" -> mat0.contains("林晓峰")
                            ? StubResponse.chatJson(foundExtract("林晓峰", "林晓峰🚀"))
                            : StubResponse.chatJson(foundExtract("陈予安", "陈予安"));
                    case "年龄" -> mat0.contains("32岁")
                            ? StubResponse.chatJson(foundExtract("32", "32岁"))
                            : StubResponse.chatJson(foundExtract("29", "29岁"));
                    case "身高" -> mat0.contains("身高1.78米")
                            ? StubResponse.chatJson(foundExtract("1.78", "身高1.78米"))
                            : StubResponse.chatJson(notFoundReply());
                    case "生日" -> mat0.contains("生于1994-05-10")
                            ? StubResponse.chatJson(foundExtract("1994-05-10", "生于1994-05-10"))
                            : StubResponse.chatJson(notFoundReply());
                    case "账户余额" -> StubResponse.chatJson(notFoundReply());
                    case "昵称" -> StubResponse.chatJson(foundExtract("晓峰", "晓峰"));
                    case "名称" -> StubResponse.chatJson(foundExtract("首期底座交付", "首期底座交付节点"));
                    case "到期日" -> StubResponse.chatJson(foundExtract("2026-11-30", "到期日2026-11-30"));
                    case "成本" -> StubResponse.chatJson(foundExtract("80", "节点成本80万元"));
                    case "标题" -> StubResponse.chatJson(foundExtract("完成内核联调", "完成内核联调工作"));
                    case "计划完成" -> StubResponse.chatJson(foundExtract("2026-11-20", "计划收官2026-11-20"));
                    case "提醒" -> StubResponse.chatJson(foundExtract("\"开工\" 后 3 天", "按开工后3天提醒"));
                    default -> throw new IllegalStateException("portfolio 未知抽取字段: " + fname);
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "阶段" -> StubResponse.chatJson(foundSelect("执行", "当前处在执行期"));
                    case "是否会员" -> mat0.contains("正式会员")
                            ? StubResponse.chatJson(foundSelect("是", "正式会员"))
                            : StubResponse.chatJson(foundSelect("否", "非会员"));
                    case "负责人" -> StubResponse.chatJson(
                            foundSelect(selectMemberKey(in.path("options"), "林晓峰", 1), "由组长林晓峰统管")
                    );
                    case "副手" -> StubResponse.chatJson(
                            foundSelect(selectMemberKey(in.path("options"), "陈予安", 2), "陈予安")
                    );
                    case "标签" -> StubResponse.chatJson(foundSelect("研发", "研发"));
                    case "执行人" -> StubResponse.chatJson(
                            foundSelect(selectMemberKey(in.path("options"), "林晓峰", 1), "指派林晓峰执行")
                    );
                    default -> throw new IllegalStateException("portfolio 未知选择字段: " + fname);
                };
            }
            case "定位出处" -> {
                String fname = in.path("field").path("name").asText("");
                if ("团队".equals(fname)) {
                    int open = mat0.indexOf('｛');
                    int close = mat0.indexOf('｝', open + 1);
                    return StubResponse.chatJson(NF.objectNode()
                            .put("found", true)
                            .put("quote", mat0.substring(open + 1, close)));
                }
                throw new IllegalStateException("portfolio 未知定位出处字段: " + fname);
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "项目" -> {
                        int open = mat0.indexOf('【');
                        int close = mat0.indexOf('】', open + 1);
                        yield StubResponse.chatJson(listItemsReply(List.of(mat0.substring(open + 1, close))));
                    }
                    case "成员" -> StubResponse.chatJson(listItemsReply(List.of(
                            "组员甲（林晓峰🚀，32岁，身高1.78米，生于1994-05-10，正式会员，外号：晓峰）",
                            "组员乙（陈予安，29岁，非会员）"
                    )));
                    case "昵称" -> mat0.contains("外号：晓峰")
                            ? StubResponse.chatJson(listItemsReply(List.of("外号：晓峰")))
                            : StubResponse.chatJson(listItemsReply(List.of()));
                    case "副手" -> StubResponse.chatJson(listItemsReply(List.of("副组长陈予安协助")));
                    case "标签" -> StubResponse.chatJson(listItemsReply(List.of("班组标签含研发")));
                    case "里程碑" -> {
                        int open = mat0.indexOf('〖');
                        int close = mat0.indexOf('〗', open + 1);
                        yield StubResponse.chatJson(listItemsReply(List.of(mat0.substring(open + 1, close))));
                    }
                    case "任务" -> {
                        int open = mat0.indexOf('〈');
                        int close = mat0.indexOf('〉', open + 1);
                        yield StubResponse.chatJson(listItemsReply(List.of(mat0.substring(open + 1, close))));
                    }
                    default -> throw new IllegalStateException("portfolio 未知列项字段: " + fname);
                };
            }
            case "列全核验" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("complete", true)
                        .put("has_duplicate", false)
                        .put("reason", "列表各项均已完整列出且无重复"));
            }
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "符合自然语言字段校验条件");
                return StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("conclusion", "是")
                        .put("reason", "符合复合类型自然语言校验条件"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                return StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("portfolio 未知调用种类: " + req.callKind());
        }
    }

    private StubResponse handleTeamRegenAndUnassignedPrompt(StubRequest req) {
        JsonNode in = req.input();
        String mat0 = in.path("materials").path(0).asText("");
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "团队名称" -> StubResponse.chatJson(foundExtract("星火攻坚", "🚀星火攻坚团队成立"));
                    case "姓名" -> mat0.contains("林晓峰")
                            ? StubResponse.chatJson(foundExtract("林晓峰", "林晓峰🚀"))
                            : StubResponse.chatJson(foundExtract("陈予安", "陈予安"));
                    case "年龄" -> mat0.contains("30岁")
                            ? StubResponse.chatJson(foundExtract("30", "30岁"))
                            : StubResponse.chatJson(notFoundReply());
                    case "身高", "生日", "账户余额" -> StubResponse.chatJson(notFoundReply());
                    default -> throw new IllegalStateException("team 未知抽取字段: " + fname);
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "是否会员" -> mat0.contains("正式会员")
                            ? StubResponse.chatJson(foundSelect("是", "正式会员"))
                            : StubResponse.chatJson(foundSelect("否", "非会员"));
                    case "负责人" -> StubResponse.chatJson(
                            foundSelect(selectMemberKey(in.path("options"), "林晓峰", 1), "担任负责人林晓峰🚀")
                    );
                    case "标签" -> StubResponse.chatJson(foundSelect("研发", "研发"));
                    default -> throw new IllegalStateException("team 未知选择字段: " + fname);
                };
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "成员" -> StubResponse.chatJson(listItemsReply(List.of(
                            "组员一（担任负责人林晓峰🚀，30岁，正式会员）",
                            "组员二（陈予安，非会员，暂无副手）"
                    )));
                    case "昵称", "副手" -> StubResponse.chatJson(listItemsReply(List.of()));
                    // 首轮未带 previous_problem 时漏列标签 []；遗漏重生成携带 previous_problem 时补齐标签
                    case "标签" -> in.has("previous_problem")
                            ? StubResponse.chatJson(listItemsReply(List.of("标签归属研发")))
                            : StubResponse.chatJson(listItemsReply(List.of()));
                    default -> throw new IllegalStateException("team 未知列项字段: " + fname);
                };
            }
            case "列全核验" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("complete", true)
                        .put("has_duplicate", false)
                        .put("reason", "列表项核验通过"));
            }
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "成员均属于同一团队");
                return StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("conclusion", "是")
                        .put("reason", "人员年龄与生日无冲突"));
            }
            case "还原检查" -> {
                String sentence = in.path("rendered_sentence").asText("");
                ObjectNode out = NF.objectNode();
                ArrayNode covered = NF.arrayNode();
                ArrayNode omitted = NF.arrayNode();
                ArrayNode unassigned = NF.arrayNode();
                if (sentence.startsWith("林晓峰，")) {
                    // 子层 person#1 产生未归属“担任负责人”，由上层 team#leader 的出处“担任负责人林晓峰🚀”覆盖消去
                    unassigned.add(NF.objectNode()
                            .put("quote", "担任负责人")
                            .put("reason", "负责人职务属于上层团队信息"));
                } else if (sentence.startsWith("星火攻坚团队，")) {
                    if (sentence.contains("，无标签。")) {
                        // 首轮根还原检查检出遗漏 tags -> 触发单次作废重生成
                        omitted.add(NF.objectNode()
                                .put("field", "tags")
                                .put("quote", "标签归属研发")
                                .put("reason", "遗漏补充文档中的研发标签"));
                    } else {
                        // 重生成后第 2 轮还原检查无遗漏，根级未覆盖片段“【档头🚀待查】”上报为未归属问题
                        covered.add(NF.objectNode()
                                .put("field", "team_name")
                                .put("quote", "星火攻坚团队成立"));
                        covered.add(NF.objectNode()
                                .put("field", "tags")
                                .put("quote", "标签归属研发"));
                        unassigned.add(NF.objectNode()
                                .put("quote", "【档头🚀待查】")
                                .put("reason", "档头标记不属于团队任何字段"));
                    }
                }
                out.set("covered", covered);
                out.set("omitted", omitted);
                out.set("unassigned", unassigned);
                return StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("team 未知调用种类: " + req.callKind());
        }
    }

    private StubResponse handlePersonTwoRoundOmissionChainPrompt(StubRequest req) {
        JsonNode in = req.input();
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                if ("姓名".equals(fname)) {
                    return StubResponse.chatJson(foundExtract("苏清河", "苏清河"));
                }
                return StubResponse.chatJson(notFoundReply());
            }
            case "选择" -> {
                return StubResponse.chatJson(foundSelect("是", "正式会员"));
            }
            case "列项" -> {
                return StubResponse.chatJson(listItemsReply(List.of()));
            }
            case "列全核验" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("complete", true)
                        .put("has_duplicate", false)
                        .put("reason", "无昵称"));
            }
            case "类型校验（自然语言）" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("conclusion", "是")
                        .put("reason", "无冲突"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                ArrayNode omitted = NF.arrayNode();
                omitted.add(NF.objectNode()
                        .put("field", "age")
                        .put("quote", "实年35岁")
                        .put("reason", "遗漏素材中的实年35岁"));
                out.set("omitted", omitted);
                out.set("unassigned", NF.arrayNode());
                return StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("person omission chain 未知调用种类: " + req.callKind());
        }
    }

    private StubResponse handlePersonMissingRequiredNamePrompt(StubRequest req) {
        JsonNode in = req.input();
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                if ("年龄".equals(fname) && in.path("materials").path(0).asText("").contains("26岁")) {
                    return StubResponse.chatJson(foundExtract("26", "26岁"));
                }
                return StubResponse.chatJson(notFoundReply());
            }
            case "推断" -> {
                return StubResponse.chatJson(notFoundReply());
            }
            case "选择" -> {
                return StubResponse.chatJson(foundSelect("是", "正式会员"));
            }
            case "列项" -> {
                return StubResponse.chatJson(listItemsReply(List.of()));
            }
            case "列全核验" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("complete", true)
                        .put("has_duplicate", false)
                        .put("reason", "无昵称"));
            }
            case "类型校验（自然语言）" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("conclusion", "是")
                        .put("reason", "无冲突"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                return StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("person missing name 未知调用种类: " + req.callKind());
        }
    }

    private StubResponse handleSimplePersonPrompt(StubRequest req) {
        JsonNode in = req.input();
        String mat0 = in.path("materials").path(0).asText("");
        switch (req.callKind()) {
            case "抽取" -> {
                String fname = in.path("field").path("name").asText("");
                return switch (fname) {
                    case "姓名" -> mat0.contains("周明远")
                            ? StubResponse.chatJson(foundExtract("周明远", "周明远"))
                            : StubResponse.chatJson(foundExtract("陆景行", "陆景行"));
                    case "年龄" -> mat0.contains("28岁")
                            ? StubResponse.chatJson(foundExtract("28", "28岁"))
                            : StubResponse.chatJson(foundExtract("31", "31岁"));
                    case "身高" -> mat0.contains("身高1.82米")
                            ? StubResponse.chatJson(foundExtract("1.82", "身高1.82米"))
                            : StubResponse.chatJson(foundExtract("1.76", "身高1.76米"));
                    case "生日" -> mat0.contains("生于1998-03-15")
                            ? StubResponse.chatJson(foundExtract("1998-03-15", "生于1998-03-15"))
                            : StubResponse.chatJson(foundExtract("1995-07-20", "生于1995-07-20"));
                    case "账户余额" -> mat0.contains("账户余额500元")
                            ? StubResponse.chatJson(foundExtract("500", "账户余额500元"))
                            : StubResponse.chatJson(foundExtract("300", "账户余额300元"));
                    default -> StubResponse.chatJson(notFoundReply());
                };
            }
            case "选择" -> {
                return StubResponse.chatJson(foundSelect("是", "正式会员"));
            }
            case "列项" -> {
                return StubResponse.chatJson(listItemsReply(List.of()));
            }
            case "列全核验" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("complete", true)
                        .put("has_duplicate", false)
                        .put("reason", "无昵称"));
            }
            case "类型校验（自然语言）" -> {
                return StubResponse.chatJson(NF.objectNode()
                        .put("conclusion", "是")
                        .put("reason", "年龄与生日一致"));
            }
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                return StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("simple person 未知调用种类: " + req.callKind());
        }
    }

    private static ObjectNode foundExtract(String value, String quote) {
        return NF.objectNode()
                .put("found", true)
                .put("value", value)
                .put("quote", quote);
    }

    private static ObjectNode foundSelect(String selected, String quote) {
        return NF.objectNode()
                .put("found", true)
                .put("selected", selected)
                .put("quote", quote);
    }

    private static ObjectNode notFoundReply() {
        return NF.objectNode()
                .put("found", false)
                .put("result", "没有");
    }

    private static ObjectNode listItemsReply(List<String> quotes) {
        ArrayNode items = NF.arrayNode(quotes.size());
        for (String q : quotes) {
            items.add(NF.objectNode().put("quote", q));
        }
        ObjectNode out = NF.objectNode();
        out.set("items", items);
        return out;
    }

    private static String selectMemberKey(JsonNode options, String labelPrefix, int oneBasedIndexFallback) {
        for (JsonNode opt : options) {
            if (opt.path("label").asText("").startsWith(labelPrefix)) {
                return opt.path("key").asText();
            }
        }
        int idx0 = oneBasedIndexFallback - 1;
        if (options != null && options.isArray() && idx0 >= 0 && idx0 < options.size()) {
            return options.get(idx0).path("key").asText();
        }
        throw new IllegalStateException("options 中未找到候选项 [" + labelPrefix + "] (index="
                + oneBasedIndexFallback + "): " + options);
    }

    // ==================== 内部辅助 ====================

    private List<String> importAndFinalizeSamplesAndGoal() throws Exception {
        Path samplesDir = findRepoRoot().resolve("docs/design/types");
        List<String> finalized = new ArrayList<>();
        for (String fileName : List.of("samples.json", "goal.json")) {
            String raw = Files.readString(samplesDir.resolve(fileName), StandardCharsets.UTF_8);
            ObjectNode prevReq = NF.objectNode();
            prevReq.put("text", raw);
            JsonNode prevResp = postJsonExpectOk("/api/type-library/designs/import/preview", prevReq);
            assertThat(prevResp.path("valid").asBoolean()).isTrue();

            ObjectNode impReq = NF.objectNode();
            impReq.put("text", raw);
            impReq.set("preview", prevResp);
            postJsonExpectOk("/api/type-library/designs/import", impReq);

            ObjectNode finReq = NF.objectNode();
            finReq.put("design", prevResp.path("design").asText());
            JsonNode finResp = postJsonExpectOk("/api/type-library/designs/finalize", finReq);
            assertThat(finResp.path("finalized").asBoolean()).isTrue();
            for (JsonNode v : finResp.get("versions")) {
                finalized.add(v.get("identifier").asText() + "@" + v.get("version").asInt());
            }
        }
        return finalized;
    }

    private static ObjectNode buildPrepareRequest(String stage, String entryType, String planJson) {
        ObjectNode req = NF.objectNode();
        req.put("stage", stage);
        req.put("entry_type", entryType);
        ObjectNode exp = NF.objectNode();
        exp.put("entry_type", entryType);
        exp.put("plan_json", planJson);
        req.set("expected_preview", exp);
        return req;
    }

    private static ObjectNode buildVoidRequest(
            String executionId,
            String supersededBy,
            String expectedStage,
            String expectedEntryType,
            String expectedStatus
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        if (supersededBy != null) {
            req.put("superseded_by", supersededBy);
        }
        ObjectNode exp = NF.objectNode();
        exp.put("stage", expectedStage);
        exp.put("entry_type", expectedEntryType);
        exp.put("status", expectedStatus);
        req.set("expected_current", exp);
        return req;
    }

    private JsonNode postJsonExpectOk(String path, JsonNode payload) throws Exception {
        MvcResult res = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(payload)))
                .andExpect(status().isOk())
                .andReturn();
        return MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode getJsonExpectOk(String uri) throws Exception {
        MvcResult res = mockMvc.perform(get(uri))
                .andExpect(status().isOk())
                .andReturn();
        return MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private void postJsonExpectError(String path, JsonNode payload, int expectedStatus, String expectedCode)
            throws Exception {
        postBytesExpectError(path, MAPPER.writeValueAsBytes(payload), expectedStatus, expectedCode);
    }

    private void postRawExpectError(String path, String rawJson, int expectedStatus, String expectedCode)
            throws Exception {
        postBytesExpectError(path, rawJson.getBytes(StandardCharsets.UTF_8), expectedStatus, expectedCode);
    }

    private void postBytesExpectError(String path, byte[] rawBytes, int expectedStatus, String expectedCode)
            throws Exception {
        assertThat(DOC_ERROR_STATUS_TABLE.get(expectedCode)).isEqualTo(expectedStatus);
        MvcResult res = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBytes))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        assertTwoKeyErrorBody(res, expectedCode);
    }

    private void getExpectError(String uri, int expectedStatus, String expectedCode) throws Exception {
        assertThat(DOC_ERROR_STATUS_TABLE.get(expectedCode)).isEqualTo(expectedStatus);
        MvcResult res = mockMvc.perform(get(uri))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        assertTwoKeyErrorBody(res, expectedCode);
    }

    private static void assertTwoKeyErrorBody(MvcResult res, String expectedCode) throws Exception {
        JsonNode err = MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(fieldNamesOf(err)).containsExactly("error", "message");
        assertThat(err.get("error").asText()).isEqualTo(expectedCode);
        assertThat(err.get("message").asText()).isNotBlank();
    }

    private long countRows(String table) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ==================== 12. 步骤 6.4 三分支结束判定、pending_missing_confirmation 单源切片与零模型人工确认闭环及全层反例 ====================

    @Test
    void step64EndingJudgmentAndConfirmMissingTempEndToEndAndErrorContracts() throws Exception {
        importAndFinalizeSamplesAndGoal();

        try (LocalOpenAiStub stub = new LocalOpenAiStub(this::handleStep64EndingAndConfirmPrompt)) {
            ProviderConfigView stubProvider = aiConfigManagementService.createProvider(new ProviderUpsertCommand(
                    "step64-openai-stub",
                    "步骤 6.4 本地确定性 OpenAI 桩",
                    "openai",
                    stub.baseUrl(),
                    "step64-stub-api-key-123456",
                    false,
                    null,
                    30,
                    2048,
                    true,
                    "步骤 6.4 测试专用本地通道"
            ));
            ModelInstanceView defaultModel = aiConfigManagementService.createInstance(new InstanceUpsertCommand(
                    "step64-openai-default",
                    "步骤 6.4 默认模型实例",
                    stubProvider.id(),
                    "gpt-4o-mini-stub",
                    true,
                    true,
                    "步骤 6.4 测试默认启用实例"
            ));

            // ---------- 1a) start 触发列表重复置受阻 -> 直接收口为 已结束 / 未完成（无受阻子实例 已完成，含受阻父实例 处理中） ----------
            String blkStartId = previewAndPrepare("end_blk_start_s1", "def/sample/list/team@1");
            JsonNode blkStartRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    blkStartId,
                    "end_blk_start_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀磐石团队档：磐石攻坚组；组员一（担任负责人林晓峰🚀，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。",
                    null,
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(blkStartRt);
            assertThat(blkStartRt.has("pending_missing_confirmation")).isFalse();
            assertThat(blkStartRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(blkStartRt.path("execution").path("outcome").asText()).isEqualTo("未完成");
            assertThat(blkStartRt.path("instances")).hasSize(2);
            JsonNode blkTeamRoot = blkStartRt.path("instances").get(0);
            JsonNode blkChildPerson = blkStartRt.path("instances").get(1);
            assertThat(blkTeamRoot.path("status").asText()).isEqualTo("处理中");
            assertThat(findFieldNode(blkTeamRoot, "tags").path("status").asText()).isEqualTo("受阻");
            assertThat(findFieldNode(blkTeamRoot, "tags").path("items")).isEmpty();
            assertThat(blkChildPerson.path("status").asText()).isEqualTo("已完成");

            // ---------- 1b) 受阻 + 待引导 -> start 先停在 执行中，最后一条待引导经 answer 消去后立即收口为 已结束 / 未完成 ----------
            String blkAnsId = previewAndPrepare("end_blk_ans_s1", "def/sample/list/team@1");
            JsonNode blkAnsPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    blkAnsId,
                    "end_blk_ans_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀星陨团队档：星陨攻坚组；组员一（担任负责人但姓名待补，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。",
                    null,
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(blkAnsPausedRt);
            assertThat(blkAnsPausedRt.has("pending_missing_confirmation")).isFalse();
            assertThat(blkAnsPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(blkAnsPausedRt.path("execution").has("outcome")).isFalse();
            assertThat(findFieldNode(blkAnsPausedRt.path("instances").get(0), "tags").path("status").asText())
                    .isEqualTo("受阻");
            assertThat(findFieldNode(blkAnsPausedRt.path("instances").get(1), "name").path("status").asText())
                    .isEqualTo("待引导");

            JsonNode blkAnsGuide = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(blkAnsId, "end_blk_ans_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");
            assertThat(blkAnsGuide.path("asking_field").asText()).isEqualTo("name");

            JsonNode blkAnsweredRt = postJsonExpectOk("/api/executions/answer", buildAnswerRequest(
                    blkAnsId,
                    "end_blk_ans_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    blkAnsGuide.path("problem_id").asText(),
                    "name",
                    blkAnsGuide.path("question").asText(),
                    "🚀补充登记：该负责人组员姓名为林晓峰🚀。",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(blkAnsweredRt);
            assertThat(blkAnsweredRt.has("pending_missing_confirmation")).isFalse();
            assertThat(blkAnsweredRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(blkAnsweredRt.path("execution").path("outcome").asText()).isEqualTo("未完成");
            assertThat(blkAnsweredRt.path("annotations")).hasSize(1);
            assertThat(blkAnsweredRt.path("instances").get(0).path("status").asText()).isEqualTo("处理中");
            assertThat(blkAnsweredRt.path("instances").get(2).path("voided").asBoolean()).isFalse();
            assertThat(blkAnsweredRt.path("instances").get(2).path("status").asText()).isEqualTo("已完成");

            // ---------- 1c) 受阻 + 待引导 -> 最后一条待引导经 mark-missing-temp 记为暂缺后，不等人工确认立即结束为 已结束 / 未完成 ----------
            String blkMissId = previewAndPrepare("end_blk_miss_s1", "def/sample/list/team@1");
            JsonNode blkMissPausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    blkMissId,
                    "end_blk_miss_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀星陨团队档：星陨攻坚组；组员一（担任负责人但姓名待补，30岁，正式会员）；团队标签【DUP_TAGS】含首次研发标记与二次研发标记。",
                    null,
                    null
            ));
            assertThat(blkMissPausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            JsonNode blkMissGuide = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(blkMissId, "end_blk_miss_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");

            JsonNode blkAfterMissRt = postJsonExpectOk("/api/executions/mark-missing-temp", buildMarkMissingTempRequest(
                    blkMissId,
                    "end_blk_miss_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    blkMissGuide.path("problem_id").asText(),
                    "人事档案室",
                    "下周补交",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(blkAfterMissRt);
            assertThat(blkAfterMissRt.has("pending_missing_confirmation"))
                    .as("活跃树并存受阻字段时必须直接结束为未完成，严禁输出 pending_missing_confirmation")
                    .isFalse();
            assertThat(blkAfterMissRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(blkAfterMissRt.path("execution").path("outcome").asText()).isEqualTo("未完成");
            assertThat(findFieldNode(blkAfterMissRt.path("instances").get(0), "tags").path("status").asText())
                    .isEqualTo("受阻");
            assertThat(findFieldNode(blkAfterMissRt.path("instances").get(1), "name").path("status").asText())
                    .isEqualTo("暂缺");

            // ---------- 2) 准备 3 条仅剩暂缺收敛的待确认执行 + 辅助第 3 层反例执行，随后彻底停用并删除全部 AI 模型配置 ----------
            // M1：两层 team@1 -> person@1（members[1] 已完成，members[2] 含 name 与 is_member 两项暂缺及非空 deferred_checks）
            String m1ExecId = previewAndPrepare("end_confirm_multi_s1", "def/sample/list/team@1");
            JsonNode m1PausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    m1ExecId,
                    "end_confirm_multi_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀启明团队档：启明攻坚组；组员一（担任负责人林晓峰🚀，30岁，正式会员）；组员二（姓名未填，29岁，会员待核）；团队标签归属研发。",
                    null,
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m1PausedRt);
            assertThat(m1PausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(m1PausedRt.has("pending_missing_confirmation")).isFalse();
            assertThat(m1PausedRt.path("instances")).hasSize(3);
            assertThat(m1PausedRt.path("instances").get(1).path("status").asText()).isEqualTo("已完成");
            assertThat(m1PausedRt.path("instances").get(2).path("status").asText()).isEqualTo("处理中");
            String m1Member2Pos = m1PausedRt.path("instances").get(2).path("position").asText();

            JsonNode m1Guide1 = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");
            assertThat(m1Guide1.path("asking_field").asText()).isEqualTo("name");
            JsonNode m1AfterMiss1 = postJsonExpectOk("/api/executions/mark-missing-temp", buildMarkMissingTempRequest(
                    m1ExecId,
                    "end_confirm_multi_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    m1Guide1.path("problem_id").asText(),
                    "人力资源部",
                    "入职次日补齐",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m1AfterMiss1);
            assertThat(m1AfterMiss1.has("pending_missing_confirmation"))
                    .as("仍余 is_member 待引导时不得提前输出 pending_missing_confirmation")
                    .isFalse();

            JsonNode m1Guide2 = postJsonExpectOk(
                    "/api/executions/guide-question",
                    buildResumeRequest(m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中", null)
            ).get("guide");
            assertThat(m1Guide2.path("asking_field").asText()).isEqualTo("is_member");
            JsonNode m1PendingRt = postJsonExpectOk("/api/executions/mark-missing-temp", buildMarkMissingTempRequest(
                    m1ExecId,
                    "end_confirm_multi_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    m1Guide2.path("problem_id").asText(),
                    "会员运营组",
                    "月底核账前",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m1PendingRt);
            assertThat(JsonResultComparator.equalsStrict(
                    m1PendingRt,
                    getJsonExpectOk("/api/executions/runtime?execution_id=" + m1ExecId)
            )).isTrue();
            assertThat(m1PendingRt.path("execution").path("status").asText()).isEqualTo("执行中");
            assertThat(m1PendingRt.has("pending_missing_confirmation")).isTrue();
            JsonNode m1Pmc = m1PendingRt.get("pending_missing_confirmation");
            assertThat(fieldNamesOf(m1Pmc)).containsExactly("missing_fields", "deferred_checks");
            assertThat(m1Pmc.path("missing_fields")).hasSize(2);
            assertThat(m1Pmc.path("missing_fields").get(0).asText()).isEqualTo(m1Member2Pos + "/name");
            assertThat(m1Pmc.path("missing_fields").get(1).asText()).isEqualTo(m1Member2Pos + "/is_member");
            List<String> m1ActualDeferred = new ArrayList<>();
            for (JsonNode dc : m1Pmc.path("deferred_checks")) {
                m1ActualDeferred.add(dc.asText());
            }
            assertThat(m1ActualDeferred).contains("def/sample/basic/person@1#类型校验1");

            // M2：def/goal/restriction@1（nature 暂缺，deferred_checks 为空数组 []）
            String m2ExecId = previewAndPrepare("end_zero_def_s1", "def/goal/restriction@1");
            JsonNode m2PausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    m2ExecId,
                    "end_zero_def_s1",
                    "def/goal/restriction@1",
                    "已就绪",
                    "🚀红线限制档：严禁修改正式库业务数据，性质待法务确认。",
                    null,
                    null
            ));
            assertThat(m2PausedRt.path("execution").path("status").asText()).isEqualTo("执行中");
            String m2ProbId = m2PausedRt.path("problems")
                    .get(m2PausedRt.path("problems").size() - 1)
                    .path("problem_id")
                    .asText();
            JsonNode m2PendingRt = postJsonExpectOk("/api/executions/mark-missing-temp", buildMarkMissingTempRequest(
                    m2ExecId,
                    "end_zero_def_s1",
                    "def/goal/restriction@1",
                    "执行中",
                    m2ProbId,
                    "法务合规部",
                    "评审会后",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m2PendingRt);
            assertThat(m2PendingRt.has("pending_missing_confirmation")).isTrue();
            String m2ExpectedFieldPos = "inst/end_zero_def_s1[" + m2ExecId + "]/nature";
            assertThat(m2PendingRt.path("pending_missing_confirmation").path("missing_fields")).hasSize(1);
            assertThat(m2PendingRt.path("pending_missing_confirmation").path("missing_fields").get(0).asText())
                    .isEqualTo(m2ExpectedFieldPos);
            assertThat(m2PendingRt.path("pending_missing_confirmation").path("deferred_checks")).isEmpty();

            // M3：def/sample/list/team@1（members 记暂缺级联 leader、deputies，用于验证 "放弃"）
            String m3ExecId = previewAndPrepare("end_abandon_s1", "def/sample/list/team@1");
            JsonNode m3PausedRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    m3ExecId,
                    "end_abandon_s1",
                    "def/sample/list/team@1",
                    "已就绪",
                    "🚀远航筹备档：远航筹备组，成员花名册尚未定稿，团队标签归属研发。",
                    null,
                    null
            ));
            String m3ProbId = m3PausedRt.path("problems")
                    .get(m3PausedRt.path("problems").size() - 1)
                    .path("problem_id")
                    .asText();
            JsonNode m3PendingRt = postJsonExpectOk("/api/executions/mark-missing-temp", buildMarkMissingTempRequest(
                    m3ExecId,
                    "end_abandon_s1",
                    "def/sample/list/team@1",
                    "执行中",
                    m3ProbId,
                    "组织人事部",
                    "2027-02-01前",
                    null
            ));
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m3PendingRt);
            assertThat(m3PendingRt.has("pending_missing_confirmation")).isTrue();
            List<String> m3ActualMissing = new ArrayList<>();
            for (JsonNode mf : m3PendingRt.path("pending_missing_confirmation").path("missing_fields")) {
                m3ActualMissing.add(mf.asText());
            }
            List<String> m3ActualDeferred = new ArrayList<>();
            for (JsonNode dc : m3PendingRt.path("pending_missing_confirmation").path("deferred_checks")) {
                m3ActualDeferred.add(dc.asText());
            }
            assertThat(m3ActualMissing).containsExactly(
                    "inst/end_abandon_s1[" + m3ExecId + "]/members",
                    "inst/end_abandon_s1[" + m3ExecId + "]/leader",
                    "inst/end_abandon_s1[" + m3ExecId + "]/deputies"
            );
            assertThat(m3ActualDeferred).containsExactly("def/sample/list/team@1#类型校验1");

            // 预置第 3 层门卫反例所需的各类状态执行记录（在停用删除 AI 模型前完成需要模型的启动）
            String stillGuideId = previewAndPrepare("end_err_guide_s1", "def/goal/restriction@1");
            postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    stillGuideId,
                    "end_err_guide_s1",
                    "def/goal/restriction@1",
                    "已就绪",
                    "🚀红线限制档：严禁修改正式库业务数据，性质待法务确认。",
                    null,
                    null
            ));
            String zeroMissingId = previewAndPrepare("end_err_zeromiss_s1", "def/goal/restriction@1");
            JsonNode zeroMissDoneRt = postJsonExpectOk("/api/executions/start", buildStartRawDocsRequest(
                    zeroMissingId,
                    "end_err_zeromiss_s1",
                    "def/goal/restriction@1",
                    "已就绪",
                    "🚀红线完结档：严禁修改正式库业务数据，性质属不可商量。",
                    null,
                    null
            ));
            assertThat(zeroMissDoneRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(zeroMissDoneRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE run_execution SET status = 'RUNNING', outcome = NULL, ended_at = NULL "
                        + "WHERE ident = '" + zeroMissingId + "'");
                stmt.executeUpdate("UPDATE run_instance SET status = 'PROCESSING', completed_at = NULL "
                        + "WHERE ident = '" + zeroMissingId + "'");
            }
            assertThat(getJsonExpectOk("/api/executions/runtime?execution_id=" + zeroMissingId)
                    .has("pending_missing_confirmation")).isFalse();

            String plannedOnlyId = previewAndPrepare("end_err_planned_s1", "def/sample/basic/person@1");
            String createdNoPlanId = new LinkRuntimeService(dataSource)
                    .createExecution("end_err_created_s1", "def/sample/basic/person@1")
                    .executionId();
            String noRootRunningId = previewAndPrepare("end_err_noroot_s1", "def/sample/basic/person@1");
            markExecutionRunningDirectly(noRootRunningId);
            String dynRunningId = previewAndPrepare("end_err_dyn_s1", "def/goal/goal@1");
            markExecutionRunningDirectly(dynRunningId);
            String paramRunningId = previewAndPrepare("end_err_param_s1", "def/sample/param/task@1");
            new SrcRuntimeService(dataSource).registerDoc(paramRunningId, "原始数据", "未绑定参数测试", null);
            markExecutionRunningDirectly(paramRunningId);
            new InstRuntimeService(dataSource).createRoot(paramRunningId, List.of("src/d1"));
            String pendingFieldRunningId = previewAndPrepare("end_err_pending_s1", "def/sample/basic/person@1");
            new SrcRuntimeService(dataSource).registerDoc(pendingFieldRunningId, "原始数据", "待处理字段测试", null);
            markExecutionRunningDirectly(pendingFieldRunningId);
            new InstRuntimeService(dataSource).createRoot(pendingFieldRunningId, List.of("src/d1"));

            // 彻底停用并删除系统内全部 AI 模型实例与通道配置，同时将本地桩设为一旦被调用即失败
            aiConfigManagementService.updateInstance(defaultModel.id(), new InstanceUpsertCommand(
                    null, null, null, null, false, false, null
            ));
            for (ModelInstanceView instView : aiConfigManagementService.listInstances(false)) {
                aiConfigManagementService.deleteInstance(instView.id());
            }
            for (ProviderConfigView provView : aiConfigManagementService.listProviders()) {
                aiConfigManagementService.deleteProvider(provView.id());
            }
            assertThat(countRows("ai_model_instance")).isZero();
            assertThat(countRows("ai_provider_config")).isZero();
            stub.setHandler(req -> {
                throw new AssertionError("confirm-missing-temp 必须零 AI 模型依赖，不得发起任何模型调用: " + req.callKind());
            });

            long aiLogsBeforeZeroModelConfirm = countRows("ai_call_log");
            long aiCacheBeforeZeroModelConfirm = countRows("ai_cache");
            long identBeforeZeroModelConfirm = countRows("run_ident");

            // ---------- 3) 防过期盲签 409 MISSING_CONFIRMATION_STALE（expected_missing_fields 与 expected_deferred_checks 各自漏报与多报） ----------
            Map<String, Long> beforeStaleCounts = snapshotRuntimeTableCounts();
            // 3a) expected_missing_fields 漏报（仅传 1 项，实际 2 项）
            postJsonExpectError(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中",
                            "确认完成",
                            List.of(m1Member2Pos + "/name"),
                            m1ActualDeferred
                    ),
                    409,
                    "MISSING_CONFIRMATION_STALE"
            );
            // 3b) expected_missing_fields 多报（多传已确认的 age）
            postJsonExpectError(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中",
                            "确认完成",
                            List.of(m1Member2Pos + "/name", m1Member2Pos + "/is_member", m1Member2Pos + "/age"),
                            m1ActualDeferred
                    ),
                    409,
                    "MISSING_CONFIRMATION_STALE"
            );
            // 3c) expected_deferred_checks 漏报（传空数组 []，实际非空）
            postJsonExpectError(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中",
                            "确认完成",
                            List.of(m1Member2Pos + "/name", m1Member2Pos + "/is_member"),
                            List.of()
                    ),
                    409,
                    "MISSING_CONFIRMATION_STALE"
            );
            // 3d) expected_deferred_checks 多报（多传未暂缓的字段校验）
            List<String> overReportedDeferred = new ArrayList<>(m1ActualDeferred);
            overReportedDeferred.add("def/sample/basic/person@1#age/字段校验1");
            postJsonExpectError(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中",
                            "确认完成",
                            List.of(m1Member2Pos + "/name", m1Member2Pos + "/is_member"),
                            overReportedDeferred
                    ),
                    409,
                    "MISSING_CONFIRMATION_STALE"
            );
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(beforeStaleCounts);

            // ---------- 4) 无任何 AI 模型下执行 "确认完成"（多层树自底向上封板 + 0 暂缓校验）与 "放弃" ----------
            // 4a) M1 多层树 "确认完成"（故意逆序传 expected_missing_fields 验证集合比较，跳过已完成 members[1] 将 members[2] 与父 team 封板为已完成）
            JsonNode m1ConfirmedRt = postJsonExpectOk(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中",
                            "确认完成",
                            List.of(m1Member2Pos + "/is_member", m1Member2Pos + "/name"),
                            m1ActualDeferred
                    )
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m1ConfirmedRt);
            assertThat(JsonResultComparator.equalsStrict(
                    m1ConfirmedRt,
                    getJsonExpectOk("/api/executions/runtime?execution_id=" + m1ExecId)
            )).isTrue();
            assertThat(m1ConfirmedRt.has("pending_missing_confirmation")).isFalse();
            assertThat(m1ConfirmedRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(m1ConfirmedRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(m1ConfirmedRt.path("instances")).hasSize(3);
            for (JsonNode inst : m1ConfirmedRt.path("instances")) {
                assertThat(inst.path("status").asText()).isEqualTo("已完成");
            }
            JsonNode sealedMember2 = m1ConfirmedRt.path("instances").get(2);
            JsonNode sealedNameField = findFieldNode(sealedMember2, "name");
            assertThat(sealedNameField.path("status").asText()).isEqualTo("暂缺");
            assertThat(sealedNameField.path("provided_by").asText()).isEqualTo("人力资源部");
            assertThat(sealedNameField.path("provide_when").asText()).isEqualTo("入职次日补齐");
            JsonNode sealedMemberField = findFieldNode(sealedMember2, "is_member");
            assertThat(sealedMemberField.path("status").asText()).isEqualTo("暂缺");
            assertThat(sealedMemberField.path("provided_by").asText()).isEqualTo("会员运营组");
            assertThat(sealedMemberField.path("provide_when").asText()).isEqualTo("月底核账前");

            // 4b) M2 expected_deferred_checks: []（0 项暂缓校验）合法通过 "确认完成"
            JsonNode m2ConfirmedRt = postJsonExpectOk(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m2ExecId, "end_zero_def_s1", "def/goal/restriction@1", "执行中",
                            "确认完成",
                            List.of(m2ExpectedFieldPos),
                            List.of()
                    )
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m2ConfirmedRt);
            assertThat(m2ConfirmedRt.has("pending_missing_confirmation")).isFalse();
            assertThat(m2ConfirmedRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(m2ConfirmedRt.path("execution").path("outcome").asText()).isEqualTo("完成");
            assertThat(m2ConfirmedRt.path("instances").get(0).path("status").asText()).isEqualTo("已完成");
            assertThat(findFieldNode(m2ConfirmedRt.path("instances").get(0), "nature").path("status").asText())
                    .isEqualTo("暂缺");

            // 4c) M3 无任何 AI 模型下执行 "放弃"（实例保持 处理中，执行流转为 已结束 / 未完成，pending_missing_confirmation 消失）
            JsonNode m3AbandonedRt = postJsonExpectOk(
                    "/api/executions/confirm-missing-temp",
                    buildConfirmMissingTempRequest(
                            m3ExecId, "end_abandon_s1", "def/sample/list/team@1", "执行中",
                            "放弃",
                            m3ActualMissing,
                            m3ActualDeferred
                    )
            );
            CrossModuleRuntimeConcurrencyVerifier.assertRuntimeSnapshotReferentialClosure(m3AbandonedRt);
            assertThat(m3AbandonedRt.has("pending_missing_confirmation")).isFalse();
            assertThat(m3AbandonedRt.path("execution").path("status").asText()).isEqualTo("已结束");
            assertThat(m3AbandonedRt.path("execution").path("outcome").asText()).isEqualTo("未完成");
            JsonNode abandonedRoot = m3AbandonedRt.path("instances").get(0);
            assertThat(abandonedRoot.path("status").asText()).isEqualTo("处理中");
            for (String fn : List.of("members", "leader", "deputies")) {
                JsonNode fNode = findFieldNode(abandonedRoot, fn);
                assertThat(fNode.path("status").asText()).isEqualTo("暂缺");
                assertThat(fNode.path("provided_by").asText()).isEqualTo("组织人事部");
                assertThat(fNode.path("provide_when").asText()).isEqualTo("2027-02-01前");
            }

            assertThat(countRows("ai_call_log")).isEqualTo(aiLogsBeforeZeroModelConfirm);
            assertThat(countRows("ai_cache")).isEqualTo(aiCacheBeforeZeroModelConfirm);
            assertThat(countRows("run_ident")).isEqualTo(identBeforeZeroModelConfirm);

            // ---------- 5) POST /api/executions/confirm-missing-temp 第 1–3 层全量反例与 401 鉴权（零副作用核对） ----------
            Map<String, Long> negBaseline = snapshotRuntimeTableCounts();
            String confirmPath = "/api/executions/confirm-missing-temp";

            // 5a) 第 1 层：空体、非法 UTF-8、UTF-8 BOM、重复键、尾部垃圾、顶层非对象/空对象、属性值为 null / {}、expected_missing_fields: []
            postBytesExpectError(confirmPath, new byte[0], 400, "FORMAT_STRUCTURE_INVALID");
            postBytesExpectError(confirmPath, new byte[]{(byte) 0xFF, (byte) 0xFE}, 400, "FORMAT_STRUCTURE_INVALID");
            postBytesExpectError(confirmPath, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'},
                    400, "FORMAT_STRUCTURE_INVALID");
            for (String nonObj : List.of("[]", "\"x\"", "123", "null", "{}")) {
                postRawExpectError(confirmPath, nonObj, 400, "FORMAT_STRUCTURE_INVALID");
            }
            postRawExpectError(confirmPath,
                    "{\"execution_id\":\"r01\",\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                            + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],\"expected_deferred_checks\":[]}",
                    400, "FORMAT_STRUCTURE_INVALID");
            postRawExpectError(confirmPath,
                    "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                            + "\"decision\":null,\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],\"expected_deferred_checks\":[]}",
                    400, "FORMAT_STRUCTURE_INVALID");
            // expected_missing_fields: [] 必须在第 1 层返回 400 FORMAT_STRUCTURE_INVALID（优先于第 2 层 execution_id 词法检查）
            postRawExpectError(confirmPath,
                    "{\"execution_id\":\"1bad_id\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                            + "\"decision\":\"确认完成\",\"expected_missing_fields\":[],\"expected_deferred_checks\":[]}",
                    400, "FORMAT_STRUCTURE_INVALID");
            for (String badCur : List.of("null", "{}", "[]", "\"str\"", "123")) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":" + badCur
                                + ",\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],\"expected_deferred_checks\":[]}",
                        400, "FORMAT_STRUCTURE_INVALID");
            }

            // 5b) 第 1 层：未知键（含 model_instance、fake_ai、step_script、prompt_version、state）与缺必填键
            for (String forbiddenKey : List.of(
                    "model_instance", "fake_ai", "step_script", "prompt_version", "state", "extra_key"
            )) {
                ObjectNode badKeyReq = buildConfirmMissingTempRequest(
                        "r01", "s1", "def/goal/restriction@1", "执行中",
                        "确认完成", List.of("inst/s1[r01]/nature"), List.of()
                );
                badKeyReq.put(forbiddenKey, "forbidden");
                postJsonExpectError(confirmPath, badKeyReq, 400, "FORMAT_KEY_UNKNOWN");
            }
            for (String requiredKey : List.of(
                    "execution_id",
                    "expected_current",
                    "decision",
                    "expected_missing_fields",
                    "expected_deferred_checks"
            )) {
                ObjectNode missingKeyReq = buildConfirmMissingTempRequest(
                        "r01", "s1", "def/goal/restriction@1", "执行中",
                        "确认完成", List.of("inst/s1[r01]/nature"), List.of()
                );
                missingKeyReq.remove(requiredKey);
                postJsonExpectError(confirmPath, missingKeyReq, 400, "FORMAT_KEY_MISSING");
            }

            // 5c) 第 2 层：execution_id -> expected_current -> decision -> expected_missing_fields -> expected_deferred_checks
            for (String badExecId : List.of("\"1bad\"", "\"r_1\"", "\"\"", "123")) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":" + badExecId
                                + ",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"非法决定\",\"expected_missing_fields\":123,\"expected_deferred_checks\":123}",
                        400, "EXECUTION_ID_INVALID");
            }
            postRawExpectError(confirmPath,
                    "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\",\"extra\":1},"
                            + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],\"expected_deferred_checks\":[]}",
                    400, "FORMAT_KEY_UNKNOWN");
            postRawExpectError(confirmPath,
                    "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\"},"
                            + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],\"expected_deferred_checks\":[]}",
                    400, "FORMAT_KEY_MISSING");
            postRawExpectError(confirmPath,
                    "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"Bad-Stage\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                            + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],\"expected_deferred_checks\":[]}",
                    400, "FORMAT_VALUE_INVALID");

            for (String badDecision : List.of("\"同意\"", "\"完成\"", "\"\"", "123", "true")) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":" + badDecision
                                + ",\"expected_missing_fields\":[\"bad_inst_pos\"],\"expected_deferred_checks\":[\"bad_def_pos\"]}",
                        400, "FORMAT_VALUE_INVALID");
            }

            // expected_missing_fields：非数组 -> 400 FORMAT_STRUCTURE_INVALID；首遍元素非字符串或词法非法 -> 400 INSTANCE_POSITION_INVALID；次遍实例级位置或重复 -> 400 FORMAT_VALUE_INVALID
            for (String nonArr : List.of("\"inst/s1[r01]/nature\"", "123", "true", "{\"a\":1}")) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"确认完成\",\"expected_missing_fields\":" + nonArr
                                + ",\"expected_deferred_checks\":[\"bad_def_pos\"]}",
                        400, "FORMAT_STRUCTURE_INVALID");
            }
            for (String badInstList : List.of(
                    "[123]",
                    "[null]",
                    "[\"not_an_inst_pos\"]",
                    "[\"def/goal/restriction@1#nature\"]",
                    "[\"inst/s1[r01]\", \"bad_pos\"]"
            )) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"确认完成\",\"expected_missing_fields\":" + badInstList
                                + ",\"expected_deferred_checks\":123}",
                        400, "INSTANCE_POSITION_INVALID");
            }
            for (String nonFieldOrDupList : List.of(
                    "[\"inst/s1[r01]\"]",
                    "[\"inst/s1[r01]/members[r02]\"]",
                    "[\"inst/s1[r01]/nature\", \"inst/s1[r01]/nature\"]"
            )) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"确认完成\",\"expected_missing_fields\":" + nonFieldOrDupList
                                + ",\"expected_deferred_checks\":123}",
                        400, "FORMAT_VALUE_INVALID");
            }

            // expected_deferred_checks：非数组 -> 400 FORMAT_STRUCTURE_INVALID；首遍元素非字符串或词法非法 -> 400 DEF_POSITION_INVALID；次遍非校验成员或重复 -> 400 FORMAT_VALUE_INVALID
            for (String nonArr : List.of("\"def/goal/restriction@1#类型校验1\"", "123", "false", "{\"a\":1}")) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],"
                                + "\"expected_deferred_checks\":" + nonArr + "}",
                        400, "FORMAT_STRUCTURE_INVALID");
            }
            for (String badDefList : List.of(
                    "[123]",
                    "[null]",
                    "[\"not_a_def_pos\"]",
                    "[\"inst/s1[r01]/nature\"]",
                    "[\"def/sample/basic/person@1#name\", \"bad_def\"]"
            )) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],"
                                + "\"expected_deferred_checks\":" + badDefList + "}",
                        400, "DEF_POSITION_INVALID");
            }
            for (String nonCheckOrDupDefList : List.of(
                    "[\"def/sample/basic/person@1\"]",
                    "[\"def/sample/basic/person@1#name\"]",
                    "[\"def/sample/param/task@1#$deadline\"]",
                    "[\"def/sample/basic/person@1#定义句\"]",
                    "[\"def/sample/param/milestone@1#tasks/传参$deadline\"]",
                    "[\"def/sample/basic/person@1#类型校验1\", \"def/sample/basic/person@1#类型校验1\"]"
            )) {
                postRawExpectError(confirmPath,
                        "{\"execution_id\":\"r01\",\"expected_current\":{\"stage\":\"s1\",\"entry_type\":\"def/goal/restriction@1\",\"status\":\"执行中\"},"
                                + "\"decision\":\"确认完成\",\"expected_missing_fields\":[\"inst/s1[r01]/nature\"],"
                                + "\"expected_deferred_checks\":" + nonCheckOrDupDefList + "}",
                        400, "FORMAT_VALUE_INVALID");
            }
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(negBaseline);

            // 5d) 第 3 层：EXECUTION_NOT_FOUND -> EXECUTION_STATE_CHANGED -> PLAN_NOT_FOUND -> EXECUTION_STATE_INVALID -> DYNAMIC_TYPE_NOT_SUPPORTED -> ROOT_INSTANCE_NOT_FOUND -> ENTRY_PARAMS_UNBOUND
            for (String missingId : List.of("r99", "r" + "a".repeat(32))) {
                postJsonExpectError(confirmPath,
                        buildConfirmMissingTempRequest(
                                missingId, "s1", "def/goal/restriction@1", "执行中",
                                "确认完成", List.of("inst/s1[" + missingId + "]/nature"), List.of()
                        ),
                        404, "EXECUTION_NOT_FOUND");
            }

            // expected_current 失配优先于 PLAN_NOT_FOUND 与 EXECUTION_STATE_INVALID 返回 409 EXECUTION_STATE_CHANGED
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            createdNoPlanId, "end_err_created_s1", "def/sample/basic/person@1", "执行中",
                            "确认完成", List.of("inst/end_err_created_s1[" + createdNoPlanId + "]/name"), List.of()
                    ),
                    409, "EXECUTION_STATE_CHANGED");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "执行中",
                            "确认完成", List.of(m1Member2Pos + "/name", m1Member2Pos + "/is_member"), m1ActualDeferred
                    ),
                    409, "EXECUTION_STATE_CHANGED");

            // 无计划 "已创建" 态携带匹配 expected_current -> 404 PLAN_NOT_FOUND
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            createdNoPlanId, "end_err_created_s1", "def/sample/basic/person@1", "已创建",
                            "确认完成", List.of("inst/end_err_created_s1[" + createdNoPlanId + "]/name"), List.of()
                    ),
                    404, "PLAN_NOT_FOUND");

            // 未启动 "已就绪" 态与已结束二次确认（确认完成态 + 放弃态） -> 409 EXECUTION_STATE_INVALID
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            plannedOnlyId, "end_err_planned_s1", "def/sample/basic/person@1", "已就绪",
                            "确认完成", List.of("inst/end_err_planned_s1[" + plannedOnlyId + "]/name"), List.of()
                    ),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            m1ExecId, "end_confirm_multi_s1", "def/sample/list/team@1", "已结束",
                            "确认完成", List.of(m1Member2Pos + "/name", m1Member2Pos + "/is_member"), m1ActualDeferred
                    ),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            m3ExecId, "end_abandon_s1", "def/sample/list/team@1", "已结束",
                            "放弃", m3ActualMissing, m3ActualDeferred
                    ),
                    409, "EXECUTION_STATE_INVALID");

            // 动态类型计划、无存活根实例（严格先于 0 暂缺及过期门卫）、入口含未绑定依据参数
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            dynRunningId, "end_err_dyn_s1", "def/goal/goal@1", "执行中",
                            "确认完成", List.of("inst/end_err_dyn_s1[" + dynRunningId + "]/beneficiaries"), List.of()
                    ),
                    409, "DYNAMIC_TYPE_NOT_SUPPORTED");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            noRootRunningId, "end_err_noroot_s1", "def/sample/basic/person@1", "执行中",
                            "确认完成", List.of("inst/end_err_noroot_s1[" + noRootRunningId + "]/name"), List.of()
                    ),
                    409, "ROOT_INSTANCE_NOT_FOUND");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            paramRunningId, "end_err_param_s1", "def/sample/param/task@1", "执行中",
                            "确认完成", List.of("inst/end_err_param_s1[" + paramRunningId + "]/title"), List.of()
                    ),
                    409, "ENTRY_PARAMS_UNBOUND");

            // "执行中" 但仍含待处理字段、仍含待引导字段、或活跃树 0 暂缺字段 -> 409 EXECUTION_STATE_INVALID
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            pendingFieldRunningId, "end_err_pending_s1", "def/sample/basic/person@1", "执行中",
                            "确认完成", List.of("inst/end_err_pending_s1[" + pendingFieldRunningId + "]/name"), List.of()
                    ),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            stillGuideId, "end_err_guide_s1", "def/goal/restriction@1", "执行中",
                            "确认完成", List.of("inst/end_err_guide_s1[" + stillGuideId + "]/nature"), List.of()
                    ),
                    409, "EXECUTION_STATE_INVALID");
            postJsonExpectError(confirmPath,
                    buildConfirmMissingTempRequest(
                            zeroMissingId, "end_err_zeromiss_s1", "def/goal/restriction@1", "执行中",
                            "确认完成", List.of("inst/end_err_zeromiss_s1[" + zeroMissingId + "]/nature"), List.of()
                    ),
                    409, "EXECUTION_STATE_INVALID");
            assertThat(snapshotRuntimeTableCounts()).isEqualTo(negBaseline);

            // 5e) ApiTokenAuthFilter 对 /api/executions/confirm-missing-temp 的 401 鉴权拦截
            String prevToken = securityProperties.getApiToken();
            try {
                securityProperties.setApiToken("step-64-confirm-token");
                mockMvc.perform(post(confirmPath)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                        .andExpect(status().isUnauthorized());
            } finally {
                securityProperties.setApiToken(prevToken);
            }
        }
    }

    private static ObjectNode buildConfirmMissingTempRequest(
            String executionId,
            String expectedStage,
            String expectedEntryType,
            String expectedStatus,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks
    ) {
        ObjectNode req = NF.objectNode();
        req.put("execution_id", executionId);
        req.set("expected_current", NF.objectNode()
                .put("stage", expectedStage)
                .put("entry_type", expectedEntryType)
                .put("status", expectedStatus));
        req.put("decision", decision);
        ArrayNode mfArr = NF.arrayNode(expectedMissingFields.size());
        for (String mf : expectedMissingFields) {
            mfArr.add(mf);
        }
        req.set("expected_missing_fields", mfArr);
        ArrayNode dcArr = NF.arrayNode(expectedDeferredChecks.size());
        for (String dc : expectedDeferredChecks) {
            dcArr.add(dc);
        }
        req.set("expected_deferred_checks", dcArr);
        return req;
    }

    private StubResponse handleStep64EndingAndConfirmPrompt(StubRequest req) {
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
                            yield StubResponse.chatJson(foundExtract("磐石攻坚", "磐石攻坚组"));
                        }
                        if (matAll.contains("星陨攻坚组")) {
                            yield StubResponse.chatJson(foundExtract("星陨攻坚", "星陨攻坚组"));
                        }
                        if (matAll.contains("启明攻坚组")) {
                            yield StubResponse.chatJson(foundExtract("启明攻坚", "启明攻坚组"));
                        }
                        yield StubResponse.chatJson(foundExtract("远航筹备", "远航筹备组"));
                    }
                    case "姓名" -> {
                        if (matAll.contains("林晓峰🚀") && !mat0.contains("组员二")) {
                            yield StubResponse.chatJson(foundExtract("林晓峰", "林晓峰🚀"));
                        }
                        yield StubResponse.chatJson(notFoundReply());
                    }
                    case "年龄" -> {
                        if (mat0.contains("30岁")) {
                            yield StubResponse.chatJson(foundExtract("30", "30岁"));
                        }
                        if (mat0.contains("29岁")) {
                            yield StubResponse.chatJson(foundExtract("29", "29岁"));
                        }
                        yield StubResponse.chatJson(notFoundReply());
                    }
                    case "内容" -> StubResponse.chatJson(
                            foundExtract("严禁修改正式库业务数据", "严禁修改正式库业务数据")
                    );
                    default -> StubResponse.chatJson(notFoundReply());
                };
            }
            case "选择" -> {
                String fname = in.path("field").path("name").asText("");
                yield switch (fname) {
                    case "是否会员" -> {
                        if (mat0.contains("正式会员")) {
                            yield StubResponse.chatJson(foundSelect("是", "正式会员"));
                        }
                        if (mat0.contains("非会员")) {
                            yield StubResponse.chatJson(foundSelect("否", "非会员"));
                        }
                        yield StubResponse.chatJson(notFoundReply());
                    }
                    case "负责人" -> StubResponse.chatJson(foundSelect("1", "担任负责人"));
                    case "标签" -> StubResponse.chatJson(foundSelect("研发", "研发"));
                    case "性质" -> matAll.contains("不可商量")
                            ? StubResponse.chatJson(foundSelect("不可商量", "不可商量"))
                            : StubResponse.chatJson(notFoundReply());
                    default -> StubResponse.chatJson(notFoundReply());
                };
            }
            case "列项" -> {
                String fname = in.path("field").path("name").asText("");
                if ("成员".equals(fname)) {
                    if (mat0.contains("组员一（担任负责人林晓峰🚀，30岁，正式会员）；组员二（姓名未填，29岁，会员待核）")) {
                        yield StubResponse.chatJson(listItemsReply(List.of(
                                "组员一（担任负责人林晓峰🚀，30岁，正式会员）",
                                "组员二（姓名未填，29岁，会员待核）"
                        )));
                    }
                    if (mat0.contains("组员一（担任负责人林晓峰🚀，30岁，正式会员）")) {
                        yield StubResponse.chatJson(listItemsReply(List.of(
                                "组员一（担任负责人林晓峰🚀，30岁，正式会员）"
                        )));
                    }
                    if (mat0.contains("组员一（担任负责人但姓名待补，30岁，正式会员）")) {
                        yield StubResponse.chatJson(listItemsReply(List.of(
                                "组员一（担任负责人但姓名待补，30岁，正式会员）"
                        )));
                    }
                    yield StubResponse.chatJson(listItemsReply(List.of()));
                }
                if ("标签".equals(fname)) {
                    if (mat0.contains("【DUP_TAGS】")) {
                        yield StubResponse.chatJson(listItemsReply(List.of(
                                "首次研发标记",
                                "二次研发标记"
                        )));
                    }
                    if (mat0.contains("团队标签归属研发")) {
                        yield StubResponse.chatJson(listItemsReply(List.of("团队标签归属研发")));
                    }
                }
                yield StubResponse.chatJson(listItemsReply(List.of()));
            }
            case "列全核验" -> {
                String fname = in.path("field").path("name").asText("");
                if ("标签".equals(fname) && in.path("items").size() == 2) {
                    ObjectNode dupOut = NF.objectNode();
                    dupOut.put("complete", true);
                    dupOut.put("has_duplicate", true);
                    ArrayNode groups = NF.arrayNode();
                    ArrayNode g1 = NF.arrayNode();
                    g1.add(1);
                    g1.add(2);
                    groups.add(g1);
                    dupOut.set("duplicate_groups", groups);
                    dupOut.put("reason", "首次与二次研发标记均指代同一研发职能，存在重复");
                    yield StubResponse.chatJson(dupOut);
                }
                yield StubResponse.chatJson(NF.objectNode()
                        .put("complete", true)
                        .put("has_duplicate", false)
                        .put("reason", "列表项核验完整无重复"));
            }
            case "推断" -> StubResponse.chatJson(notFoundReply());
            case "字段校验（自然语言）" -> {
                ObjectNode out = NF.objectNode();
                out.put("conclusion", "是");
                out.set("evidence_quotes", NF.arrayNode());
                out.put("reason", "满足自然语言字段校验要求");
                yield StubResponse.chatJson(out);
            }
            case "类型校验（自然语言）" -> StubResponse.chatJson(NF.objectNode()
                    .put("conclusion", "是")
                    .put("reason", "年龄与生日无冲突"));
            case "生成引导问题" -> {
                String fm = in.path("field").path("fill_mode").asText("");
                ObjectNode out = NF.objectNode();
                out.put("question", "请补充" + in.path("field").path("name").asText("") + "的具体信息。");
                if ("选择".equals(fm)) {
                    out.set("options", in.path("field").path("options").deepCopy());
                }
                yield StubResponse.chatJson(out);
            }
            case "影响范围判定" -> StubResponse.chatJson(NF.objectNode()
                    .put("propagate", false)
                    .put("reason", "仅补充当前组员自身字段，无需向上传递"));
            case "还原检查" -> {
                ObjectNode out = NF.objectNode();
                out.set("covered", NF.arrayNode());
                out.set("omitted", NF.arrayNode());
                out.set("unassigned", NF.arrayNode());
                yield StubResponse.chatJson(out);
            }
            default -> throw new IllegalStateException("step64 测试未预期调用种类: " + req.callKind());
        };
    }

    private static boolean findStaticTypeDeprecated(JsonNode planNode, String versionedType) {
        for (JsonNode item : planNode.get("static_types")) {
            if (versionedType.equals(item.get("type").asText())) {
                return item.get("deprecated").asBoolean();
            }
        }
        throw new IllegalStateException("static_types 中未找到: " + versionedType);
    }

    private static List<String> fieldNamesOf(JsonNode node) {
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            names.add(it.next());
        }
        return names;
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
