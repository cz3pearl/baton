package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseGroupFile.CaseItem;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.library.state.LibraryStateExpectation;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.security.ApiTokenAuthFilter;
import me.mzj.baton.security.BatonSecurityProperties;
import me.mzj.baton.typelibrary.TypeLibraryErrorMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 类型库 HTTP 接口测试（计划 2.6）：
 * <ul>
 *   <li>使用专属独立的 H2 内存库 {@code baton_api_test}（由 Flyway 建表，不碰正式库，也不碰其他测试共用的 {@code baton_test}）；</li>
 *   <li>与 {@code TC-V-DRAFT}、{@code TC-V-FINAL}、{@code TC-V-CASCADE} 及 {@code TC-DB}（{@code db.lookup}）同源执行，
 *       核对 HTTP 状态码、统一错误体 {@code {error, message}}、能力同形返回结果及 {@link LibraryStateExpectation} 后状态；</li>
 *   <li>验证全部 9 个写/预演操作拒绝测试专用的 {@code state} 键及其他多余键且库状态不变；</li>
 *   <li>验证查询接口（版本历史、设计列表筛选、设计详情、含 {@code /} 的名称参数）与令牌鉴权。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:baton_api_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
class TypeLibraryControllerCaseTest {

    private static final String ISOLATED_DB_NAME = "baton_api_test";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private record ApiRoute(HttpMethod method, String path) {
    }

    /** 九种设计与版本操作能力到 HTTP 方法与路径的唯一对照表；用例出现表外能力立即判失败。 */
    private static final Map<String, ApiRoute> LIBRARY_CAPABILITY_ROUTES = Map.of(
            LibraryCapabilities.CREATE_DESIGN, new ApiRoute(HttpMethod.POST, "/api/type-library/designs"),
            LibraryCapabilities.ABANDON_DESIGN, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/abandon"),
            LibraryCapabilities.CREATE_DRAFT, new ApiRoute(HttpMethod.POST, "/api/type-library/drafts"),
            LibraryCapabilities.SAVE_DRAFT, new ApiRoute(HttpMethod.PUT, "/api/type-library/drafts"),
            LibraryCapabilities.DELETE_DRAFT, new ApiRoute(HttpMethod.POST, "/api/type-library/drafts/delete"),
            LibraryCapabilities.FINALIZE, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/finalize"),
            LibraryCapabilities.PREVIEW, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/preview"),
            LibraryCapabilities.DEPRECATE, new ApiRoute(HttpMethod.POST, "/api/type-library/versions/deprecate"),
            LibraryCapabilities.DELETE_VERSION, new ApiRoute(HttpMethod.POST, "/api/type-library/versions/delete")
    );

    private static final Set<String> KNOWN_DB_CAPABILITIES = Set.of(
            DbCapabilities.DB_LOOKUP,
            DbCapabilities.DB_ROUNDTRIP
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
            String url = meta.getURL();
            String product = meta.getDatabaseProductName();
            assertThat(product).as("接口测试必须只连接 H2 内存库").isEqualToIgnoringCase("H2");
            assertThat(url).as("接口测试 URL 必须以 jdbc:h2:mem: 开头").startsWith("jdbc:h2:mem:");
            assertThat(url).as("接口测试必须使用独立内存库，不得共用 baton_test").contains(ISOLATED_DB_NAME);
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    // ==================== 同源用例组 HTTP 执行 ====================

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"TC-V-DRAFT", "TC-V-FINAL", "TC-V-CASCADE"})
    void allLibraryCaseGroupsPassThroughHttpApiAndVerifyPostState(String groupName) throws Exception {
        CaseGroupFile group = loadCaseGroup(groupName);
        int executed = 0;
        List<String> failures = new ArrayList<>();

        for (CaseItem item : group.cases()) {
            ApiRoute route = LIBRARY_CAPABILITY_ROUTES.get(item.capability());
            if (route == null) {
                fail(groupName + " 用例 " + item.id() + " 出现了接口对照表之外的能力: " + item.capability());
            }
            resetCleanLibraryWithBuiltins();

            JsonNode input = item.input();
            assertThat(input != null && input.isObject())
                    .as(item.id() + " 的 input 必须是 JSON 对象")
                    .isTrue();
            JsonNode before = LibraryStateSeeder.seed(dataSource, input.get("state"));

            ObjectNode bodyNode = ((ObjectNode) input).deepCopy();
            bodyNode.remove("state");
            byte[] bodyBytes = CanonicalJsonPrinter.printJsonNode(bodyNode).getBytes(StandardCharsets.UTF_8);

            MvcResult mvcResult = mockMvc.perform(request(route.method(), route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(bodyBytes))
                    .andReturn();

            ObjectNode wrapped = toCapabilityEnvelopeAndVerifyHttpContract(item.id(), mvcResult);
            if (!JsonResultComparator.equalsStrict(item.expect(), wrapped)) {
                failures.add(item.id() + " (" + item.capability() + ") 返回不一致:\n期望: "
                        + JsonResultComparator.formatJson(item.expect())
                        + "\n实际: " + JsonResultComparator.formatJson(wrapped));
                continue;
            }

            JsonNode after = LibraryStateExporter.read(dataSource);
            Optional<LibraryStateExpectation.Mismatch> mismatch = LibraryStateExpectation.verify(
                    item.capability(), input, wrapped, before, after);
            mismatch.ifPresent(m -> failures.add(item.id() + " (" + item.capability() + ") 后状态不一致: "
                    + m.summary()
                    + "\n期望后状态: " + JsonResultComparator.formatJson(m.expectedState())
                    + "\n实际后状态: " + JsonResultComparator.formatJson(m.actualState())));
            executed++;
        }

        if (!failures.isEmpty()) {
            fail(groupName + " 经 HTTP 接口执行有 " + failures.size() + "/" + group.cases().size()
                    + " 个用例失败:\n" + String.join("\n---\n", failures.subList(0, Math.min(5, failures.size()))));
        }
        assertThat(executed).isEqualTo(group.cases().size()).isGreaterThan(0);
        System.out.printf("[TypeLibraryControllerCaseTest] %s 经 HTTP 接口执行完成：%d 个全部通过%n", groupName, executed);
    }

    @Test
    void allDbLookupCasesInTcDbPassThroughHttpApi() throws Exception {
        CaseGroupFile group = loadCaseGroup("TC-DB");
        int executedLookup = 0;
        int skippedRoundtrip = 0;
        List<String> failures = new ArrayList<>();

        for (CaseItem item : group.cases()) {
            String cap = item.capability();
            if (!KNOWN_DB_CAPABILITIES.contains(cap)) {
                fail("TC-DB 用例 " + item.id() + " 出现了对照表之外的能力: " + cap);
            }
            if (DbCapabilities.DB_ROUNDTRIP.equals(cap)) {
                skippedRoundtrip++;
                continue;
            }

            resetCleanLibraryWithBuiltins();
            JsonNode input = item.input();
            seedLookupPreState(input);

            MockHttpServletRequestBuilder req = get("/api/type-library/lookup");
            if (input.has("name") && input.get("name").isTextual()) {
                req = req.param("name", input.get("name").textValue());
            }
            if (input.has("design") && input.get("design").isTextual()) {
                req = req.param("design", input.get("design").textValue());
            }

            MvcResult mvcResult = mockMvc.perform(req).andReturn();
            ObjectNode wrapped = toCapabilityEnvelopeAndVerifyHttpContract(item.id(), mvcResult);
            if (!JsonResultComparator.equalsStrict(item.expect(), wrapped)) {
                failures.add(item.id() + " (db.lookup) 返回不一致:\n期望: "
                        + JsonResultComparator.formatJson(item.expect())
                        + "\n实际: " + JsonResultComparator.formatJson(wrapped));
                continue;
            }
            executedLookup++;
        }

        if (!failures.isEmpty()) {
            fail("TC-DB (db.lookup) 经 HTTP 接口执行有 " + failures.size() + " 个失败:\n"
                    + String.join("\n---\n", failures));
        }
        assertThat(executedLookup).isGreaterThan(0);
        assertThat(executedLookup + skippedRoundtrip).isEqualTo(group.cases().size());
        System.out.printf("[TypeLibraryControllerCaseTest] TC-DB 经 HTTP 接口执行完成：db.lookup %d 个全部通过（跳过非接口能力 db.roundtrip %d 个）%n",
                executedLookup, skippedRoundtrip);
    }

    // ==================== 九个写操作拒绝 state 键与多余键 ====================

    static Stream<Arguments> nineOperationsWithStateKey() {
        String validEntry = """
                {
                  "identifier": "def/a/new_item",
                  "name": "新项",
                  "sentence": "{x}。",
                  "fields": [
                    { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text" }
                  ]
                }
                """;
        String saveEntry = """
                {
                  "identifier": "def/a/draft1",
                  "name": "草稿已改",
                  "sentence": "{x}。",
                  "fields": [
                    { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text" }
                  ]
                }
                """;
        String stateFragment = "\"state\": {\"designs\": [{\"name\": \"夹带的测试状态\"}]}";
        return Stream.of(
                Arguments.of("create_design", HttpMethod.POST, "/api/type-library/designs",
                        "{\"name\": \"新设计\", " + stateFragment + "}"),
                Arguments.of("abandon_design", HttpMethod.POST, "/api/type-library/designs/abandon",
                        "{\"design\": \"甲\", " + stateFragment + "}"),
                Arguments.of("create_draft", HttpMethod.POST, "/api/type-library/drafts",
                        "{\"design\": \"甲\", \"entry\": " + validEntry + ", " + stateFragment + "}"),
                Arguments.of("save_draft", HttpMethod.PUT, "/api/type-library/drafts",
                        "{\"design\": \"甲\", \"entry\": " + saveEntry + ", " + stateFragment + "}"),
                Arguments.of("delete_draft", HttpMethod.POST, "/api/type-library/drafts/delete",
                        "{\"design\": \"甲\", \"identifier\": \"def/a/draft1\", " + stateFragment + "}"),
                Arguments.of("finalize", HttpMethod.POST, "/api/type-library/designs/finalize",
                        "{\"design\": \"甲\", " + stateFragment + "}"),
                Arguments.of("preview", HttpMethod.POST, "/api/type-library/designs/preview",
                        "{\"design\": \"甲\", " + stateFragment + "}"),
                Arguments.of("deprecate", HttpMethod.POST, "/api/type-library/versions/deprecate",
                        "{\"name\": \"def/a/item@1\", " + stateFragment + "}"),
                Arguments.of("delete_version", HttpMethod.POST, "/api/type-library/versions/delete",
                        "{\"name\": \"def/a/item@1\", " + stateFragment + "}")
        );
    }

    @ParameterizedTest(name = "{0} 带 state 键被拒绝")
    @MethodSource("nineOperationsWithStateKey")
    void allNineWriteAndPreviewEndpointsRejectStateKeyAndLeaveDatabaseUnchanged(
            String opLabel,
            HttpMethod method,
            String path,
            String bodyWithState
    ) throws Exception {
        String preStateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/a/item",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "已定稿项",
                      "sentence": "{x}。",
                      "fields": [
                        { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "甲",
                      "types": [
                        {
                          "identifier": "def/a/draft1",
                          "name": "草稿初版",
                          "sentence": "{x}。",
                          "fields": [
                            { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        JsonNode before = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(preStateJson));

        MvcResult res = mockMvc.perform(request(method, path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyWithState.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode errBody = MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(errBody.size()).as(opLabel + " 错误体应只含 error 与 message").isEqualTo(2);
        assertThat(errBody.path("error").asText()).isEqualTo("FORMAT_KEY_UNKNOWN");
        assertThat(errBody.path("message").asText()).isNotBlank();
        assertThat(LibraryStateExporter.read(dataSource)).isEqualTo(before);
    }

    @Test
    void nonObjectDuplicateKeyBomAndExtraKeyPayloadsAreRejectedCleanly() throws Exception {
        JsonNode before = LibraryStateExporter.read(dataSource);

        // 非 JSON 对象、空体、重复键、UTF-8 BOM -> 400 FORMAT_STRUCTURE_INVALID
        for (byte[] badStructure : List.of(
                new byte[0],
                "[]".getBytes(StandardCharsets.UTF_8),
                "\"hello\"".getBytes(StandardCharsets.UTF_8),
                "123".getBytes(StandardCharsets.UTF_8),
                "{\"design\":\"甲\",\"design\":\"乙\"}".getBytes(StandardCharsets.UTF_8),
                "\uFEFF{\"design\":\"甲\"}".getBytes(StandardCharsets.UTF_8)
        )) {
            mockMvc.perform(post("/api/type-library/designs/finalize")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badStructure))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("FORMAT_STRUCTURE_INVALID"))
                    .andExpect(jsonPath("$.message").isNotEmpty());
        }

        // 其他多余键 -> 400 FORMAT_KEY_UNKNOWN
        mockMvc.perform(post("/api/type-library/designs/abandon")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"甲\",\"unexpected\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("FORMAT_KEY_UNKNOWN"));

        // 缺键或值非字符串 -> 保持能力原语义（DESIGN_NOT_FOUND 404 或 TYPE_INVALID 400）
        mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("DESIGN_NOT_FOUND"));

        mockMvc.perform(post("/api/type-library/versions/deprecate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": 123}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("TYPE_INVALID"));

        assertThat(LibraryStateExporter.read(dataSource)).isEqualTo(before);
    }

    // ==================== 查询接口与鉴权专项测试 ====================

    @Test
    void queryEndpointsHandleSlashesVersionHistoryDesignFiltersAndCascadeDetails() throws Exception {
        String stateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ns_a/low",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "deprecated": true,
                      "name": "底一版",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text" }
                      ]
                    },
                    {
                      "identifier": "def/ns_a/low",
                      "version": 2,
                      "upgrade_reason": "自身修改",
                      "name": "底二版",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/number" }
                      ]
                    },
                    {
                      "identifier": "def/ns_a/top",
                      "version": 1,
                      "upgrade_reason": "级联",
                      "causes": ["def/ns_a/low@1"],
                      "name": "顶一版",
                      "sentence": "{l}。",
                      "fields": [
                        { "identifier": "l", "name": "底", "quantity": "必填", "type": "def/ns_a/low@1" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "设计/第一期 2026",
                      "description": "含斜杠与空格的设计名",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/ns_a/only_draft",
                          "name": "仅草稿类型",
                          "sentence": "{x}。",
                          "fields": [
                            { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "空草稿设计",
                      "status": "进行中"
                    },
                    {
                      "name": "级联：设计/旧版",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/ns_a/top",
                          "name": "顶待修草稿",
                          "sentence": "{l}。",
                          "fields": [
                            { "identifier": "l", "name": "底", "quantity": "必填", "type": "def/ns_a/low@2" }
                          ]
                        }
                      ],
                      "cascade_causes": {
                        "def/ns_a/top": ["def/ns_a/low@2"]
                      }
                    },
                    {
                      "name": "历史已定稿设计",
                      "status": "已定稿"
                    },
                    {
                      "name": "已放弃试验",
                      "status": "已放弃"
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(stateJson));

        // 1. GET /versions：多版本按 1..N 升序返回，含 deprecated 与级联 causes
        MvcResult verRes = mockMvc.perform(get("/api/type-library/versions")
                        .param("identifier", "def/ns_a/low"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode verJson = MAPPER.readTree(verRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(verJson.path("identifier").asText()).isEqualTo("def/ns_a/low");
        assertThat(verJson.path("versions")).hasSize(2);
        assertThat(verJson.path("versions").get(0).path("version").asInt()).isEqualTo(1);
        assertThat(verJson.path("versions").get(0).path("deprecated").asBoolean()).isTrue();
        assertThat(verJson.path("versions").get(1).path("version").asInt()).isEqualTo(2);
        assertThat(verJson.path("versions").get(1).has("deprecated")).isFalse();

        MvcResult cascadeVerRes = mockMvc.perform(get("/api/type-library/versions")
                        .param("identifier", "def/ns_a/top"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode cascadeVerJson = MAPPER.readTree(cascadeVerRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(cascadeVerJson.path("versions").get(0).path("upgrade_reason").asText()).isEqualTo("级联");
        assertThat(cascadeVerJson.path("versions").get(0).path("causes").get(0).asText()).isEqualTo("def/ns_a/low@1");

        // 没有任何已定稿版本（含只有草稿或从未出现）-> 404 TYPE_NOT_FOUND
        mockMvc.perform(get("/api/type-library/versions").param("identifier", "def/ns_a/only_draft"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("TYPE_NOT_FOUND"));
        mockMvc.perform(get("/api/type-library/versions").param("identifier", "def/ns_a/never_seen"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("TYPE_NOT_FOUND"));
        // 内置类型 -> 400 TYPE_BUILTIN；带版本号或缺失 -> 400 TYPE_INVALID
        mockMvc.perform(get("/api/type-library/versions").param("identifier", "def/core/text"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("TYPE_BUILTIN"));
        mockMvc.perform(get("/api/type-library/versions").param("identifier", "def/ns_a/low@1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("TYPE_INVALID"));
        mockMvc.perform(get("/api/type-library/versions"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("TYPE_INVALID"));

        // 2. GET /designs：全量与按中文状态筛选
        JsonNode allDesigns = MAPPER.readTree(mockMvc.perform(get("/api/type-library/designs"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(allDesigns.path("designs")).hasSize(5);
        assertThat(allDesigns.path("designs").get(0).path("name").asText()).isEqualTo("设计/第一期 2026");
        assertThat(allDesigns.path("designs").get(0).path("draft_count").asInt()).isEqualTo(1);
        assertThat(allDesigns.path("designs").get(1).path("draft_count").asInt()).isZero();

        JsonNode openDesigns = MAPPER.readTree(mockMvc.perform(get("/api/type-library/designs")
                        .param("status", "进行中"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(openDesigns.path("designs")).hasSize(3);

        mockMvc.perform(get("/api/type-library/designs").param("status", "非法状态"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("FORMAT_VALUE_INVALID"));

        // 3. GET /designs/detail：含斜杠设计名、空草稿进行中设计、级联草稿设计、已定稿设计、不存在设计
        JsonNode slashDetail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/designs/detail")
                        .param("name", "设计/第一期 2026"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(slashDetail.path("design").path("description").asText()).isEqualTo("含斜杠与空格的设计名");
        assertThat(slashDetail.path("design").path("types")).hasSize(1);

        JsonNode emptyOpenDetail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/designs/detail")
                        .param("name", "空草稿设计"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(emptyOpenDetail.path("design").has("description")).isFalse();
        assertThat(emptyOpenDetail.path("design").path("types")).isEmpty();

        JsonNode cascadeDetail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/designs/detail")
                        .param("name", "级联：设计/旧版"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(cascadeDetail.path("design").path("cascade_causes").path("def/ns_a/top").get(0).asText())
                .isEqualTo("def/ns_a/low@2");

        mockMvc.perform(get("/api/type-library/designs/detail").param("name", "不存在的设计"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("DESIGN_NOT_FOUND"));
        mockMvc.perform(get("/api/type-library/designs/detail"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("DESIGN_NOT_FOUND"));
    }

    @Test
    void apiTokenAuthenticationProtectsTypeLibraryEndpointsWhenConfigured() throws Exception {
        String previousToken = securityProperties.getApiToken();
        try {
            securityProperties.setApiToken("step-26-test-token");
            mockMvc.perform(get("/api/type-library/designs"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(get("/api/type-library/designs")
                            .header(ApiTokenAuthFilter.BATON_TOKEN_HEADER, "step-26-test-token"))
                    .andExpect(status().isOk());
        } finally {
            securityProperties.setApiToken(previousToken);
        }
    }

    // ==================== 内部辅助 ====================

    private void resetCleanLibraryWithBuiltins() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    private void seedLookupPreState(JsonNode input) {
        JdbcTypeCatalog catalog = new JdbcTypeCatalog(dataSource);
        if (input.has("finalized")) {
            List<FinalizedEntrySpec> specs = new ArrayList<>();
            for (JsonNode elem : input.get("finalized")) {
                specs.add(FinalizedEntryReader.readEntry(CanonicalJsonPrinter.printJsonNode(elem), false));
            }
            if (!specs.isEmpty()) {
                catalog.storeFinalizedEntries(specs, LanguageVersion.CURRENT.format());
            }
        }
        if (input.has("designs")) {
            for (JsonNode elem : input.get("designs")) {
                byte[] bytes = CanonicalJsonPrinter.printJsonNode(elem).getBytes(StandardCharsets.UTF_8);
                TypePackage pkg = TypePackageReader.read(bytes);
                catalog.storeDesignPackage(pkg);
            }
        }
    }

    private static ObjectNode toCapabilityEnvelopeAndVerifyHttpContract(String caseId, MvcResult result)
            throws Exception {
        int status = result.getResponse().getStatus();
        String bodyText = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = MAPPER.readTree(bodyText);

        if (status == HttpStatus.OK.value()) {
            ObjectNode ok = NF.objectNode();
            ok.set("ok", body);
            return ok;
        }

        assertThat(body.isObject())
                .as(caseId + " 报错响应必须是 JSON 对象")
                .isTrue();
        assertThat(body.size())
                .as(caseId + " 报错响应必须只含 error 与 message 两个字段，实际: " + bodyText)
                .isEqualTo(2);
        String errorCode = body.path("error").asText(null);
        String message = body.path("message").asText(null);
        assertThat(errorCode).as(caseId + " 报错响应 error 字段不能为空").isNotBlank();
        assertThat(message).as(caseId + " 报错响应 message 字段不能为空").isNotBlank();

        HttpStatus expectedStatus = TypeLibraryErrorMapper.statusOfCode(errorCode);
        assertThat(status)
                .as(caseId + " 错误码 " + errorCode + " 对应的 HTTP 状态码不符")
                .isEqualTo(expectedStatus.value());

        ObjectNode err = NF.objectNode();
        err.put("error", errorCode);
        return err;
    }

    private static CaseGroupFile loadCaseGroup(String groupName) throws Exception {
        String resource = "/lang/" + groupName + ".json";
        try (InputStream in = TypeLibraryControllerCaseTest.class.getResourceAsStream(resource)) {
            assertThat(in).as("缺少用例文件资源: " + resource).isNotNull();
            return CaseFileReader.read(in);
        }
    }
}
