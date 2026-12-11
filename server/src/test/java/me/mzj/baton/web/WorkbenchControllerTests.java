package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.security.ApiTokenAuthFilter;
import me.mzj.baton.security.BatonSecurityProperties;
import me.mzj.baton.workbench.BatonWorkbenchProperties;
import me.mzj.baton.workbench.CaseRepositoryException;
import me.mzj.baton.workbench.WorkbenchCaseRepository;
import me.mzj.baton.workbench.WorkbenchDtos.RunNodeResponse;
import me.mzj.baton.workbench.WorkbenchDtos.TreeResponse;
import me.mzj.baton.workbench.WorkbenchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证台 REST 接口与用例文件加载集成测试。
 * 期望用例总数与编号集合均从用例文件动态读取，不写死具体数字。
 */
@SpringBootTest
@AutoConfigureMockMvc
class WorkbenchControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private BatonWorkbenchProperties workbenchProperties;

    @Autowired
    private BatonSecurityProperties securityProperties;

    @Autowired
    private WorkbenchService workbenchService;

    private String originalCasesDir;
    private String originalApiToken;

    @BeforeEach
    void captureOriginalProperties() {
        originalCasesDir = workbenchProperties.getCasesDir();
        originalApiToken = securityProperties.getApiToken();
        workbenchService.clearRunResults();
    }

    @AfterEach
    void restoreOriginalProperties() {
        workbenchProperties.setCasesDir(originalCasesDir);
        securityProperties.setApiToken(originalApiToken);
        workbenchService.clearRunResults();
    }

    private static Set<String> loadExpectedCaseIdsFromRegisteredFiles() throws Exception {
        Set<String> ids = new LinkedHashSet<>();
        for (String group : DefaultCapabilities.registry().registeredCaseGroups()) {
            String resPath = "/lang/" + group + ".json";
            try (InputStream in = WorkbenchControllerTests.class.getResourceAsStream(resPath)) {
                assertThat(in).as("测试资源应存在: " + resPath).isNotNull();
                CaseGroupFile file = CaseFileReader.read(in);
                for (CaseGroupFile.CaseItem item : file.cases()) {
                    ids.add(item.id());
                }
            }
        }
        assertThat(ids).isNotEmpty();
        return ids;
    }

    @Test
    void rootRegressionRunsAllRegisteredCasesWithExactIdParityAndZeroFailures() throws Exception {
        Set<String> expectedIds = loadExpectedCaseIdsFromRegisteredFiles();
        int expectedTotal = expectedIds.size();

        // 1. 初始能力树：尚未运行时 passedCases=0, totalCases=expectedTotal
        String treeBeforeJson = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode treeBefore = objectMapper.readTree(treeBeforeJson);
        assertThat(treeBefore.path("root").path("totalCases").asInt()).isEqualTo(expectedTotal);
        assertThat(treeBefore.path("root").path("executedCases").asInt()).isZero();

        // 2. 从根节点运行全部用例：通过数等于文件动态总数、失败为 0，且运行过的编号集合与用例文件完全一致
        String runRespJson = mockMvc.perform(post("/api/workbench/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\": \"root\"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode runResp = objectMapper.readTree(runRespJson);
        assertThat(runResp.path("totalCases").asInt()).isEqualTo(expectedTotal);
        assertThat(runResp.path("passedCases").asInt()).isEqualTo(expectedTotal);
        assertThat(runResp.path("failedCases").asInt()).isZero();
        assertThat(runResp.path("failures").size()).isZero();

        Set<String> actualRunIds = new LinkedHashSet<>();
        for (JsonNode idNode : runResp.path("caseIds")) {
            actualRunIds.add(idNode.asText());
        }
        assertThat(actualRunIds).isEqualTo(expectedIds);

        // 3. 再次读取能力树与分页列表：内存结果已同步，单页默认 25 条且状态筛选可用
        String treeAfterJson = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode treeAfter = objectMapper.readTree(treeAfterJson);
        assertThat(treeAfter.path("root").path("passedCases").asInt()).isEqualTo(expectedTotal);
        assertThat(treeAfter.path("root").path("failedCases").asInt()).isZero();

        String pageJson = mockMvc.perform(get("/api/workbench/cases")
                        .param("nodeId", "root")
                        .param("status", "PASSED")
                        .param("offset", "0")
                        .param("limit", "25"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode page = objectMapper.readTree(pageJson);
        assertThat(page.path("totalCases").asInt()).isEqualTo(expectedTotal);
        assertThat(page.path("filteredCases").asInt()).isEqualTo(expectedTotal);
        assertThat(page.path("cases").size()).isEqualTo(Math.min(25, expectedTotal));

        // 4. 单个用例运行接口同样正常返回调用链与往返结果
        String firstId = expectedIds.iterator().next();
        String singleJson = mockMvc.perform(post("/api/workbench/cases/" + firstId + "/run"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode single = objectMapper.readTree(singleJson);
        assertThat(single.path("caseResult").path("id").asText()).isEqualTo(firstId);
        assertThat(single.path("caseResult").path("lastRun").path("passed").asBoolean()).isTrue();
        assertThat(single.path("caseResult").path("lastRun").path("trace").path("capability").asText())
                .isNotBlank();
    }

    @Test
    void manualTrialExercisesAllSixLexCapabilitiesAndDistinguishesInvalidInputFromCapabilityError() throws Exception {
        Map<String, String> validInputs = Map.of(
                "lex.identifier", "effect_1",
                "lex.type", "def/goal/effect@3",
                "lex.def_position", "def/goal/effect@3#due",
                "lex.instance_position", "inst/goal[r01]/effects[m01]/title",
                "lex.material_position", "src/d1/10~25",
                "lex.literal", "{\"kind\": \"time_point\", \"text\": \"2026-12-31 18:00\"}"
        );

        for (Map.Entry<String, String> entry : validInputs.entrySet()) {
            String cap = entry.getKey();
            String body = objectMapper.writeValueAsString(Map.of(
                    "capability", cap,
                    "rawInput", entry.getValue()
            ));
            String respText = mockMvc.perform(post("/api/workbench/try")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode resp = objectMapper.readTree(respText);
            assertThat(resp.path("outcome").asText())
                    .as("能力 " + cap + " 手动试验应返回 OK")
                    .isEqualTo("OK");
            assertThat(resp.path("output").has("ok")).isTrue();
            assertThat(resp.path("roundtrip").path("matched").asBoolean()).isTrue();
            assertThat(resp.path("trace").path("capability").asText()).isEqualTo(cap);
        }

        // 业务错误码（语法不合词法规则，但试验输入本身符合能力协议）-> HTTP 200 + CAPABILITY_ERROR
        String capErrText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "lex.literal",
                                "rawInput", "{\"kind\": \"time_point\", \"text\": \"2026-12-31 00:00\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode capErr = objectMapper.readTree(capErrText);
        assertThat(capErr.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
        assertThat(capErr.path("errorCode").asText()).isEqualTo("TIME_POINT_INVALID");
        assertThat(capErr.path("inputError").isNull()).isTrue();

        // 输入本身不合法 A：JSON 解析失败 -> HTTP 200 + INVALID_INPUT
        String badJsonText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "lex.literal",
                                "rawInput", "{broken json"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode badJson = objectMapper.readTree(badJsonText);
        assertThat(badJson.path("outcome").asText()).isEqualTo("INVALID_INPUT");
        assertThat(badJson.path("inputError").asText()).contains("JSON 解析失败");
        assertThat(badJson.path("output").isNull()).isTrue();

        // 输入本身不合法 B：lex.literal 的 kind 写错 -> HTTP 200 + INVALID_INPUT
        String badKindText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "lex.literal",
                                "rawInput", "{\"kind\": \"money\", \"text\": \"100\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode badKind = objectMapper.readTree(badKindText);
        assertThat(badKind.path("outcome").asText()).isEqualTo("INVALID_INPUT");
        assertThat(badKind.path("inputError").asText()).contains("money");
        assertThat(badKind.path("output").isNull()).isTrue();

        // 第 3 层定义模型能力手动试验：model.roundtrip 与 model.catalog_lookup
        String modelRtText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "model.roundtrip",
                                "rawInput", "{\"sample\": \"goal.json\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode modelRt = objectMapper.readTree(modelRtText);
        assertThat(modelRt.path("outcome").asText()).isEqualTo("OK");
        assertThat(modelRt.path("output").path("ok").path("text").asText()).contains("\"baton-types/2\"");

        String lookupText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "model.catalog_lookup",
                                "rawInput", "{\"load\": [\"builtin.json\", \"samples.json\"], \"name\": \"def/sample/basic/person\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode lookupResp = objectMapper.readTree(lookupText);
        assertThat(lookupResp.path("outcome").asText()).isEqualTo("OK");
        assertThat(lookupResp.path("output").path("ok").path("status").asText()).isEqualTo("草稿");

        // 输入本身不合法 C：sample 含 ../ 路径穿越，或 catalog_lookup 的 load 重复装入同名类型 -> INVALID_INPUT
        for (Map.Entry<String, String> badSample : List.of(
                Map.entry("model.roundtrip", "{\"sample\": \"../goal.json\"}"),
                Map.entry("model.catalog_lookup", "{\"load\": [\"../builtin.json\"], \"name\": \"def/core/text\"}"),
                Map.entry("model.catalog_lookup", "{\"load\": [\"builtin.json\", \"builtin.json\"], \"name\": \"def/core/text\"}")
        )) {
            String respJson = mockMvc.perform(post("/api/workbench/try")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "capability", badSample.getKey(),
                                    "rawInput", badSample.getValue()
                            ))))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode respNode = objectMapper.readTree(respJson);
            assertThat(respNode.path("outcome").asText()).isEqualTo("INVALID_INPUT");
            assertThat(respNode.path("output").isNull()).isTrue();
        }

        // 请求缺少 capability -> HTTP 400；请求未注册 capability -> HTTP 404
        mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rawInput\": \"abc\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capability\": \"syntax.not_registered\", \"rawInput\": \"abc\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingDirectoryOrCaseFileFailsExplicitlyAndApiTokenAuthProtectsEndpoints(@TempDir Path emptyDir)
            throws Exception {
        // 1. 目录不存在 -> HTTP 500 明确报错
        workbenchProperties.setCasesDir(emptyDir.resolve("no-such-dir").toString());
        String dirErr = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isInternalServerError())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(objectMapper.readTree(dirErr).path("error").asText())
                .contains("找不到验证台用例目录");

        // 2. 目录存在但缺少已注册的用例组文件 -> HTTP 500 明确报错（不能显示成空列表）
        workbenchProperties.setCasesDir(emptyDir.toString());
        String fileErr = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isInternalServerError())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(objectMapper.readTree(fileErr).path("error").asText())
                .contains("找不到已注册用例组文件");

        // 3. 恢复正确目录，开启 API Token 时未带 X-Baton-Token 返回 401，带正确 Token 返回 200
        workbenchProperties.setCasesDir(originalCasesDir);
        securityProperties.setApiToken("wb-test-secret-token");
        mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/workbench/tree")
                        .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "wb-test-secret-token"))
                .andExpect(status().isOk());
    }

    @Test
    void repositoryReadsFreshFilesPerRequestIgnoresStaleIdsCountsUnregisteredCapsAndRejectsDuplicateIds(
            @TempDir Path tempDir) throws Exception {
        CapabilityRegistry testRegistry = CapabilityRegistry.builder()
                .register(new RegisteredCapability(
                        CapabilityLayer.LEX,
                        "lex.alpha",
                        "测试能力甲",
                        InputFormat.TEXT,
                        "测试说明",
                        List.of("TC-A", "TC-B"),
                        (in, ctx) -> JsonNodeFactory.instance.objectNode()
                                .set("ok", JsonNodeFactory.instance.objectNode().put("v", in.asText())),
                        null
                ))
                .build();
        BatonWorkbenchProperties props = new BatonWorkbenchProperties();
        props.setCasesDir(tempDir.toString());
        WorkbenchCaseRepository repo = new WorkbenchCaseRepository(props, testRegistry);
        WorkbenchService svc = new WorkbenchService(testRegistry, repo, new CaseRunner(testRegistry));

        // 初版文件：TC-A 含 2 条 lex.alpha，TC-B 含 1 条未注册能力 syntax.future
        Files.writeString(tempDir.resolve("TC-A.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-A",
                  "title": "组甲",
                  "spec_version": "9.15",
                  "matrix": [],
                  "cases": [
                    {"id": "TC-A-001", "capability": "lex.alpha", "covers": ["R/1"], "title": "甲一", "input": "x", "expect": {"ok": {"v": "x"}}},
                    {"id": "TC-A-002", "capability": "lex.alpha", "covers": ["R/2"], "title": "甲二", "input": "y", "expect": {"ok": {"v": "y"}}}
                  ]
                }
                """);
        Files.writeString(tempDir.resolve("TC-B.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-B",
                  "title": "组乙",
                  "spec_version": "9.15",
                  "matrix": [],
                  "cases": [
                    {"id": "TC-B-001", "capability": "syntax.future", "covers": ["R/3"], "title": "未注册能力用例", "input": "z", "expect": {"ok": {"v": "z"}}}
                  ]
                }
                """);

        // 1. 未注册能力不能悄悄消失：根节点计 3 条，回归结果 2 通过、1 失败（未实现的能力）
        RunNodeResponse run1 = svc.runNode("root");
        assertThat(run1.totalCases()).isEqualTo(3);
        assertThat(run1.passedCases()).isEqualTo(2);
        assertThat(run1.failedCases()).isEqualTo(1);
        assertThat(run1.failures()).hasSize(1);
        assertThat(run1.failures().get(0).id()).isEqualTo("TC-B-001");
        assertThat(run1.failures().get(0).lastRun().failureReason()).isEqualTo("未实现的能力: syntax.future");

        // 2. 直接改写磁盘文件（删掉 TC-A-002、去掉未注册的 TC-B-001 换成合法用例）：不跨请求缓存立即生效，且内存中遗留的 TC-A-002 不再计入
        Files.writeString(tempDir.resolve("TC-A.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-A",
                  "title": "组甲",
                  "spec_version": "9.15",
                  "matrix": [],
                  "cases": [
                    {"id": "TC-A-001", "capability": "lex.alpha", "covers": ["R/1"], "title": "甲一", "input": "x", "expect": {"ok": {"v": "x"}}}
                  ]
                }
                """);
        Files.writeString(tempDir.resolve("TC-B.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-B",
                  "title": "组乙",
                  "spec_version": "9.15",
                  "matrix": [],
                  "cases": [
                    {"id": "TC-B-002", "capability": "lex.alpha", "covers": ["R/3"], "title": "乙二", "input": "z", "expect": {"ok": {"v": "z"}}}
                  ]
                }
                """);

        TreeResponse treeAfterEdit = svc.getTree();
        assertThat(treeAfterEdit.root().totalCases()).isEqualTo(2);
        // 内存中只有仍在文件中的 TC-A-001 算已执行且通过（1 条），被删的 TC-A-002 与 TC-B-001 均不计入
        assertThat(treeAfterEdit.root().executedCases()).isEqualTo(1);
        assertThat(treeAfterEdit.root().passedCases()).isEqualTo(1);
        assertThat(treeAfterEdit.root().failedCases()).isZero();

        // 3. 不同用例组之间编号重复 -> 按用例文件错误明确抛出 CaseRepositoryException
        Files.writeString(tempDir.resolve("TC-B.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-B",
                  "title": "组乙",
                  "spec_version": "9.15",
                  "matrix": [],
                  "cases": [
                    {"id": "TC-A-001", "capability": "lex.alpha", "covers": ["R/3"], "title": "跨组重号", "input": "z", "expect": {"ok": {"v": "z"}}}
                  ]
                }
                """);
        assertThatThrownBy(svc::getTree)
                .isInstanceOf(CaseRepositoryException.class)
                .hasMessageContaining("TC-A-001");
    }

    @Test
    void manualTrialExercisesAllFiveSyntaxCapabilitiesWithNestedCallTracesAndInvalidInputs() throws Exception {
        Map<String, String> validTrials = Map.of(
                "syntax.expression", "{status} 属于 {\"进行中\", \"已完成\"} 且 {$limit} 不低于 1",
                "syntax.arg_value", "\"立项\" 后 30 天",
                "syntax.expand_shorthand", "{\"field\": \"due\", \"text\": \"不高于 2026-12-31\"}",
                "syntax.template", "{owner}负责[，限期{due} | ，不限期]。",
                "syntax.template_display",
                "{\"sentence\": \"{owner}负责[，限期{due} | ，不限期]。\", \"names\": {\"owner\": \"负责人\", \"due\": \"到期日\"}}"
        );

        Set<String> roundtripCaps = Set.of("syntax.expression", "syntax.arg_value", "syntax.template");

        for (Map.Entry<String, String> entry : validTrials.entrySet()) {
            String cap = entry.getKey();
            String body = objectMapper.writeValueAsString(Map.of(
                    "capability", cap,
                    "rawInput", entry.getValue()
            ));
            String respText = mockMvc.perform(post("/api/workbench/try")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode resp = objectMapper.readTree(respText);
            assertThat(resp.path("outcome").asText())
                    .as("句法能力 " + cap + " 手动试验应返回 OK")
                    .isEqualTo("OK");
            assertThat(resp.path("output").has("ok")).isTrue();
            assertThat(resp.path("trace").path("capability").asText()).isEqualTo(cap);
            assertThat(resp.path("trace").path("children").size())
                    .as("句法能力 " + cap + " 应记录下层调用链子结点")
                    .isPositive();
            if (roundtripCaps.contains(cap)) {
                assertThat(resp.path("roundtrip").path("matched").asBoolean()).isTrue();
                assertThat(resp.path("roundtrip").path("regeneratedText").asText()).isEqualTo(entry.getValue());
            } else {
                assertThat(resp.path("roundtrip").isNull()).isTrue();
            }
        }

        // 五个句法能力的业务错误码核验
        Map<String, String[]> domainErrorTrials = Map.of(
                "syntax.expression", new String[]{"{a}  等于 1", "EXPRESSION_INVALID"},
                "syntax.arg_value", new String[]{"10 ", "ARG_VALUE_INVALID"},
                "syntax.expand_shorthand", new String[]{"{\"field\": \"$due\", \"text\": \"等于 1\"}", "SHORTHAND_INVALID"},
                "syntax.template", new String[]{"[{a}  | 无]", "TEMPLATE_INVALID"},
                "syntax.template_display", new String[]{"{\"sentence\": \"{a}{b}\", \"names\": {\"a\": \"甲\"}}", "SLOT_UNKNOWN"}
        );
        for (Map.Entry<String, String[]> entry : domainErrorTrials.entrySet()) {
            String cap = entry.getKey();
            String respText = mockMvc.perform(post("/api/workbench/try")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "capability", cap,
                                    "rawInput", entry.getValue()[0]
                            ))))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode resp = objectMapper.readTree(respText);
            assertThat(resp.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
            assertThat(resp.path("errorCode").asText()).isEqualTo(entry.getValue()[1]);
        }

        // JSON 协议输入本身不合法 -> HTTP 200 + INVALID_INPUT
        String badShorthandJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "syntax.expand_shorthand",
                                "rawInput", "{\"field\": \"due\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(objectMapper.readTree(badShorthandJson).path("outcome").asText()).isEqualTo("INVALID_INPUT");

        String badDisplayJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "syntax.template_display",
                                "rawInput", "{\"sentence\": \"{a}\", \"names\": {\"a\": 123}}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(objectMapper.readTree(badDisplayJson).path("outcome").asText()).isEqualTo("INVALID_INPUT");
    }
}
