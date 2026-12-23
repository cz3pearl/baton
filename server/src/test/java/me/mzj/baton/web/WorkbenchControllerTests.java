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
import java.util.ArrayList;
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

    @Test
    void manualTrialDiagnosticsHookReturnsInputTreeAndExactTargetPathsWithoutAlteringCapabilityOutput() throws Exception {
        String rawInput = """
                {
                  "package": {
                    "format": "baton-types/2",
                    "language_version": "9.15",
                    "package": "设计",
                    "design": { "name": "定位路径核验" },
                    "types": [
                      {
                        "identifier": "def/diag_test/target",
                        "name": "目标",
                        "sentence": "{x}，{sub}",
                        "fields": [
                          {
                            "identifier": "x",
                            "name": "同名字段",
                            "quantity": "必填",
                            "type": "def/core/text",
                            "description": "说明",
                            "field_checks": [
                              { "scope": "本身", "form": "表达式", "content": "{x} 等于 1" }
                            ]
                          },
                          {
                            "identifier": "x",
                            "name": "同名字段",
                            "quantity": "必填",
                            "type": "def/core/text",
                            "description": "说明"
                          },
                          {
                            "identifier": "sub",
                            "name": "子项",
                            "quantity": "必填",
                            "type": "def/diag_test/child"
                          }
                        ]
                      },
                      {
                        "identifier": "def/diag_test/child",
                        "name": "子类型",
                        "params": [
                          { "identifier": "req", "name": "必传", "quantity": "必填", "type": "def/core/text" }
                        ],
                        "sentence": "{v}",
                        "fields": [
                          {
                            "identifier": "v",
                            "name": "值",
                            "quantity": "必填",
                            "type": "def/core/text",
                            "description": "说明",
                            "field_checks": [
                              { "scope": "本身", "form": "表达式", "content": "{v} 等于 {$req}" }
                            ]
                          }
                        ]
                      }
                    ]
                  }
                }
                """;

        String respText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "check.design",
                                "rawInput", rawInput
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode resp = objectMapper.readTree(respText);
        assertThat(resp.path("outcome").asText()).isEqualTo("OK");

        // 1. 能力原始输出严格保持只有 {"rule", "at"}，不夹带 targetPath
        JsonNode outErrors = resp.path("output").path("ok").path("errors");
        assertThat(outErrors.isArray()).isTrue();
        assertThat(outErrors.size()).isEqualTo(4);
        for (JsonNode errNode : outErrors) {
            assertThat(errNode.size()).isEqualTo(2);
            assertThat(errNode.has("rule")).isTrue();
            assertThat(errNode.has("at")).isTrue();
            assertThat(errNode.has("targetPath")).isFalse();
        }

        // 2. 通用诊断钩子返回 inputTree 与每条报错在输入树中的精确下标路径
        JsonNode diag = resp.path("diagnostics");
        assertThat(diag.isObject()).isTrue();
        assertThat(diag.path("inputTree").path("package").path("design").path("name").asText())
                .isEqualTo("定位路径核验");

        JsonNode diagErrors = diag.path("errors");
        assertThat(diagErrors.size()).isEqualTo(4);
        assertThat(diagErrors.get(0).path("rule").asText()).isEqualTo("S12");
        assertThat(diagErrors.get(0).path("at").asText()).isEqualTo("def/diag_test/target#x/字段校验1");
        assertThat(diagErrors.get(0).path("targetPath").asText())
                .isEqualTo("package.types.0.fields.0.field_checks.0");

        // 两条 S20 报在同一定义位置 def/diag_test/target#x，且均准确指向第二个字段 package.types.0.fields.1
        assertThat(diagErrors.get(1).path("rule").asText()).isEqualTo("S20");
        assertThat(diagErrors.get(1).path("at").asText()).isEqualTo("def/diag_test/target#x");
        assertThat(diagErrors.get(1).path("targetPath").asText()).isEqualTo("package.types.0.fields.1");

        assertThat(diagErrors.get(2).path("rule").asText()).isEqualTo("S20");
        assertThat(diagErrors.get(2).path("at").asText()).isEqualTo("def/diag_test/target#x");
        assertThat(diagErrors.get(2).path("targetPath").asText()).isEqualTo("package.types.0.fields.1");

        // 缺少必传参数的 S7 没有对应的 arguments 子项，准确指向该字段本身 package.types.0.fields.2
        assertThat(diagErrors.get(3).path("rule").asText()).isEqualTo("S7");
        assertThat(diagErrors.get(3).path("at").asText()).isEqualTo("def/diag_test/target#sub/传参$req");
        assertThat(diagErrors.get(3).path("targetPath").asText()).isEqualTo("package.types.0.fields.2");

        // 3. sample 模式同样能展开出输入包 JSON 树（例如 samples.json 0 条报错）
        String sampleRespText = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "check.design",
                                "rawInput", "{\"sample\": \"samples.json\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode sampleResp = objectMapper.readTree(sampleRespText);
        assertThat(sampleResp.path("outcome").asText()).isEqualTo("OK");
        assertThat(sampleResp.path("diagnostics").path("errors").size()).isZero();
        assertThat(sampleResp.path("diagnostics").path("inputTree").path("format").asText())
                .isEqualTo("baton-types/2");
    }

    @Test
    void manualTrialExercisesTypeLibraryCapabilitiesAndValidatesLookupPreStateBoundaries() throws Exception {
        // 1. db.roundtrip 正常往返 -> OK
        String rtOkJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "db.roundtrip",
                                "rawInput", "{\"sample\": \"goal.json\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode rtOk = objectMapper.readTree(rtOkJson);
        assertThat(rtOk.path("outcome").asText()).isEqualTo("OK");
        assertThat(rtOk.path("output").path("ok").path("text").asText()).contains("\"baton-types/2\"");

        // 2. db.roundtrip 业务错误码（未知顶层键 -> FORMAT_KEY_UNKNOWN；sample 路径越界 -> INVALID_INPUT）
        String rtKeyErrJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "db.roundtrip",
                                "rawInput", "{\"sample\": \"goal.json\", \"extra\": 1}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode rtKeyErr = objectMapper.readTree(rtKeyErrJson);
        assertThat(rtKeyErr.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
        assertThat(rtKeyErr.path("errorCode").asText()).isEqualTo("FORMAT_KEY_UNKNOWN");

        String rtBadSampleJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "db.roundtrip",
                                "rawInput", "{\"sample\": \"../goal.json\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(objectMapper.readTree(rtBadSampleJson).path("outcome").asText()).isEqualTo("INVALID_INPUT");

        // 3. db.lookup 正常查找内置类型与业务错误码 TYPE_INVALID
        String lookupOkJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "db.lookup",
                                "rawInput", "{\"name\": \"def/core/number\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode lookupOk = objectMapper.readTree(lookupOkJson);
        assertThat(lookupOk.path("outcome").asText()).isEqualTo("OK");
        assertThat(lookupOk.path("output").path("ok").path("name").asText()).isEqualTo("数值");

        String lookupErrJson = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", "db.lookup",
                                "rawInput", "{\"name\": \"def/core/number@1\"}"
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode lookupErr = objectMapper.readTree(lookupErrJson);
        assertThat(lookupErr.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
        assertThat(lookupErr.path("errorCode").asText()).isEqualTo("TYPE_INVALID");

        // 4. db.lookup 输入本身不合法（参数类型错误、预置 designs 两个设计重名违反 uk_type_design_name、两个设计包含同一类型草稿违反 uk_type_version_unversioned、预置引用不存在）
        String dupDesignInput = """
                {
                  "name": "def/core/text",
                  "designs": [
                    {
                      "format": "baton-types/2", "language_version": "9.15", "package": "设计",
                      "design": { "name": "重名设计" },
                      "types": [
                        { "identifier": "def/l/a", "name": "甲", "sentence": "{x}。", "fields": [
                          { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                        ]}
                      ]
                    },
                    {
                      "format": "baton-types/2", "language_version": "9.15", "package": "设计",
                      "design": { "name": "重名设计" },
                      "types": [
                        { "identifier": "def/l/b", "name": "乙", "sentence": "{x}。", "fields": [
                          { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                        ]}
                      ]
                    }
                  ]
                }
                """;
        String dupDraftInput = """
                {
                  "name": "def/core/text",
                  "designs": [
                    {
                      "format": "baton-types/2", "language_version": "9.15", "package": "设计",
                      "design": { "name": "设计一" },
                      "types": [
                        { "identifier": "def/l/same", "name": "甲", "sentence": "{x}。", "fields": [
                          { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                        ]}
                      ]
                    },
                    {
                      "format": "baton-types/2", "language_version": "9.15", "package": "设计",
                      "design": { "name": "设计二" },
                      "types": [
                        { "identifier": "def/l/same", "name": "乙", "sentence": "{x}。", "fields": [
                          { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                        ]}
                      ]
                    }
                  ]
                }
                """;

        String overlongLookupInput = """
                {
                  "name": "def/core/text",
                  "designs": [
                    {
                      "format": "baton-types/2", "language_version": "9.15", "package": "设计",
                      "design": { "name": "%s" },
                      "types": [
                        { "identifier": "def/l/over", "name": "超长设计里的草稿", "sentence": "{x}。", "fields": [
                          { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                        ]}
                      ]
                    }
                  ]
                }
                """.formatted("设".repeat(129));

        for (String badLookupRaw : List.of(
                "{\"name\": \"def/core/text\", \"design\": 123}",
                "{\"name\": \"def/core/text\", \"designs\": \"not_array\"}",
                "{\"name\": \"def/core/text\", \"finalized\": {}}",
                dupDesignInput,
                dupDraftInput,
                overlongLookupInput
        )) {
            String respText = mockMvc.perform(post("/api/workbench/try")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "capability", "db.lookup",
                                    "rawInput", badLookupRaw
                            ))))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode resp = objectMapper.readTree(respText);
            assertThat(resp.path("outcome").asText())
                    .as("db.lookup 非法协议或非法预置状态应归为 INVALID_INPUT")
                    .isEqualTo("INVALID_INPUT");
        }
    }

    @Test
    void manualTrialExercisesDesignAndDraftOperationsInIsolatedSandbox() throws Exception {
        // 1. 新建设计成功：结果里是设计的名称、说明、状态
        JsonNode created = tryCapability("library.create_design", "{\"name\": \"试验设计\", \"description\": \"说明\"}");
        assertThat(created.path("outcome").asText()).isEqualTo("OK");
        assertThat(created.path("output").path("ok").path("design").path("status").asText()).isEqualTo("进行中");

        // 2. 带 state 预置：重名新建 -> 能力错误码 DESIGN_NAME_EXISTS（前置 state 由沙盒库预置，不碰正式库）
        JsonNode exists = tryCapability("library.create_design",
                "{\"state\": {\"designs\": [{\"name\": \"已有设计\"}]}, \"name\": \"已有设计\"}");
        assertThat(exists.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
        assertThat(exists.path("errorCode").asText()).isEqualTo("DESIGN_NAME_EXISTS");

        // 3. 放弃设计：返回被删草稿列表
        JsonNode abandoned = tryCapability("library.abandon_design",
                "{\"state\": {\"designs\": [{\"name\": \"待弃\"}]}, \"design\": \"待弃\"}");
        assertThat(abandoned.path("outcome").asText()).isEqualTo("OK");
        assertThat(abandoned.path("output").path("ok").path("status").asText()).isEqualTo("已放弃");

        // 4. 输入本身不合法：state 不合规、abandon_design 多余键，都不是能力错误码
        JsonNode badState = tryCapability("library.create_design",
                "{\"state\": {\"designs\": [{\"name\": \"甲\"}, {\"name\": \"甲\"}]}, \"name\": \"新\"}");
        assertThat(badState.path("outcome").asText()).isEqualTo("INVALID_INPUT");
        JsonNode extraKey = tryCapability("library.abandon_design", "{\"design\": \"x\", \"extra\": 1}");
        assertThat(extraKey.path("outcome").asText()).isEqualTo("INVALID_INPUT");
    }

    @Test
    void manualTrialExercisesLinkExecutionCapabilitiesAndDistinguishesCapabilityErrorFromInvalidState()
            throws Exception {
        String baseFinalized = """
                [{
                  "identifier": "def/a/item",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "条目",
                  "sentence": "{title}",
                  "fields": [
                    { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                  ]
                }]
                """;

        // 1. 4 个第 5 层能力正常调用 -> OK
        JsonNode allocOk = tryCapability("link.allocate_id", "{\"count\": 2}");
        assertThat(allocOk.path("outcome").asText()).isEqualTo("OK");
        assertThat(allocOk.path("output").path("ok").path("ids"))
                .extracting(JsonNode::asText)
                .containsExactly("r01", "r02");

        JsonNode createOk = tryCapability("link.create_execution",
                "{\"state\": {\"finalized\": " + baseFinalized + "}, \"stage\": \"extract\", \"entry_type\": \"def/a/item@1\"}");
        assertThat(createOk.path("outcome").asText()).isEqualTo("OK");
        assertThat(createOk.path("output").path("ok").path("execution").path("execution_id").asText()).isEqualTo("r01");
        assertThat(createOk.path("output").path("ok").path("execution").path("root_instance_id").asText()).isEqualTo("r01");
        assertThat(createOk.path("output").path("ok").path("execution").path("status").asText()).isEqualTo("已创建");

        JsonNode getOk = tryCapability("link.get_execution", """
                {
                  "state": {
                    "finalized": %s,
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "执行中" }
                    ]
                  },
                  "execution_id": "r01"
                }
                """.formatted(baseFinalized));
        assertThat(getOk.path("outcome").asText()).isEqualTo("OK");
        assertThat(getOk.path("output").path("ok").path("execution").path("status").asText()).isEqualTo("执行中");

        JsonNode voidOk = tryCapability("link.void_execution", """
                {
                  "state": {
                    "finalized": %s,
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪" },
                      { "execution_id": "r02", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                    ]
                  },
                  "execution_id": "r01",
                  "superseded_by": "r02"
                }
                """.formatted(baseFinalized));
        assertThat(voidOk.path("outcome").asText()).isEqualTo("OK");
        assertThat(voidOk.path("output").path("ok").path("execution").path("status").asText()).isEqualTo("已结束");
        assertThat(voidOk.path("output").path("ok").path("execution").path("outcome").asText()).isEqualTo("已作废");
        assertThat(voidOk.path("output").path("ok").path("execution").path("superseded_by").asText()).isEqualTo("r02");

        // 2. 顶层非对象输入（如 ["r01"]）属于第 0 层业务错误码 -> CAPABILITY_ERROR: FORMAT_STRUCTURE_INVALID（不归为 INVALID_INPUT）
        JsonNode topLevelArrayErr = tryCapability("link.allocate_id", "[\"r01\"]");
        assertThat(topLevelArrayErr.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
        assertThat(topLevelArrayErr.path("errorCode").asText()).isEqualTo("FORMAT_STRUCTURE_INVALID");
        assertThat(topLevelArrayErr.path("inputError").isNull()).isTrue();

        JsonNode verMissingErr = tryCapability("link.create_execution",
                "{\"stage\": \"s1\", \"entry_type\": \"def/a/missing@1\"}");
        assertThat(verMissingErr.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
        assertThat(verMissingErr.path("errorCode").asText()).isEqualTo("VERSION_NOT_FOUND");

        // 3. 非法 JSON / "state": null / 携带 corrupted_finalized / 携带 executions[*].plan / state.finalized 违反 S 规则 -> INVALID_INPUT
        for (Map.Entry<String, String> badInput : List.of(
                Map.entry("link.allocate_id", "{broken json"),
                Map.entry("link.allocate_id", "{\"state\": null, \"count\": 1}"),
                Map.entry("link.create_execution", "{\"state\": {\"corrupted_finalized\": []}, \"stage\": \"s1\", \"entry_type\": \"def/a/item@1\"}"),
                Map.entry("link.get_execution", """
                        {
                          "state": {
                            "finalized": %s,
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪", "plan": { "format": "baton-plan/1" } }
                            ]
                          },
                          "execution_id": "r01"
                        }
                        """.formatted(baseFinalized)),
                Map.entry("link.create_execution", """
                        {
                          "state": {
                            "finalized": [{
                              "identifier": "def/a/bad_s1",
                              "version": 1,
                              "name": "缺槽位违规条目",
                              "sentence": "不含槽位的定义句。",
                              "fields": [
                                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                              ]
                            }]
                          },
                          "stage": "s1",
                          "entry_type": "def/a/bad_s1@1"
                        }
                        """)
        )) {
            JsonNode resp = tryCapability(badInput.getKey(), badInput.getValue());
            assertThat(resp.path("outcome").asText())
                    .as("非法输入或非法前置 state 应返回 INVALID_INPUT: " + badInput.getKey())
                    .isEqualTo("INVALID_INPUT");
            assertThat(resp.path("output").isNull()).isTrue();
        }
    }

    @Test
    void manualTrialExercisesLinkCheckWithExactJsonKeyOrderAndSeparatesErrorsFromInvalidState()
            throws Exception {
        String baseFinalized = """
                [{
                  "identifier": "def/a/item",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "deprecated": true,
                  "name": "条目",
                  "sentence": "{title}",
                  "fields": [
                    { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                  ]
                }]
                """;

        // 1. 正例 1（linked: true）：显式断言顶层 ok 与 dependencies[0] 的精确 JSON 字段顺序
        JsonNode passResp = tryCapability(
                "link.check",
                "{\"state\": {\"finalized\": " + baseFinalized + "}, \"entry_type\": \"def/a/item@1\"}"
        );
        assertThat(passResp.path("outcome").asText()).isEqualTo("OK");
        JsonNode passOk = passResp.path("output").path("ok");
        assertThat(fieldOrderOf(passOk)).containsExactly("linked", "entry_type", "dependencies");
        assertThat(passOk.path("linked").asBoolean()).isTrue();
        assertThat(passOk.path("entry_type").asText()).isEqualTo("def/a/item@1");
        assertThat(passOk.path("dependencies")).hasSize(1);
        JsonNode dep0 = passOk.path("dependencies").get(0);
        assertThat(fieldOrderOf(dep0)).containsExactly("type", "identifier", "version", "name", "deprecated");
        assertThat(dep0.path("deprecated").asBoolean()).isTrue();

        // 2. 正例 2（含 state.corrupted_finalized 的 linked: false）：显式断言顶层 ok 与 L1 问题对象的精确 JSON 字段顺序
        JsonNode failResp = tryCapability("link.check", """
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/a/root",
                        "version": 1,
                        "name": "根",
                        "sentence": "{child}",
                        "fields": [
                          { "identifier": "child", "name": "子", "quantity": "必填", "type": "def/a/corrupt_mid@1" }
                        ]
                      }
                    ],
                    "corrupted_finalized": [
                      {
                        "identifier": "def/a/corrupt_mid",
                        "version": 1,
                        "name": "损坏中层",
                        "sentence": "{unfin}",
                        "fields": [
                          { "identifier": "unfin", "name": "未定稿项", "quantity": "必填", "type": "def/a/unfin_leaf", "description": "未定稿" }
                        ]
                      }
                    ]
                  },
                  "entry_type": "def/a/root@1"
                }
                """);
        assertThat(failResp.path("outcome").asText()).isEqualTo("OK");
        JsonNode failOk = failResp.path("output").path("ok");
        assertThat(fieldOrderOf(failOk)).containsExactly("linked", "outcome", "problems");
        assertThat(failOk.path("linked").asBoolean()).isFalse();
        assertThat(failOk.path("outcome").asText()).isEqualTo("执行未开始");
        assertThat(failOk.path("problems")).hasSize(1);
        JsonNode prob0 = failOk.path("problems").get(0);
        assertThat(fieldOrderOf(prob0)).containsExactly("rule", "kind", "at", "target", "hand_to", "outcome");
        assertThat(prob0.path("at").asText()).isEqualTo("def/a/corrupt_mid@1#unfin");
        assertThat(prob0.path("target").asText()).isEqualTo("def/a/unfin_leaf");

        // 3. 业务错误码（CAPABILITY_ERROR）：顶层非对象、内置类型、不带版本静态类型名
        for (Map.Entry<String, String> errCase : List.of(
                Map.entry("\"def/a/item@1\"", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"entry_type\": \"def/core/text\"}", "TYPE_BUILTIN"),
                Map.entry("{\"entry_type\": \"def/a/item\"}", "NOT_FINALIZED")
        )) {
            JsonNode errResp = tryCapability("link.check", errCase.getKey());
            assertThat(errResp.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
            assertThat(errResp.path("errorCode").asText()).isEqualTo(errCase.getValue());
            assertThat(errResp.path("inputError").isNull()).isTrue();
        }

        // 4. 非法前置状态（INVALID_INPUT）：无 L1 损坏混入 corrupted_finalized、损坏条目违反 S1、携带 executions[*].plan
        for (String badRawInput : List.of(
                """
                {
                  "state": {
                    "corrupted_finalized": %s
                  },
                  "entry_type": "def/a/item@1"
                }
                """.formatted(baseFinalized),
                """
                {
                  "state": {
                    "corrupted_finalized": [{
                      "identifier": "def/a/bad_corrupt_s1",
                      "version": 1,
                      "name": "缺槽位损坏条目",
                      "sentence": "不含槽位。",
                      "fields": [
                        { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/a/unfin", "description": "描述" }
                      ]
                    }]
                  },
                  "entry_type": "def/a/bad_corrupt_s1@1"
                }
                """,
                """
                {
                  "state": {
                    "finalized": %s,
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪", "plan": { "format": "baton-plan/1" } }
                    ]
                  },
                  "entry_type": "def/a/item@1"
                }
                """.formatted(baseFinalized)
        )) {
            JsonNode badResp = tryCapability("link.check", badRawInput);
            assertThat(badResp.path("outcome").asText()).isEqualTo("INVALID_INPUT");
            assertThat(badResp.path("output").isNull()).isTrue();
        }
    }

    @Test
    void manualTrialExercisesLinkPlanCapabilitiesWithExactKeyOrderAndSeparatesErrorsFromInvalidState()
            throws Exception {
        String baseFinalized = """
                [{
                  "identifier": "def/a/item",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "条目",
                  "sentence": "{title}",
                  "fields": [
                    { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                  ]
                }]
                """;

        // 1. link.prepare_execution 通过态：断言顶层 ok、ok.execution（不含 plan）与 ok.plan 各层精确键序
        JsonNode prepPass = tryCapability(
                "link.prepare_execution",
                "{\"state\": {\"finalized\": " + baseFinalized + "}, \"stage\": \"extract\", \"entry_type\": \"def/a/item@1\"}"
        );
        assertThat(prepPass.path("outcome").asText()).isEqualTo("OK");
        JsonNode prepOk = prepPass.path("output").path("ok");
        assertThat(fieldOrderOf(prepOk)).containsExactly("linked", "execution", "plan");
        assertThat(prepOk.path("linked").asBoolean()).isTrue();
        JsonNode prepEx = prepOk.path("execution");
        assertThat(fieldOrderOf(prepEx))
                .containsExactly("execution_id", "root_instance_id", "stage", "entry_type", "status");
        assertThat(prepEx.path("status").asText()).isEqualTo("已就绪");
        JsonNode generatedPlan = prepOk.path("plan");
        assertThat(fieldOrderOf(generatedPlan))
                .containsExactly("format", "entry_type", "static_types", "dynamic_slots", "type_plans");
        assertThat(generatedPlan.path("format").asText()).isEqualTo("baton-plan/1");
        String validPlanJson = objectMapper.writeValueAsString(generatedPlan);

        // 2. link.prepare_execution 不通过态（含 state.corrupted_finalized）：断言顶层 ok 键序
        JsonNode prepFail = tryCapability("link.prepare_execution", """
                {
                  "state": {
                    "corrupted_finalized": [{
                      "identifier": "def/a/corrupt_root",
                      "version": 1,
                      "name": "损坏入口",
                      "sentence": "{u}",
                      "fields": [
                        { "identifier": "u", "name": "未定稿项", "quantity": "必填", "type": "def/a/unfin", "description": "未定稿" }
                      ]
                    }]
                  },
                  "stage": "extract",
                  "entry_type": "def/a/corrupt_root@1"
                }
                """);
        assertThat(prepFail.path("outcome").asText()).isEqualTo("OK");
        JsonNode prepFailOk = prepFail.path("output").path("ok");
        assertThat(fieldOrderOf(prepFailOk)).containsExactly("linked", "outcome", "problems");
        assertThat(prepFailOk.path("linked").asBoolean()).isFalse();
        assertThat(prepFailOk.path("outcome").asText()).isEqualTo("执行未开始");

        // 3. link.get_plan 正常读取已保存快照：断言顶层 ok 固定键序 ["execution", "plan"]
        JsonNode getPlanResp = tryCapability("link.get_plan", """
                {
                  "state": {
                    "finalized": %s,
                    "executions": [
                      {
                        "execution_id": "r01",
                        "stage": "extract",
                        "entry_type": "def/a/item@1",
                        "status": "已就绪",
                        "plan": %s
                      }
                    ]
                  },
                  "execution_id": "r01"
                }
                """.formatted(baseFinalized, validPlanJson));
        assertThat(getPlanResp.path("outcome").asText()).isEqualTo("OK");
        JsonNode getPlanOk = getPlanResp.path("output").path("ok");
        assertThat(fieldOrderOf(getPlanOk)).containsExactly("execution", "plan");
        assertThat(getPlanOk.path("execution").has("plan")).isFalse();
        assertThat(getPlanOk.path("plan")).isEqualTo(generatedPlan);

        // 4. 业务错误码（CAPABILITY_ERROR）：顶层非对象、stage 词法非法、entry_type 未定稿、已创建态执行无计划 PLAN_NOT_FOUND
        for (Map.Entry<String[], String> errCase : List.of(
                Map.entry(new String[]{"link.prepare_execution", "[\"r01\"]"}, "FORMAT_STRUCTURE_INVALID"),
                Map.entry(new String[]{"link.prepare_execution", "{\"stage\": \"1bad\", \"entry_type\": \"def/a/item@1\"}"}, "IDENTIFIER_INVALID"),
                Map.entry(new String[]{"link.prepare_execution", "{\"stage\": \"s1\", \"entry_type\": \"def/a/item\"}"}, "NOT_FINALIZED"),
                Map.entry(new String[]{"link.get_plan", """
                        {
                          "state": {
                            "finalized": %s,
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                            ]
                          },
                          "execution_id": "r01"
                        }
                        """.formatted(baseFinalized)}, "PLAN_NOT_FOUND")
        )) {
            JsonNode errResp = tryCapability(errCase.getKey()[0], errCase.getKey()[1]);
            assertThat(errResp.path("outcome").asText()).isEqualTo("CAPABILITY_ERROR");
            assertThat(errResp.path("errorCode").asText()).isEqualTo(errCase.getValue());
            assertThat(errResp.path("inputError").isNull()).isTrue();
        }

        // 5. 非法前置 state（INVALID_INPUT）："已创建" 带 plan、"已就绪" 缺 plan、plan 键序错乱、link.get_plan 带 corrupted_finalized
        String scrambledTopPlanJson = validPlanJson.replaceFirst(
                "\\{\"format\":\"baton-plan/1\",\"entry_type\":\"def/a/item@1\"",
                "{\"entry_type\":\"def/a/item@1\",\"format\":\"baton-plan/1\""
        );
        assertThat(scrambledTopPlanJson).isNotEqualTo(validPlanJson);

        for (Map.Entry<String, String> badInput : List.of(
                Map.entry("link.get_plan", """
                        {
                          "state": {
                            "finalized": %s,
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": %s }
                            ]
                          },
                          "execution_id": "r01"
                        }
                        """.formatted(baseFinalized, validPlanJson)),
                Map.entry("link.get_plan", """
                        {
                          "state": {
                            "finalized": %s,
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪" }
                            ]
                          },
                          "execution_id": "r01"
                        }
                        """.formatted(baseFinalized)),
                Map.entry("link.get_plan", """
                        {
                          "state": {
                            "finalized": %s,
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪", "plan": %s }
                            ]
                          },
                          "execution_id": "r01"
                        }
                        """.formatted(baseFinalized, scrambledTopPlanJson)),
                Map.entry("link.get_plan", """
                        {
                          "state": {
                            "corrupted_finalized": []
                          },
                          "execution_id": "r01"
                        }
                        """)
        )) {
            JsonNode badResp = tryCapability(badInput.getKey(), badInput.getValue());
            assertThat(badResp.path("outcome").asText()).isEqualTo("INVALID_INPUT");
            assertThat(badResp.path("output").isNull()).isTrue();
        }
    }

    @Test
    void groupNodeRunExecutesRegisteredCaseGroupAndUpdatesTreeCounts() throws Exception {
        CaseGroupFile tcLinkFile;
        try (InputStream in = WorkbenchControllerTests.class.getResourceAsStream("/lang/TC-LINK.json")) {
            assertThat(in).as("测试资源应存在: /lang/TC-LINK.json").isNotNull();
            tcLinkFile = CaseFileReader.read(in);
        }
        List<String> expectedTcLinkIds = tcLinkFile.cases().stream()
                .map(CaseGroupFile.CaseItem::id)
                .toList();
        assertThat(tcLinkFile.title()).isEqualTo("链接解析与校验");
        assertThat(expectedTcLinkIds).hasSize(38);

        // 1. 初始校验根节点与第 5 层（layer:link）均未执行
        String treeBeforeJson = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode treeBefore = objectMapper.readTree(treeBeforeJson);
        assertThat(treeBefore.path("root").path("executedCases").asInt()).isZero();
        JsonNode linkLayerBefore = findLayerNode(treeBefore.path("root"), "layer:link");
        assertThat(linkLayerBefore.path("totalCases").asInt()).isEqualTo(158);
        assertThat(linkLayerBefore.path("executedCases").asInt()).isZero();

        // 2. 运行带首尾空白的 group:TC-LINK
        String runRespJson = mockMvc.perform(post("/api/workbench/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\": \" group:TC-LINK \"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode runResp = objectMapper.readTree(runRespJson);
        assertThat(runResp.path("nodeId").asText()).isEqualTo("group:TC-LINK");
        assertThat(runResp.path("title").asText()).isEqualTo("链接解析与校验 (TC-LINK)");
        assertThat(runResp.path("totalCases").asInt()).isEqualTo(38);
        assertThat(runResp.path("passedCases").asInt()).isEqualTo(38);
        assertThat(runResp.path("failedCases").asInt()).isZero();
        assertThat(runResp.path("failures")).isEmpty();
        assertThat(runResp.path("caseIds"))
                .extracting(JsonNode::asText)
                .containsExactlyElementsOf(expectedTcLinkIds);

        // 3. 验证返回体 tree 与随后 GET /api/workbench/tree 的局部同步
        String treeAfterJson = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode treeAfter = objectMapper.readTree(treeAfterJson);

        for (JsonNode rootNode : List.of(runResp.path("tree"), treeAfter.path("root"))) {
            assertThat(rootNode.path("executedCases").asInt()).isEqualTo(38);
            assertThat(rootNode.path("passedCases").asInt()).isEqualTo(38);
            assertThat(rootNode.path("failedCases").asInt()).isZero();

            JsonNode linkLayer = findLayerNode(rootNode, "layer:link");
            assertThat(linkLayer.path("totalCases").asInt()).isEqualTo(158);
            assertThat(linkLayer.path("executedCases").asInt()).isEqualTo(38);
            assertThat(linkLayer.path("passedCases").asInt()).isEqualTo(38);
            assertThat(linkLayer.path("failedCases").asInt()).isZero();

            JsonNode linkCheckCap = findCapabilityNode(linkLayer, "cap:link.check");
            assertThat(linkCheckCap.path("totalCases").asInt()).isEqualTo(38);
            assertThat(linkCheckCap.path("executedCases").asInt()).isEqualTo(38);
            assertThat(linkCheckCap.path("passedCases").asInt()).isEqualTo(38);
            assertThat(linkCheckCap.path("failedCases").asInt()).isZero();

            for (String untouchedLayerId : List.of(
                    "layer:lex", "layer:syntax", "layer:model-check", "layer:type-library"
            )) {
                assertThat(findLayerNode(rootNode, untouchedLayerId).path("executedCases").asInt())
                        .as("未运行的层 %s executedCases 应保持 0", untouchedLayerId)
                        .isZero();
            }
        }
    }

    @Test
    void groupNodeRunRejectsEmptyUnknownAndUnregisteredCaseGroupsWith404(@TempDir Path tempCasesDir)
            throws Exception {
        // 1. 缺失或空白 nodeId -> HTTP 400
        for (String badPayload : List.of("{}", "{\"nodeId\": \"\"}", "{\"nodeId\": \"   \"}")) {
            mockMvc.perform(post("/api/workbench/run")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badPayload))
                    .andExpect(status().isBadRequest());
        }

        // 2. 空组名、不存在组名及其他未知节点 -> HTTP 404
        for (String missingNodeId : List.of(
                "group:",
                "group:TC-NOT-EXIST",
                "cap:not.exist",
                "layer:not-exist",
                "unknown"
        )) {
            mockMvc.perform(post("/api/workbench/run")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("nodeId", missingNodeId))))
                    .andExpect(status().isNotFound());
        }

        // 3. x.0 未在 CapabilityRegistry 注册的过渡用例组文件（DEC-20261217-01）-> 树不计入总数，group:<未注册组> 返回 HTTP 404
        int expectedRegisteredTotal = loadExpectedCaseIdsFromRegisteredFiles().size();
        for (String group : DefaultCapabilities.registry().registeredCaseGroups()) {
            String resPath = "/lang/" + group + ".json";
            try (InputStream in = WorkbenchControllerTests.class.getResourceAsStream(resPath)) {
                assertThat(in).as("测试资源应存在: " + resPath).isNotNull();
                Files.copy(in, tempCasesDir.resolve(group + ".json"));
            }
        }
        Files.writeString(tempCasesDir.resolve("TC-FUTURE-UNREG.json"), """
                {
                  "format": "baton-cases/1",
                  "group": "TC-FUTURE-UNREG",
                  "title": "未注册过渡期用例组",
                  "spec_version": "9.18",
                  "matrix": [],
                  "cases": [
                    {
                      "id": "TC-FUTURE-UNREG-001",
                      "capability": "lex.identifier",
                      "covers": ["R/1"],
                      "title": "过渡期未注册用例",
                      "input": "alpha_1",
                      "expect": {"ok": {"identifier": "alpha_1"}}
                    }
                  ]
                }
                """);

        workbenchProperties.setCasesDir(tempCasesDir.toString());

        String treeJson = mockMvc.perform(get("/api/workbench/tree"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(objectMapper.readTree(treeJson).path("root").path("totalCases").asInt())
                .isEqualTo(expectedRegisteredTotal);

        mockMvc.perform(post("/api/workbench/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\": \"group:TC-FUTURE-UNREG\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void manualTrialExercisesSrcLocateQuoteWithExactKeyOrderAndSeparatesErrorsFromInvalidState()
            throws Exception {
        String baseFinalized = """
                [{
                  "identifier": "def/a/item",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "条目",
                  "sentence": "{title}",
                  "fields": [
                    { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
                  ]
                }]
                """;
        String baseState = """
                {
                  "finalized": %s,
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "前😀𠀀靶心🚀后" },
                    { "execution_id": "r01", "doc": "src/d2", "source": "用户补充", "content": "ababa" }
                  ]
                }
                """.formatted(baseFinalized);

        // 1. 正常命中：断言 outcome == "OK"、ok 精确键序 ["position", "doc", "start", "end", "quote"] 与 1-based Unicode 码点定位值
        JsonNode okResp = tryCapability("src.locate_quote", """
                {
                  "state": %s,
                  "execution_id": "r01",
                  "scope": ["src/d1/2~7"],
                  "quote": "靶心"
                }
                """.formatted(baseState));
        assertThat(okResp.path("outcome").asText()).isEqualTo("OK");
        JsonNode okPayload = okResp.path("output").path("ok");
        assertThat(fieldOrderOf(okPayload)).containsExactly("position", "doc", "start", "end", "quote");
        assertThat(okPayload.path("position").asText()).isEqualTo("src/d1/4~5");
        assertThat(okPayload.path("doc").asText()).isEqualTo("src/d1");
        assertThat(okPayload.path("start").asInt()).isEqualTo(4);
        assertThat(okPayload.path("end").asInt()).isEqualTo(5);
        assertThat(okPayload.path("quote").asText()).isEqualTo("靶心");

        // 2. 业务错误码（CAPABILITY_ERROR）：顶层非对象、QUOTE_INVALID、QUOTE_NOT_FOUND、QUOTE_AMBIGUOUS、MATERIAL_RANGE_OUT_OF_BOUNDS
        for (Map.Entry<String, String> errCase : List.of(
                Map.entry("[\"src/d1\"]", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("""
                        {
                          "state": %s,
                          "execution_id": "r01",
                          "scope": ["src/d1"],
                          "quote": ""
                        }
                        """.formatted(baseState), "QUOTE_INVALID"),
                Map.entry("""
                        {
                          "state": %s,
                          "execution_id": "r01",
                          "scope": ["src/d1"],
                          "quote": "不存在引文"
                        }
                        """.formatted(baseState), "QUOTE_NOT_FOUND"),
                Map.entry("""
                        {
                          "state": %s,
                          "execution_id": "r01",
                          "scope": ["src/d2"],
                          "quote": "aba"
                        }
                        """.formatted(baseState), "QUOTE_AMBIGUOUS"),
                Map.entry("""
                        {
                          "state": %s,
                          "execution_id": "r01",
                          "scope": ["src/d1/1~99"],
                          "quote": "靶心"
                        }
                        """.formatted(baseState), "MATERIAL_RANGE_OUT_OF_BOUNDS")
        )) {
            JsonNode errResp = tryCapability("src.locate_quote", errCase.getKey());
            assertThat(errResp.path("outcome").asText())
                    .as("业务错误码 " + errCase.getValue() + " 应返回 CAPABILITY_ERROR")
                    .isEqualTo("CAPABILITY_ERROR");
            assertThat(errResp.path("errorCode").asText()).isEqualTo(errCase.getValue());
            assertThat(errResp.path("inputError").isNull()).isTrue();
        }

        // 3. 输入本身不合法（INVALID_INPUT）：损坏 JSON、state: null、state 含 corrupted_finalized、state.material_docs 序号不连续
        for (String badRawInput : List.of(
                "{broken json",
                """
                {
                  "state": null,
                  "execution_id": "r01",
                  "scope": ["src/d1"],
                  "quote": "靶心"
                }
                """,
                """
                {
                  "state": { "corrupted_finalized": [] },
                  "execution_id": "r01",
                  "scope": ["src/d1"],
                  "quote": "靶心"
                }
                """,
                """
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "首份" },
                      { "execution_id": "r01", "doc": "src/d3", "source": "原始数据", "content": "跳号" }
                    ]
                  },
                  "execution_id": "r01",
                  "scope": ["src/d1"],
                  "quote": "首份"
                }
                """.formatted(baseFinalized)
        )) {
            JsonNode badResp = tryCapability("src.locate_quote", badRawInput);
            assertThat(badResp.path("outcome").asText()).isEqualTo("INVALID_INPUT");
            assertThat(badResp.path("output").isNull()).isTrue();
        }
    }

    private static JsonNode findLayerNode(JsonNode rootNode, String layerNodeId) {
        for (JsonNode layerNode : rootNode.path("layers")) {
            if (layerNodeId.equals(layerNode.path("nodeId").asText())) {
                return layerNode;
            }
        }
        throw new AssertionError("未找到层节点: " + layerNodeId);
    }

    private static JsonNode findCapabilityNode(JsonNode layerNode, String capNodeId) {
        for (JsonNode capNode : layerNode.path("capabilities")) {
            if (capNodeId.equals(capNode.path("nodeId").asText())) {
                return capNode;
            }
        }
        throw new AssertionError("未找到能力节点: " + capNodeId);
    }

    private static List<String> fieldOrderOf(JsonNode obj) {
        List<String> names = new ArrayList<>();
        obj.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private JsonNode tryCapability(String capability, String rawInput) throws Exception {
        String body = mockMvc.perform(post("/api/workbench/try")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "capability", capability,
                                "rawInput", rawInput
                        ))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return objectMapper.readTree(body);
    }
}
