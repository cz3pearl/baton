package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.execution.ExecutionPlanApiErrorCode;
import me.mzj.baton.execution.ExecutionPlanErrorMapper;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.link.ExecutionPlanBuilder;
import me.mzj.baton.lang.link.ExecutionPlanValidator;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.security.ApiTokenAuthFilter;
import me.mzj.baton.security.BatonSecurityProperties;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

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
     * 字面“错误码 → HTTP 状态码”对照表（严格对应 docs/design/execution-plan-api.md 第二节第 2 小节，共 16 项）。
     */
    private static final Map<String, Integer> DOC_ERROR_STATUS_TABLE = Map.ofEntries(
            // 400 格式与写法不对（9 项）
            Map.entry("FORMAT_STRUCTURE_INVALID", 400),
            Map.entry("FORMAT_KEY_UNKNOWN", 400),
            Map.entry("FORMAT_KEY_MISSING", 400),
            Map.entry("FORMAT_VALUE_INVALID", 400),
            Map.entry("IDENTIFIER_INVALID", 400),
            Map.entry("TYPE_INVALID", 400),
            Map.entry("TYPE_BUILTIN", 400),
            Map.entry("NOT_FINALIZED", 400),
            Map.entry("EXECUTION_ID_INVALID", 400),
            // 404 找不到（3 项）
            Map.entry("VERSION_NOT_FOUND", 404),
            Map.entry("EXECUTION_NOT_FOUND", 404),
            Map.entry("PLAN_NOT_FOUND", 404),
            // 409 与现状冲突（4 项）
            Map.entry("STORAGE_CONFLICT", 409),
            Map.entry("EXECUTION_ALREADY_ENDED", 409),
            Map.entry("PLAN_PREVIEW_STALE", 409),
            Map.entry("EXECUTION_STATE_CHANGED", 409)
    );

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private BatonSecurityProperties securityProperties;

    @BeforeEach
    void verifyIsolatedH2GuardAndResetTables() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            assertThat(meta.getDatabaseProductName()).as("接口测试必须只连接 H2 内存库").isEqualToIgnoringCase("H2");
            assertThat(meta.getURL()).startsWith("jdbc:h2:mem:").contains(ISOLATED_DB_NAME);
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    // ==================== 1. 16 项错误码字面表与枚举全集相等核对 ====================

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

        assertThat(DOC_ERROR_STATUS_TABLE).hasSize(16);
        assertThat(DOC_ERROR_STATUS_TABLE.keySet()).isEqualTo(allEnumCodes);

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
