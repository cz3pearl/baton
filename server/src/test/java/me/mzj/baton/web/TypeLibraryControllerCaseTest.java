package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseGroupFile.CaseItem;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.cases.LibraryCapabilities;
import me.mzj.baton.lang.db.DbStorageErrorCode;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.library.AiPackBuilder;
import me.mzj.baton.lang.library.LibraryErrorCode;
import me.mzj.baton.lang.library.state.LibraryStateExpectation;
import me.mzj.baton.lang.library.state.LibraryStateExporter;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.security.ApiTokenAuthFilter;
import me.mzj.baton.security.BatonSecurityProperties;
import me.mzj.baton.typelibrary.TypeLibraryApiErrorCode;
import me.mzj.baton.typelibrary.TypeLibraryErrorMapper;
import me.mzj.baton.typelibrary.TypeLibraryReadCrossVerifier;
import me.mzj.baton.typelibrary.TypeLibraryReadCrossVerifier.HttpLikeResponse;
import me.mzj.baton.typelibrary.TypeLibraryReadCrossVerifier.VerificationCounts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
 *   <li>字面“错误码 → 状态码”表对照 {@code docs/design/type-library-api.md} 第二节逐项核对三大错误码枚举与 {@link TypeLibraryErrorMapper}；</li>
 *   <li>与 {@code TC-V-DRAFT}、{@code TC-V-FINAL}、{@code TC-V-CASCADE} 及 {@code TC-DB}（{@code db.lookup}）同源执行，
 *       每个 {@code TC-V-*} 用例核对完后状态后再用 {@code GET /designs}、{@code GET /designs/detail}、{@code GET /versions} 与 {@code after} 逐项比对；</li>
 *   <li>验证全部 9 个写/预演操作拒绝测试专用的 {@code state} 键及其他多余键、指数溢出浮点 {@code 1e400} 边界以及查询与令牌鉴权。</li>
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

    /**
     * 字面“错误码 → HTTP 状态码”对照表（严格照抄 docs/design/type-library-api.md 第二节第 2 小节）。
     * 同源用例接口测试直接按此表断言 HTTP 状态码，不再反查产品代码的 statusOfCode。
     */
    private static final Map<String, Integer> DOC_ERROR_STATUS_TABLE = Map.ofEntries(
            // 400 格式与写法不对（9 项）
            Map.entry("FORMAT_STRUCTURE_INVALID", 400),
            Map.entry("FORMAT_KEY_MISSING", 400),
            Map.entry("FORMAT_KEY_UNKNOWN", 400),
            Map.entry("FORMAT_VALUE_INVALID", 400),
            Map.entry("FORMAT_UNSUPPORTED", 400),
            Map.entry("TYPE_INVALID", 400),
            Map.entry("TYPE_BUILTIN", 400),
            Map.entry("NOT_FINALIZED", 400),
            Map.entry("DESIGN_NAME_RESERVED", 400),
            // 404 找不到（4 项）
            Map.entry("TYPE_NOT_FOUND", 404),
            Map.entry("VERSION_NOT_FOUND", 404),
            Map.entry("DESIGN_NOT_FOUND", 404),
            Map.entry("DRAFT_NOT_FOUND", 404),
            // 409 与现状冲突（12 项，含接口层 DRAFT_CHANGED、DESIGN_CHANGED、FINALIZE_PREVIEW_STALE）
            Map.entry("DESIGN_NAME_EXISTS", 409),
            Map.entry("DESIGN_NOT_OPEN", 409),
            Map.entry("DESIGN_EMPTY", 409),
            Map.entry("DRAFT_ALREADY_EXISTS", 409),
            Map.entry("TYPE_ALREADY_EXISTS", 409),
            Map.entry("VERSION_CANNOT_DELETE", 409),
            Map.entry("REFERENCE_UNRESOLVED", 409),
            Map.entry("STORAGE_CONFLICT", 409),
            Map.entry("IMPORT_PREVIEW_STALE", 409),
            Map.entry("DRAFT_CHANGED", 409),
            Map.entry("DESIGN_CHANGED", 409),
            Map.entry("FINALIZE_PREVIEW_STALE", 409)
    );

    /** 十二种设计、版本与导入导出操作能力到 HTTP 方法与路径的唯一对照表；用例出现表外能力立即判失败。 */
    private static final Map<String, ApiRoute> LIBRARY_CAPABILITY_ROUTES = Map.ofEntries(
            Map.entry(LibraryCapabilities.CREATE_DESIGN, new ApiRoute(HttpMethod.POST, "/api/type-library/designs")),
            Map.entry(LibraryCapabilities.ABANDON_DESIGN, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/abandon")),
            Map.entry(LibraryCapabilities.CREATE_DRAFT, new ApiRoute(HttpMethod.POST, "/api/type-library/drafts")),
            Map.entry(LibraryCapabilities.SAVE_DRAFT, new ApiRoute(HttpMethod.PUT, "/api/type-library/drafts")),
            Map.entry(LibraryCapabilities.DELETE_DRAFT, new ApiRoute(HttpMethod.POST, "/api/type-library/drafts/delete")),
            Map.entry(LibraryCapabilities.FINALIZE, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/finalize")),
            Map.entry(LibraryCapabilities.PREVIEW, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/preview")),
            Map.entry(LibraryCapabilities.DEPRECATE, new ApiRoute(HttpMethod.POST, "/api/type-library/versions/deprecate")),
            Map.entry(LibraryCapabilities.DELETE_VERSION, new ApiRoute(HttpMethod.POST, "/api/type-library/versions/delete")),
            Map.entry(LibraryCapabilities.EXPORT, new ApiRoute(HttpMethod.GET, "/api/type-library/designs/export")),
            Map.entry(LibraryCapabilities.IMPORT_PREVIEW, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/import/preview")),
            Map.entry(LibraryCapabilities.IMPORT, new ApiRoute(HttpMethod.POST, "/api/type-library/designs/import"))
    );

    private static final Set<String> KNOWN_DB_CAPABILITIES = Set.of(
            DbCapabilities.DB_LOOKUP,
            DbCapabilities.DB_ROUNDTRIP
    );

    private static final AtomicInteger TOTAL_GET_DESIGNS_CALLS = new AtomicInteger();
    private static final AtomicInteger TOTAL_GET_DESIGN_DETAIL_CALLS = new AtomicInteger();
    private static final AtomicInteger TOTAL_GET_VERSIONS_CALLS = new AtomicInteger();
    private static final AtomicReference<VerificationCounts> TOTAL_STEP28_CROSS_COUNTS =
            new AtomicReference<>(VerificationCounts.zero());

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

    // ==================== 字面错误码状态码表核对 ====================

    @Test
    void docErrorStatusTableCoversAllErrorCodeEnumsAndMatchesMapper() {
        Set<String> allEnumCodes = new LinkedHashSet<>();
        for (ModelErrorCode c : ModelErrorCode.values()) {
            allEnumCodes.add(c.name());
            assertThat(TypeLibraryErrorMapper.statusOf(c).value())
                    .as("ModelErrorCode." + c.name())
                    .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
        }
        for (LibraryErrorCode c : LibraryErrorCode.values()) {
            allEnumCodes.add(c.name());
            assertThat(TypeLibraryErrorMapper.statusOf(c).value())
                    .as("LibraryErrorCode." + c.name())
                    .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
        }
        for (DbStorageErrorCode c : DbStorageErrorCode.values()) {
            allEnumCodes.add(c.name());
            assertThat(TypeLibraryErrorMapper.statusOf(c).value())
                    .as("DbStorageErrorCode." + c.name())
                    .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
        }
        for (TypeLibraryApiErrorCode c : TypeLibraryApiErrorCode.values()) {
            allEnumCodes.add(c.name());
            assertThat(TypeLibraryErrorMapper.statusOf(c).value())
                    .as("TypeLibraryApiErrorCode." + c.name())
                    .isEqualTo(DOC_ERROR_STATUS_TABLE.get(c.name()));
        }

        // (a) 字面表恰好覆盖四大错误码枚举（含接口层防覆盖枚举）的全部取值，不多不少
        assertThat(DOC_ERROR_STATUS_TABLE.keySet()).isEqualTo(allEnumCodes);

        // (b) TypeLibraryErrorMapper.statusOfCode 与字面表逐条一致
        for (Map.Entry<String, Integer> entry : DOC_ERROR_STATUS_TABLE.entrySet()) {
            assertThat(TypeLibraryErrorMapper.statusOfCode(entry.getKey()).value())
                    .as("statusOfCode(" + entry.getKey() + ")")
                    .isEqualTo(entry.getValue());
        }
    }

    // ==================== 同源用例组 HTTP 执行（含三个查询接口与 after 逐项比对） ====================

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"TC-V-DRAFT", "TC-V-FINAL", "TC-V-CASCADE", "TC-V-IO"})
    void allLibraryCaseGroupsPassThroughHttpApiAndVerifyPostStateAndQueryConsistency(String groupName)
            throws Exception {
        CaseGroupFile group = loadCaseGroup(groupName);
        int executed = 0;
        int exportWithRefsChecked = 0;
        int exportDownloadChecked = 0;
        int groupGetDesigns = 0;
        int groupGetDesignDetail = 0;
        int groupGetVersions = 0;
        VerificationCounts groupStep28Counts = VerificationCounts.zero();
        List<String> failures = new ArrayList<>();
        TypeLibraryReadCrossVerifier.ReadClient readClient = buildMockMvcReadClient();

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

            ObjectNode wrapped;
            if (LibraryCapabilities.EXPORT.equals(item.capability())) {
                // (1) 带外部参考信封模式（include_references=true）：与能力结果 {package, references} 或错误码同源核对
                MockHttpServletRequestBuilder withRefsReq = get(route.path()).param("include_references", "true");
                if (input.has("design") && input.get("design").isTextual()) {
                    withRefsReq = withRefsReq.param("name", input.get("design").textValue());
                }
                MvcResult withRefsRes = mockMvc.perform(withRefsReq).andReturn();
                wrapped = toCapabilityEnvelopeAndVerifyHttpContract(item.id(), withRefsRes);
                exportWithRefsChecked++;
                if (!JsonResultComparator.equalsStrict(item.expect(), wrapped)) {
                    failures.add(item.id() + " (library.export?include_references=true) 返回不一致:\n期望: "
                            + JsonResultComparator.formatJson(item.expect())
                            + "\n实际: " + JsonResultComparator.formatJson(wrapped));
                    continue;
                }

                // (2) 默认文件下载模式（不传 include_references）：ok 时附件正文与 expect.ok.package 的规范写法逐字节相同
                MockHttpServletRequestBuilder dlReq = get(route.path());
                if (input.has("design") && input.get("design").isTextual()) {
                    dlReq = dlReq.param("name", input.get("design").textValue());
                }
                MvcResult dlRes = mockMvc.perform(dlReq).andReturn();
                exportDownloadChecked++;
                if (item.expect().has("ok")) {
                    if (dlRes.getResponse().getStatus() != HttpStatus.OK.value()) {
                        failures.add(item.id() + " (library.export 下载模式) 期望 200，实际 "
                                + dlRes.getResponse().getStatus());
                        continue;
                    }
                    String disp = dlRes.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION);
                    String ctype = dlRes.getResponse().getContentType();
                    byte[] actualBytes = dlRes.getResponse().getContentAsByteArray();
                    byte[] expectedBytes = CanonicalJsonPrinter
                            .printJsonNode(item.expect().get("ok").get("package"))
                            .getBytes(StandardCharsets.UTF_8);
                    if (disp == null || !disp.startsWith("attachment;")) {
                        failures.add(item.id() + " (library.export 下载模式) 缺少 attachment Content-Disposition: " + disp);
                        continue;
                    }
                    if (ctype == null || !ctype.contains("application/json")) {
                        failures.add(item.id() + " (library.export 下载模式) Content-Type 不符: " + ctype);
                        continue;
                    }
                    if (!java.util.Arrays.equals(expectedBytes, actualBytes)) {
                        failures.add(item.id() + " (library.export 下载模式) 下载文件正文与 ok.package 规范写法逐字节不一致");
                        continue;
                    }
                } else {
                    ObjectNode dlWrapped = toCapabilityEnvelopeAndVerifyHttpContract(item.id() + "(download)", dlRes);
                    if (!JsonResultComparator.equalsStrict(item.expect(), dlWrapped)) {
                        failures.add(item.id() + " (library.export 下载模式报错) 与期望不符: " + dlWrapped);
                        continue;
                    }
                }
            } else {
                ObjectNode bodyNode = ((ObjectNode) input).deepCopy();
                bodyNode.remove("state");
                byte[] bodyBytes = CanonicalJsonPrinter.printJsonNode(bodyNode).getBytes(StandardCharsets.UTF_8);

                MvcResult mvcResult = mockMvc.perform(request(route.method(), route.path())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(bodyBytes))
                        .andReturn();

                wrapped = toCapabilityEnvelopeAndVerifyHttpContract(item.id(), mvcResult);
                if (!JsonResultComparator.equalsStrict(item.expect(), wrapped)) {
                    failures.add(item.id() + " (" + item.capability() + ") 返回不一致:\n期望: "
                            + JsonResultComparator.formatJson(item.expect())
                            + "\n实际: " + JsonResultComparator.formatJson(wrapped));
                    continue;
                }
            }

            JsonNode after = LibraryStateExporter.read(dataSource);
            Optional<LibraryStateExpectation.Mismatch> mismatch = LibraryStateExpectation.verify(
                    item.capability(), input, wrapped, before, after);
            if (mismatch.isPresent()) {
                LibraryStateExpectation.Mismatch m = mismatch.get();
                failures.add(item.id() + " (" + item.capability() + ") 后状态不一致: "
                        + m.summary()
                        + "\n期望后状态: " + JsonResultComparator.formatJson(m.expectedState())
                        + "\n实际后状态: " + JsonResultComparator.formatJson(m.actualState()));
                continue;
            }

            // 用 LibraryStateExporter 读出的 after 状态逐项比对三个查询接口 + 2.8 三类只读交叉比对
            QueryCheckCounts counts = verifyThreeQueryEndpointsAgainstAfterState(item.id(), after, failures);
            groupGetDesigns += counts.getDesigns();
            groupGetDesignDetail += counts.getDesignDetail();
            groupGetVersions += counts.getVersions();
            VerificationCounts crossCounts = TypeLibraryReadCrossVerifier.verifyAfterState(
                    item.id(), after, readClient, failures);
            groupStep28Counts = groupStep28Counts.plus(crossCounts);
            executed++;
        }

        if (!failures.isEmpty()) {
            fail(groupName + " 经 HTTP 接口执行有 " + failures.size() + " 项失败:\n"
                    + String.join("\n---\n", failures.subList(0, Math.min(5, failures.size()))));
        }
        assertThat(executed).isEqualTo(group.cases().size()).isGreaterThan(0);

        int cumDesigns = TOTAL_GET_DESIGNS_CALLS.addAndGet(groupGetDesigns);
        int cumDetail = TOTAL_GET_DESIGN_DETAIL_CALLS.addAndGet(groupGetDesignDetail);
        int cumVersions = TOTAL_GET_VERSIONS_CALLS.addAndGet(groupGetVersions);
        VerificationCounts finalGroupStep28 = groupStep28Counts;
        VerificationCounts cumStep28 = TOTAL_STEP28_CROSS_COUNTS.updateAndGet(prev -> prev.plus(finalGroupStep28));
        String exportNote = exportWithRefsChecked > 0
                ? String.format("（其中导出 include_references=true 核对 %d 次，下载文件逐字节核对 %d 次）",
                exportWithRefsChecked, exportDownloadChecked)
                : "";
        System.out.printf(
                "[TypeLibraryControllerCaseTest] %s 经 HTTP 接口执行完成：%d 个全部通过%s；"
                        + "本组 2.6 查询比对 GET /designs=%d, GET /designs/detail=%d, GET /versions=%d"
                        + "（累计 GET /designs=%d, GET /designs/detail=%d, GET /versions=%d）；"
                        + "本组 2.8 交叉比对 GET /types=%d, 静态类型=%d, GET /types/detail=%d, 非空设计预演比对=%d(含 STORAGE_CONFLICT=%d, 空设计跳过=%d)"
                        + "（累计 GET /types=%d, 静态类型=%d, GET /types/detail=%d, 非空设计预演比对=%d[含 STORAGE_CONFLICT=%d, 空设计跳过=%d]）%n",
                groupName, executed, exportNote,
                groupGetDesigns, groupGetDesignDetail, groupGetVersions,
                cumDesigns, cumDetail, cumVersions,
                groupStep28Counts.getTypesCalls(), groupStep28Counts.staticTypesChecked(),
                groupStep28Counts.getTypeDetailCalls(), groupStep28Counts.openDesignsPreviewCompared(),
                groupStep28Counts.storageConflictPreviewsVerified(), groupStep28Counts.emptyOpenDesignsSkipped(),
                cumStep28.getTypesCalls(), cumStep28.staticTypesChecked(),
                cumStep28.getTypeDetailCalls(), cumStep28.openDesignsPreviewCompared(),
                cumStep28.storageConflictPreviewsVerified(), cumStep28.emptyOpenDesignsSkipped()
        );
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

    // ==================== 十一个写/预演操作拒绝 state 键与多余键 ====================

    static Stream<Arguments> elevenOperationsWithStateKey() {
        String validEntry = """
                {
                  "identifier": "def/a/new_item",
                  "name": "新项",
                  "sentence": "{x}。",
                  "fields": [
                    { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值说明" }
                  ]
                }
                """;
        String saveEntry = """
                {
                  "identifier": "def/a/draft1",
                  "name": "草稿已改",
                  "sentence": "{x}。",
                  "fields": [
                    { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值说明" }
                  ]
                }
                """;
        String validImportPkg = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": { "name": "导入设计" },
                  "types": [ %s ]
                }
                """.formatted(validEntry);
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
                        "{\"name\": \"def/a/item@1\", " + stateFragment + "}"),
                Arguments.of("import_preview", HttpMethod.POST, "/api/type-library/designs/import/preview",
                        "{\"package\": " + validImportPkg + ", " + stateFragment + "}"),
                Arguments.of("import", HttpMethod.POST, "/api/type-library/designs/import",
                        "{\"package\": " + validImportPkg + ", \"preview\": {}, " + stateFragment + "}"),
                Arguments.of("verify_draft", HttpMethod.POST, "/api/type-library/drafts/verify",
                        "{\"mode\": \"create\", \"design\": \"甲\", \"entry\": " + validEntry + ", " + stateFragment + "}")
        );
    }

    @ParameterizedTest(name = "{0} 带 state 键被拒绝")
    @MethodSource("elevenOperationsWithStateKey")
    void allElevenWriteAndPreviewEndpointsRejectStateKeyAndLeaveDatabaseUnchanged(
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
    void nonObjectDuplicateKeyBomExtraKeyAndExponentOverflowPayloadsFollowExactSemantics() throws Exception {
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

        // 指数溢出的浮点数 1e400：不算 JSON 结构错误，按各操作自身语义返回
        // 1) finalize {"design": 1e400} -> 404 DESIGN_NOT_FOUND
        mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\": 1e400}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("DESIGN_NOT_FOUND"));

        // 2) finalize {"design":"甲","x":1e400} -> 400 FORMAT_KEY_UNKNOWN
        mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"甲\",\"x\":1e400}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("FORMAT_KEY_UNKNOWN"));

        // 3) deprecate {"name": 1e400} -> 400 TYPE_INVALID
        mockMvc.perform(post("/api/type-library/versions/deprecate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": 1e400}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("TYPE_INVALID"));

        // 缺键或普通数字非字符串 -> 保持能力原语义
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

    // ==================== A2 真实样例（samples.json、goal.json）HTTP 导入再导出往返 ====================

    @Test
    void a2SamplesAndGoalRoundtripThroughHttpImportAndExportDownload() throws Exception {
        Path samplesDir = findRepoRoot().resolve("docs/design/types");
        for (String fileName : List.of("samples.json", "goal.json")) {
            resetCleanLibraryWithBuiltins();
            String origRaw = Files.readString(samplesDir.resolve(fileName), StandardCharsets.UTF_8);

            ObjectNode previewReq = NF.objectNode();
            previewReq.put("text", origRaw);
            MvcResult prevRes = mockMvc.perform(post("/api/type-library/designs/import/preview")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(previewReq)))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode prevJson = MAPPER.readTree(prevRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(prevJson.path("valid").asBoolean()).as(fileName + " 导入预览应通过").isTrue();
            String designName = prevJson.path("design").asText();

            ObjectNode confirmReq = NF.objectNode();
            confirmReq.put("text", origRaw);
            confirmReq.set("preview", prevJson);
            mockMvc.perform(post("/api/type-library/designs/import")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(confirmReq)))
                    .andExpect(status().isOk());

            MvcResult dlRes = mockMvc.perform(get("/api/type-library/designs/export")
                            .param("name", designName))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(dlRes.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION))
                    .startsWith("attachment;");
            String exportedRaw = new String(dlRes.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);

            List<String> origLines = origRaw.lines().toList();
            List<String> outLines = exportedRaw.lines().toList();
            assertThat(outLines).as(fileName + " 导出行数应与原文件相同").hasSameSizeAs(origLines);

            List<String> diffPairs = new ArrayList<>();
            for (int i = 0; i < origLines.size(); i++) {
                if (!origLines.get(i).equals(outLines.get(i))) {
                    diffPairs.add("- " + origLines.get(i) + "\n+ " + outLines.get(i));
                }
            }
            assertThat(diffPairs)
                    .as(fileName + " 导出结果与原文件必须只差 language_version 一行")
                    .containsExactly("-   \"language_version\": \"9.10\",\n+   \"language_version\": \"9.15\",");

            // 二次往返：将导出的 9.15 文件再经 HTTP 导入并导出，逐字节完全一致
            ObjectNode prevReq2 = NF.objectNode();
            prevReq2.put("text", exportedRaw);
            JsonNode prevJson2 = MAPPER.readTree(mockMvc.perform(post("/api/type-library/designs/import/preview")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(prevReq2)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(prevJson2.path("valid").asBoolean()).isTrue();
            assertThat(prevJson2.path("design_action").asText()).isEqualTo("替换");

            ObjectNode confirmReq2 = NF.objectNode();
            confirmReq2.put("text", exportedRaw);
            confirmReq2.set("preview", prevJson2);
            mockMvc.perform(post("/api/type-library/designs/import")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(confirmReq2)))
                    .andExpect(status().isOk());

            byte[] reExportedBytes = mockMvc.perform(get("/api/type-library/designs/export")
                            .param("name", designName))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            assertThat(reExportedBytes).isEqualTo(exportedRaw.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void aiPackEndpointAndIncludeReferencesValidationFollowHttpContract() throws Exception {
        String stateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ext/dept",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "deprecated": true,
                      "name": "部门",
                      "sentence": "部门{title}。",
                      "fields": [
                        { "identifier": "title", "name": "部门名称", "quantity": "必填", "type": "def/core/text", "description": "部门全称" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "人员排班设计",
                      "description": "引用外部部门类型的小设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/hr/member",
                          "name": "排班成员",
                          "sentence": "{person_name}隶属{dept}。",
                          "fields": [
                            { "identifier": "person_name", "name": "姓名", "quantity": "必填", "type": "def/core/text", "description": "成员姓名" },
                            { "identifier": "dept", "name": "所属部门", "quantity": "必填", "type": "def/ext/dept@1" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "空草稿设计",
                      "status": "进行中"
                    },
                    {
                      "name": "已放弃设计",
                      "status": "已放弃"
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(stateJson));

        // 1. ai-pack 成功返回 text/plain;charset=UTF-8
        MvcResult packRes = mockMvc.perform(get("/api/type-library/designs/ai-pack")
                        .param("name", "人员排班设计"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(packRes.getResponse().getContentType()).contains("text/plain").containsIgnoringCase("UTF-8");
        String packText = new String(packRes.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(packText)
                .startsWith(AiPackBuilder.instructionsText() + "\n\n" + AiPackBuilder.CURRENT_PACKAGE_HEADER)
                .contains(AiPackBuilder.REFERENCES_HEADER)
                .contains("\"identifier\": \"def/ext/dept\"")
                .doesNotContain("upgrade_reason")
                .doesNotContain("deprecated")
                .endsWith("\n\n" + AiPackBuilder.USER_REQUEST_LINE + "\n");

        // 2. ai-pack 报错时正常返回 404 / 409 JSON 错误体（不触发 406）
        mockMvc.perform(get("/api/type-library/designs/ai-pack").param("name", "不存在"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("DESIGN_NOT_FOUND"));
        mockMvc.perform(get("/api/type-library/designs/ai-pack").param("name", "空草稿设计"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DESIGN_EMPTY"));
        mockMvc.perform(get("/api/type-library/designs/ai-pack").param("name", "已放弃设计"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DESIGN_NOT_OPEN"));

        // 3. export 的 include_references 非法取值 -> 400 FORMAT_VALUE_INVALID
        mockMvc.perform(get("/api/type-library/designs/export")
                        .param("name", "人员排班设计")
                        .param("include_references", "invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("FORMAT_VALUE_INVALID"));
    }

    // ==================== 2.8 类型总表与单类型详情专项测试 ====================

    @Test
    void typesListExcludesEmptyShellTypeDefsAndComputesCategoriesDraftsDeprecatedAndOutdated() throws Exception {
        String stateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ns/base",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "底座一版",
                      "description": "初版底座",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    },
                    {
                      "identifier": "def/ns/base",
                      "version": 2,
                      "upgrade_reason": "自身修改",
                      "deprecated": true,
                      "name": "底座二版",
                      "description": "不再推荐的二版底座",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    },
                    {
                      "identifier": "def/ns/upper_lag",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "落后上层",
                      "sentence": "{b}。",
                      "fields": [
                        { "identifier": "b", "name": "底座", "quantity": "必填", "type": "def/ns/base@1" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "进行中设计",
                      "types": [
                        {
                          "identifier": "def/ns/base",
                          "name": "底座三版草稿名",
                          "description": "草稿里的描述",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/ns/shell_only" }
                          ]
                        },
                        {
                          "identifier": "def/ns/draft_only",
                          "name": "纯草稿类型",
                          "description": "只有草稿描述",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/number", "description": "数" }
                          ]
                        },
                        {
                          "identifier": "def/ns/temp_to_delete",
                          "name": "待删草稿",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "字" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(stateJson));

        // 删除 temp_to_delete 草稿，留下空的 type_def 记录（另有未建草稿引用的 def/ns/shell_only 也只有 type_def）
        mockMvc.perform(post("/api/type-library/drafts/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"进行中设计\",\"identifier\":\"def/ns/temp_to_delete\"}"))
                .andExpect(status().isOk());

        JsonNode listJson = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode types = listJson.get("types");
        // 3 个静态类型（def/ns/base、def/ns/draft_only、def/ns/upper_lag） + 14 个内置类型 = 17 行；两个空壳不列
        assertThat(types).hasSize(17);

        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode row : types) {
            byId.put(row.get("identifier").textValue(), row);
        }
        assertThat(byId).doesNotContainKeys("def/ns/temp_to_delete", "def/ns/shell_only");

        // def/ns/base 既有定稿又有草稿：类别为“已定稿”，名称与描述取最新定稿版本 @2，deprecated=true，has_draft=true
        JsonNode baseRow = byId.get("def/ns/base");
        assertThat(baseRow.get("category").textValue()).isEqualTo("已定稿");
        assertThat(baseRow.get("name").textValue()).isEqualTo("底座二版");
        assertThat(baseRow.get("description").textValue()).isEqualTo("不再推荐的二版底座");
        assertThat(baseRow.get("latest_version").intValue()).isEqualTo(2);
        assertThat(baseRow.get("has_draft").booleanValue()).isTrue();
        assertThat(baseRow.get("draft_design").textValue()).isEqualTo("进行中设计");
        assertThat(baseRow.get("deprecated").booleanValue()).isTrue();
        assertThat(baseRow.get("outdated").booleanValue()).isFalse();

        // def/ns/upper_lag 最新版本仍引用 base@1 < @2，标为落后
        JsonNode lagRow = byId.get("def/ns/upper_lag");
        assertThat(lagRow.get("category").textValue()).isEqualTo("已定稿");
        assertThat(lagRow.get("outdated").booleanValue()).isTrue();
        assertThat(lagRow.get("has_draft").booleanValue()).isFalse();
        assertThat(lagRow.has("draft_design")).isFalse();

        // def/ns/draft_only：只有草稿
        JsonNode draftOnlyRow = byId.get("def/ns/draft_only");
        assertThat(draftOnlyRow.get("category").textValue()).isEqualTo("只有草稿");
        assertThat(draftOnlyRow.get("name").textValue()).isEqualTo("纯草稿类型");
        assertThat(draftOnlyRow.has("latest_version")).isFalse();
        assertThat(draftOnlyRow.get("has_draft").booleanValue()).isTrue();
        assertThat(draftOnlyRow.get("draft_design").textValue()).isEqualTo("进行中设计");
    }

    @Test
    void typeDetailSupportsBuiltinValueAndCompositeTypesAndHandlesBrokenDraftSentence() throws Exception {
        // 1. 7 个内置值类型与 7 个内置复合类型均正常返回 200
        TypePackage builtinPkg = BuiltinTypes.packageDef();
        for (var vt : builtinPkg.valueTypes()) {
            JsonNode d = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                            .param("name", vt.identifier().format()))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(d.get("category").textValue()).isEqualTo("内置");
            assertThat(d.get("builtin_kind").textValue()).isEqualTo("值类型");
            assertThat(d.path("selected").path("kind").asText()).isEqualTo("内置");
            assertThat(d.path("definition").path("name").asText()).isEqualTo(vt.name());
            assertThat(d.has("sentence_display")).isFalse();
            assertThat(d.get("dependencies")).isEmpty();
        }
        for (var ct : builtinPkg.types()) {
            JsonNode d = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                            .param("name", ct.identifier().format()))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(d.get("category").textValue()).isEqualTo("内置");
            assertThat(d.get("builtin_kind").textValue()).isEqualTo("复合类型");
            assertThat(d.path("sentence_display").asText()).isNotBlank();
            assertThat(d.path("definition").path("fields")).isNotEmpty();
        }

        // 2. 草稿定义句含未知槽位或句法错误：不报 500，返回 sentence_display_error 与 check_result
        String stateJson = """
                {
                  "designs": [
                    {
                      "name": "半成品定义句设计",
                      "types": [
                        {
                          "identifier": "def/ns/unknown_slot",
                          "name": "未知槽位草稿",
                          "sentence": "{x}与{ghost}。",
                          "fields": [
                            { "identifier": "x", "name": "已知项", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                          ]
                        },
                        {
                          "identifier": "def/ns/bad_syntax",
                          "name": "句法错误草稿",
                          "sentence": "{x",
                          "fields": [
                            { "identifier": "x", "name": "已知项", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(stateJson));

        JsonNode unknownSlotDetail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/unknown_slot"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(unknownSlotDetail.has("sentence_display")).isFalse();
        assertThat(unknownSlotDetail.get("sentence_display_error").textValue()).isEqualTo("SLOT_UNKNOWN");
        assertThat(unknownSlotDetail.path("check_result").path("passed").asBoolean()).isFalse();
        assertThat(unknownSlotDetail.path("check_result").path("other_draft_error_count").asInt()).isEqualTo(1);

        JsonNode badSyntaxDetail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/bad_syntax")
                        .param("view", "draft"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(badSyntaxDetail.has("sentence_display")).isFalse();
        assertThat(badSyntaxDetail.get("sentence_display_error").textValue()).isEqualTo("TEMPLATE_INVALID");
    }

    @Test
    void typeDetailDependenciesDependentsDraftCheckSplitAndVerbatimFinalizedAtMatchContract() throws Exception {
        String stateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ns/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "叶一版",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    },
                    {
                      "identifier": "def/ns/leaf",
                      "version": 2,
                      "upgrade_reason": "自身修改",
                      "name": "叶二版",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    },
                    {
                      "identifier": "def/ns/other",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "旁支一版",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    },
                    {
                      "identifier": "def/ns/other",
                      "version": 2,
                      "upgrade_reason": "自身修改",
                      "name": "旁支二版",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    },
                    {
                      "identifier": "def/ns/up_lag_on_leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "对叶落后上层",
                      "sentence": "{l}。",
                      "fields": [
                        { "identifier": "l", "name": "叶", "quantity": "必填", "type": "def/ns/leaf@1" }
                      ]
                    },
                    {
                      "identifier": "def/ns/up_fresh_on_leaf_but_lag_on_other",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "对叶最新但对旁支落后",
                      "sentence": "{l}，{o}。",
                      "fields": [
                        { "identifier": "l", "name": "叶", "quantity": "必填", "type": "def/ns/leaf@2" },
                        { "identifier": "o", "name": "旁", "quantity": "必填", "type": "def/ns/other@1" }
                      ]
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(stateJson));

        // 强制把 def/ns/leaf@1 的 finalized_at 设为固定字面时间，并在不同 JVM 默认时区下验证不做任何时区换算
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("UPDATE type_version SET finalized_at = '2026-05-06 07:08:09' "
                    + "WHERE version_no = 1 AND type_id = (SELECT id FROM type_def WHERE full_name = 'def/ns/leaf')");
        }

        TimeZone origTz = TimeZone.getDefault();
        try {
            for (String tzId : List.of("UTC", "Asia/Shanghai", "America/New_York")) {
                TimeZone.setDefault(TimeZone.getTimeZone(tzId));

                JsonNode verHist = MAPPER.readTree(mockMvc.perform(get("/api/type-library/versions")
                                .param("identifier", "def/ns/leaf"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                assertThat(verHist.path("versions").get(0).path("finalized_at").asText())
                        .as("GET /versions 在时区 " + tzId + " 下应原样输出库内时间")
                        .isEqualTo("2026-05-06T07:08:09");

                JsonNode leafV1Detail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                                .param("name", "def/ns/leaf@1"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                assertThat(leafV1Detail.path("selected").path("finalized_at").asText())
                        .as("GET /types/detail 在时区 " + tzId + " 下应原样输出库内时间")
                        .isEqualTo("2026-05-06T07:08:09");

                // 核对被依赖(a)的 outdated 只看上层对本类型这一处引用的版本是否低于本类型最新版本
                JsonNode finDeps = leafV1Detail.path("dependents").path("finalized");
                assertThat(finDeps).hasSize(2);
                assertThat(finDeps.get(0).path("identifier").asText())
                        .isEqualTo("def/ns/up_fresh_on_leaf_but_lag_on_other");
                assertThat(finDeps.get(0).path("referenced_version").asInt()).isEqualTo(2);
                assertThat(finDeps.get(0).path("outdated").asBoolean())
                        .as("引用本类型最新 @2 时，即便该上层对其他类型落后，此处 outdated 仍应为 false")
                        .isFalse();
                assertThat(finDeps.get(1).path("identifier").asText()).isEqualTo("def/ns/up_lag_on_leaf");
                assertThat(finDeps.get(1).path("referenced_version").asInt()).isEqualTo(1);
                assertThat(finDeps.get(1).path("outdated").asBoolean()).isTrue();
            }
        } finally {
            TimeZone.setDefault(origTz);
        }
    }

    @Test
    void typeDetailErrorCodesFollowHttpContract() throws Exception {
        String stateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ns/fin_no_draft",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "仅定稿无草稿",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                      ]
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(stateJson));

        // 1. 400 TYPE_INVALID：缺 name、空 name、非法词法、动态类型
        for (String badName : List.of("", "not-a-type", "{dyn_field}")) {
            MvcResult r = mockMvc.perform(get("/api/type-library/types/detail").param("name", badName))
                    .andExpect(status().isBadRequest())
                    .andReturn();
            toCapabilityEnvelopeAndVerifyHttpContract("badName:" + badName, r);
            assertThat(MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .get("error").textValue()).isEqualTo("TYPE_INVALID");
        }
        MvcResult missingName = mockMvc.perform(get("/api/type-library/types/detail"))
                .andExpect(status().isBadRequest())
                .andReturn();
        toCapabilityEnvelopeAndVerifyHttpContract("missingName", missingName);

        // 2. 400 FORMAT_VALUE_INVALID：非法 view，或带版本同时传 view=draft
        MvcResult badView = mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/fin_no_draft")
                        .param("view", "history"))
                .andExpect(status().isBadRequest())
                .andReturn();
        toCapabilityEnvelopeAndVerifyHttpContract("badView", badView);
        assertThat(MAPPER.readTree(badView.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("error").textValue()).isEqualTo("FORMAT_VALUE_INVALID");

        MvcResult verAndDraft = mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/fin_no_draft@1")
                        .param("view", "draft"))
                .andExpect(status().isBadRequest())
                .andReturn();
        toCapabilityEnvelopeAndVerifyHttpContract("verAndDraft", verAndDraft);
        assertThat(MAPPER.readTree(verAndDraft.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("error").textValue()).isEqualTo("FORMAT_VALUE_INVALID");

        // 3. 400 TYPE_BUILTIN：内置类型请求 view=draft
        MvcResult builtinDraft = mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/core/text")
                        .param("view", "draft"))
                .andExpect(status().isBadRequest())
                .andReturn();
        toCapabilityEnvelopeAndVerifyHttpContract("builtinDraft", builtinDraft);
        assertThat(MAPPER.readTree(builtinDraft.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("error").textValue()).isEqualTo("TYPE_BUILTIN");

        // 4. 404 TYPE_NOT_FOUND：不存在的内置类型或不存在的静态类型
        for (String notFound : List.of("def/core/no_such_builtin", "def/ns/never_existed")) {
            MvcResult r = mockMvc.perform(get("/api/type-library/types/detail").param("name", notFound))
                    .andExpect(status().isNotFound())
                    .andReturn();
            toCapabilityEnvelopeAndVerifyHttpContract("notFound:" + notFound, r);
            assertThat(MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .get("error").textValue()).isEqualTo("TYPE_NOT_FOUND");
        }

        // 5. 404 VERSION_NOT_FOUND：指定版本号不存在
        MvcResult verNotFound = mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/fin_no_draft@99"))
                .andExpect(status().isNotFound())
                .andReturn();
        toCapabilityEnvelopeAndVerifyHttpContract("verNotFound", verNotFound);
        assertThat(MAPPER.readTree(verNotFound.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("error").textValue()).isEqualTo("VERSION_NOT_FOUND");

        // 6. 404 DRAFT_NOT_FOUND：静态类型存在但当前无进行中草稿
        MvcResult draftNotFound = mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/fin_no_draft")
                        .param("view", "draft"))
                .andExpect(status().isNotFound())
                .andReturn();
        toCapabilityEnvelopeAndVerifyHttpContract("draftNotFound", draftNotFound);
        assertThat(MAPPER.readTree(draftNotFound.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("error").textValue()).isEqualTo("DRAFT_NOT_FOUND");
    }

    // ==================== 2.9a 保存前核验与三项破坏性操作防覆盖专项测试 ====================

    @Test
    void verifyDraftCreateFromEntryAndFromLatestRollsBackAndReturnsCanonicalAndCheckResult() throws Exception {
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ns/base",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "底座",
                      "description": "初版底座",
                      "sentence": "底座：{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值说明" }
                      ]
                    }
                  ],
                  "designs": [
                    { "name": "核验新建设计", "status": "进行中" }
                  ]
                }
                """;
        JsonNode before = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        // 1) mode=create + entry（全新类型，静态检查通过）
        String createPassReq = """
                {
                  "mode": "create",
                  "design": "核验新建设计",
                  "entry": {
                    "identifier": "def/ns/brand_new",
                    "name": "新类型",
                    "sentence": "新：{b}。",
                    "fields": [
                      { "identifier": "b", "name": "底座项", "quantity": "必填", "type": "def/ns/base@1" }
                    ]
                  }
                }
                """;
        MvcResult res1 = mockMvc.perform(post("/api/type-library/drafts/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPassReq))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body1 = MAPPER.readTree(res1.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body1.get("mode").textValue()).isEqualTo("create");
        assertThat(body1.get("design").textValue()).isEqualTo("核验新建设计");
        assertThat(body1.has("saved_canonical_text")).isFalse();
        assertThat(body1.get("canonical_text").textValue())
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(body1.get("entry")));
        assertThat(body1.get("sentence_display").textValue()).isEqualTo("新：{底座项}。");
        assertThat(body1.path("check_result").path("passed").asBoolean()).isTrue();
        assertThat(body1.path("check_result").path("errors")).isEmpty();
        assertThat(body1.path("check_result").path("other_draft_error_count").asInt()).isZero();
        assertThat(JsonResultComparator.equalsStrict(before, LibraryStateExporter.read(dataSource))).isTrue();

        // 2) mode=create + entry（含 S12 静态检查报错，照常返回 200 且回滚）
        String createFailCheckReq = """
                {
                  "mode": "create",
                  "design": "核验新建设计",
                  "entry": {
                    "identifier": "def/ns/bad_expr",
                    "name": "表达式错",
                    "sentence": "{n}。",
                    "fields": [
                      {
                        "identifier": "n",
                        "name": "数",
                        "quantity": "必填",
                        "type": "def/core/number",
                        "description": "数说明",
                        "field_checks": [
                          { "scope": "本身", "form": "表达式", "content": "{n} 等于 \\"文字\\"" }
                        ]
                      }
                    ]
                  }
                }
                """;
        MvcResult res2 = mockMvc.perform(post("/api/type-library/drafts/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createFailCheckReq))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body2 = MAPPER.readTree(res2.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body2.path("check_result").path("passed").asBoolean()).isFalse();
        assertThat(body2.path("check_result").path("errors").get(0).path("rule").asText()).isEqualTo("S12");
        assertThat(JsonResultComparator.equalsStrict(before, LibraryStateExporter.read(dataSource))).isTrue();

        // 3) mode=create + identifier（以最新已定稿版本为底稿核验，回滚后不建草稿也不增 type_def 行）
        String createFromBaseReq = """
                {
                  "mode": "create",
                  "design": "核验新建设计",
                  "identifier": "def/ns/base"
                }
                """;
        MvcResult res3 = mockMvc.perform(post("/api/type-library/drafts/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createFromBaseReq))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body3 = MAPPER.readTree(res3.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body3.has("saved_canonical_text")).isFalse();
        assertThat(body3.path("entry").path("name").asText()).isEqualTo("底座");
        assertThat(body3.path("sentence_display").asText()).isEqualTo("底座：{值}。");
        assertThat(body3.path("check_result").path("passed").asBoolean()).isTrue();
        assertThat(JsonResultComparator.equalsStrict(before, LibraryStateExporter.read(dataSource))).isTrue();

        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT COUNT(*) FROM type_def")) {
            rs.next();
            assertThat(rs.getInt(1)).as("回滚后不应残留新建核验产生的 type_def 行").isEqualTo(15);
        }
    }

    @Test
    void verifyDraftSaveReturnsSavedCanonicalNewCanonicalAndCrossDraftCheckResultAndRollsBack() throws Exception {
        String seedJson = """
                {
                  "designs": [
                    {
                      "name": "核验保存设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/ns/d1",
                          "name": "草稿一原名",
                          "sentence": "{x}。",
                          "fields": [
                            { "identifier": "x", "name": "甲", "quantity": "必填", "type": "def/core/text", "description": "甲说明" }
                          ]
                        },
                        {
                          "identifier": "def/ns/d2",
                          "name": "草稿二含错",
                          "sentence": "{y}。",
                          "fields": [
                            {
                              "identifier": "y",
                              "name": "乙",
                              "quantity": "必填",
                              "type": "def/core/number",
                              "description": "乙说明",
                              "field_checks": [
                                { "scope": "本身", "form": "表达式", "content": "{y} 等于 \\"错\\"" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        JsonNode before = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));
        String expectedSavedCanonical = CanonicalJsonPrinter.printJsonNode(
                before.path("designs").get(0).path("types").get(0));

        String saveVerifyReq = """
                {
                  "mode": "save",
                  "design": "核验保存设计",
                  "entry": {
                    "identifier": "def/ns/d1",
                    "name": "草稿一新名",
                    "sentence": "{missing_slot}。",
                    "fields": [
                      { "identifier": "x", "name": "甲改", "quantity": "必填", "type": "def/core/text", "description": "甲说明" }
                    ]
                  }
                }
                """;
        MvcResult res = mockMvc.perform(post("/api/type-library/drafts/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(saveVerifyReq))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.get("mode").textValue()).isEqualTo("save");
        assertThat(body.get("saved_canonical_text").textValue()).isEqualTo(expectedSavedCanonical);
        assertThat(body.get("canonical_text").textValue())
                .isNotEqualTo(expectedSavedCanonical)
                .contains("草稿一新名");
        assertThat(body.has("sentence_display")).isFalse();
        assertThat(body.get("sentence_display_error").textValue()).isEqualTo("SLOT_UNKNOWN");
        assertThat(body.path("check_result").path("passed").asBoolean()).isFalse();
        assertThat(body.path("check_result").path("errors")).isNotEmpty();
        assertThat(body.path("check_result").path("other_draft_error_count").asInt()).isEqualTo(1);

        // 回滚后库中 d1 仍然是原名
        assertThat(JsonResultComparator.equalsStrict(before, LibraryStateExporter.read(dataSource))).isTrue();
    }

    @Test
    void verifyDraftRejectsFormatStatusReferenceAndStorageErrorsWithExactCodesAndNoSideEffects() throws Exception {
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ns/fin",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "已定稿项",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "进行中设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/ns/existing_draft",
                          "name": "已有草稿",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                          ]
                        }
                      ]
                    },
                    { "name": "已放弃设计", "status": "已放弃" }
                  ]
                }
                """;
        JsonNode before = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));
        String over128Name = "超".repeat(129);

        List<Map.Entry<String, String>> cases = List.of(
                Map.entry("{\"mode\":\"create\",\"design\":\"进行中设计\",\"identifier\":\"def/ns/fin\",\"state\":{\"designs\":[{\"name\":\"夹带\"}]}}", "FORMAT_KEY_UNKNOWN"),
                Map.entry("{\"mode\":\"create\",\"design\":\"进行中设计\",\"identifier\":\"def/ns/fin\",\"state\":{}}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"design\":\"进行中设计\",\"identifier\":\"def/ns/fin\"}", "FORMAT_KEY_MISSING"),
                Map.entry("{\"mode\":\"other\",\"design\":\"进行中设计\",\"identifier\":\"def/ns/fin\"}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"mode\":\"create\",\"design\":\"进行中设计\"}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"mode\":\"save\",\"design\":\"进行中设计\",\"identifier\":\"def/ns/existing_draft\"}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"mode\":\"create\",\"design\":\"进行中设计\",\"identifier\":\"def/core/text\"}", "TYPE_BUILTIN"),
                Map.entry("{\"mode\":\"create\",\"design\":\"不存在设计\",\"identifier\":\"def/ns/fin\"}", "DESIGN_NOT_FOUND"),
                Map.entry("{\"mode\":\"create\",\"design\":\"已放弃设计\",\"identifier\":\"def/ns/fin\"}", "DESIGN_NOT_OPEN"),
                Map.entry("{\"mode\":\"create\",\"design\":\"进行中设计\",\"identifier\":\"def/ns/existing_draft\"}", "DRAFT_ALREADY_EXISTS"),
                Map.entry("{\"mode\":\"create\",\"design\":\"进行中设计\",\"entry\":{\"identifier\":\"def/ns/fin\",\"name\":\"名\",\"sentence\":\"{v}。\",\"fields\":[{\"identifier\":\"v\",\"name\":\"值\",\"quantity\":\"必填\",\"type\":\"def/core/text\"}]}}", "TYPE_ALREADY_EXISTS"),
                Map.entry("{\"mode\":\"save\",\"design\":\"进行中设计\",\"entry\":{\"identifier\":\"def/ns/no_such\",\"name\":\"名\",\"sentence\":\"{v}。\",\"fields\":[{\"identifier\":\"v\",\"name\":\"值\",\"quantity\":\"必填\",\"type\":\"def/core/text\"}]}}", "DRAFT_NOT_FOUND"),
                Map.entry("{\"mode\":\"save\",\"design\":\"进行中设计\",\"entry\":{\"identifier\":\"def/ns/existing_draft\",\"name\":\"名\",\"sentence\":\"{v}。\",\"fields\":[{\"identifier\":\"v\",\"name\":\"值\",\"quantity\":\"必填\",\"type\":\"def/ns/missing@1\"}]}}", "REFERENCE_UNRESOLVED"),
                Map.entry("{\"mode\":\"save\",\"design\":\"进行中设计\",\"entry\":{\"identifier\":\"def/ns/existing_draft\",\"name\":\"" + over128Name + "\",\"sentence\":\"{v}。\",\"fields\":[{\"identifier\":\"v\",\"name\":\"值\",\"quantity\":\"必填\",\"type\":\"def/core/text\"}]}}", "STORAGE_CONFLICT")
        );

        for (Map.Entry<String, String> c : cases) {
            MvcResult res = mockMvc.perform(post("/api/type-library/drafts/verify")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(c.getKey()))
                    .andReturn();
            ObjectNode env = toCapabilityEnvelopeAndVerifyHttpContract("verify:" + c.getValue(), res);
            assertThat(env.path("error").asText()).isEqualTo(c.getValue());
        }
        assertThat(JsonResultComparator.equalsStrict(before, LibraryStateExporter.read(dataSource))).isTrue();
    }

    @Test
    void saveDraftExpectedTextEnforcesOptimisticConcurrencyAndReadBackMatchesVerbatim() throws Exception {
        String seedJson = """
                {
                  "designs": [
                    {
                      "name": "防覆盖保存设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/ns/item",
                          "name": "初版草稿名",
                          "sentence": "{x}。",
                          "fields": [
                            { "identifier": "x", "name": "字段甲", "quantity": "必填", "type": "def/core/text", "description": "甲" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        // 1) 从详情读出加载基线 canonical_text
        JsonNode loadedDetail = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/item")
                        .param("view", "draft"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        String baseCanonical = loadedDetail.get("canonical_text").textValue();
        assertThat(baseCanonical).contains("初版草稿名");

        // 2) 核验修改并携带匹配的 expected_text 保存成功，随后读回 canonical_text 与核验文本逐字一致
        ObjectNode modifiedEntry = MAPPER.readValue("""
                {
                  "identifier": "def/ns/item",
                  "name": "二版草稿名",
                  "description": "新增描述",
                  "sentence": "{x}。",
                  "fields": [
                    { "identifier": "x", "name": "字段甲", "quantity": "必填", "type": "def/core/text", "description": "甲" }
                  ]
                }
                """, ObjectNode.class);
        ObjectNode verifyReq = NF.objectNode();
        verifyReq.put("mode", "save");
        verifyReq.put("design", "防覆盖保存设计");
        verifyReq.set("entry", modifiedEntry);
        JsonNode verifyBody = MAPPER.readTree(mockMvc.perform(post("/api/type-library/drafts/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(verifyReq)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        String expectedNewCanonical = verifyBody.get("canonical_text").textValue();

        ObjectNode saveReq = NF.objectNode();
        saveReq.put("design", "防覆盖保存设计");
        saveReq.set("entry", modifiedEntry);
        saveReq.put("expected_text", baseCanonical);
        mockMvc.perform(put("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(saveReq)))
                .andExpect(status().isOk());

        JsonNode readBack = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/item")
                        .param("view", "draft"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        assertThat(readBack.get("canonical_text").textValue()).isEqualTo(expectedNewCanonical);

        // 3) 再次携带过期的 baseCanonical 保存另一份改动 → 409 DRAFT_CHANGED，且库状态不变
        JsonNode stateAfterFirstSave = LibraryStateExporter.read(dataSource);
        ObjectNode staleEntry = modifiedEntry.deepCopy();
        staleEntry.put("name", "试图静默覆盖的三版名");
        ObjectNode staleSaveReq = NF.objectNode();
        staleSaveReq.put("design", "防覆盖保存设计");
        staleSaveReq.set("entry", staleEntry);
        staleSaveReq.put("expected_text", baseCanonical);

        MvcResult conflictRes = mockMvc.perform(put("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(staleSaveReq)))
                .andExpect(status().isConflict())
                .andReturn();
        ObjectNode conflictEnv = toCapabilityEnvelopeAndVerifyHttpContract("save:DRAFT_CHANGED", conflictRes);
        assertThat(conflictEnv.path("error").asText()).isEqualTo("DRAFT_CHANGED");
        assertThat(JsonResultComparator.equalsStrict(stateAfterFirstSave, LibraryStateExporter.read(dataSource))).isTrue();
    }

    @Test
    void deleteDraftExpectedTextAndAbandonDesignExpectedDraftsEnforceOptimisticConcurrency() throws Exception {
        String seedJson = """
                {
                  "designs": [
                    {
                      "name": "防覆盖删除与放弃",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/ns/first",
                          "name": "第一项",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "一" }
                          ]
                        },
                        {
                          "identifier": "def/ns/second",
                          "name": "第二项",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "空进行中设计",
                      "status": "进行中"
                    }
                  ]
                }
                """;
        JsonNode initialState = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        String firstCanonical = MAPPER.readTree(mockMvc.perform(get("/api/type-library/types/detail")
                        .param("name", "def/ns/first")
                        .param("view", "draft"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8))
                .get("canonical_text").textValue();

        // 1) 删除草稿：expected_text 不一致 → 409 DRAFT_CHANGED，库状态不变
        ObjectNode badDelReq = NF.objectNode();
        badDelReq.put("design", "防覆盖删除与放弃");
        badDelReq.put("identifier", "def/ns/first");
        badDelReq.put("expected_text", firstCanonical.replace("第一项", "旧版名称"));
        MvcResult badDelRes = mockMvc.perform(post("/api/type-library/drafts/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(badDelReq)))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(toCapabilityEnvelopeAndVerifyHttpContract("del:DRAFT_CHANGED", badDelRes).path("error").asText())
                .isEqualTo("DRAFT_CHANGED");
        assertThat(JsonResultComparator.equalsStrict(initialState, LibraryStateExporter.read(dataSource))).isTrue();

        // 2) 放弃设计：expected_drafts 顺序不符或数量不符 → 409 DESIGN_CHANGED，库状态不变
        for (List<String> wrongList : List.of(
                List.of("def/ns/second", "def/ns/first"),
                List.of("def/ns/first"),
                List.<String>of()
        )) {
            ObjectNode badAbandon = NF.objectNode();
            badAbandon.put("design", "防覆盖删除与放弃");
            ArrayNode arr = badAbandon.putArray("expected_drafts");
            wrongList.forEach(arr::add);
            MvcResult badAbRes = mockMvc.perform(post("/api/type-library/designs/abandon")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(badAbandon)))
                    .andExpect(status().isConflict())
                    .andReturn();
            assertThat(toCapabilityEnvelopeAndVerifyHttpContract("abandon:DESIGN_CHANGED", badAbRes)
                    .path("error").asText()).isEqualTo("DESIGN_CHANGED");
            assertThat(JsonResultComparator.equalsStrict(initialState, LibraryStateExporter.read(dataSource))).isTrue();
        }

        // 3) 删除草稿：expected_text 一致 → 200 成功删除 def/ns/first
        ObjectNode okDelReq = NF.objectNode();
        okDelReq.put("design", "防覆盖删除与放弃");
        okDelReq.put("identifier", "def/ns/first");
        okDelReq.put("expected_text", firstCanonical);
        mockMvc.perform(post("/api/type-library/drafts/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(okDelReq)))
                .andExpect(status().isOk());

        // 4) 放弃设计：expected_drafts 与删除后的剩余草稿 ["def/ns/second"] 一致 → 200 成功放弃
        ObjectNode okAbandon = NF.objectNode();
        okAbandon.put("design", "防覆盖删除与放弃");
        okAbandon.putArray("expected_drafts").add("def/ns/second");
        mockMvc.perform(post("/api/type-library/designs/abandon")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(okAbandon)))
                .andExpect(status().isOk());

        // 5) 空设计 expected_drafts: [] 一致 → 200 成功放弃
        ObjectNode emptyAbandon = NF.objectNode();
        emptyAbandon.put("design", "空进行中设计");
        emptyAbandon.putArray("expected_drafts");
        mockMvc.perform(post("/api/type-library/designs/abandon")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(emptyAbandon)))
                .andExpect(status().isOk());
    }

    @Test
    void optimisticConcurrencyBasisFieldsRejectInvalidFormatsWithExactErrorCodes() throws Exception {
        String validEntry = "{\"identifier\":\"def/ns/x\",\"name\":\"名\",\"sentence\":\"{v}。\",\"fields\":[{\"identifier\":\"v\",\"name\":\"值\",\"quantity\":\"必填\",\"type\":\"def/core/text\"}]}";

        // PUT /drafts expected_text 格式校验
        List<Map.Entry<String, String>> saveCases = List.of(
                Map.entry("{\"design\":\"甲\",\"entry\":" + validEntry + ",\"expected_text\":null}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"entry\":" + validEntry + ",\"expected_text\":123}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"entry\":" + validEntry + ",\"expected_text\":\"   \\n  \"}", "FORMAT_VALUE_INVALID")
        );
        for (Map.Entry<String, String> c : saveCases) {
            MvcResult res = mockMvc.perform(put("/api/type-library/drafts")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(c.getKey()))
                    .andReturn();
            assertThat(toCapabilityEnvelopeAndVerifyHttpContract("saveFmt", res).path("error").asText())
                    .isEqualTo(c.getValue());
        }

        // POST /drafts/delete expected_text 格式校验
        List<Map.Entry<String, String>> deleteCases = List.of(
                Map.entry("{\"design\":\"甲\",\"identifier\":\"def/ns/x\",\"expected_text\":null}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"identifier\":\"def/ns/x\",\"expected_text\":false}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"identifier\":\"def/ns/x\",\"expected_text\":\"\"}", "FORMAT_VALUE_INVALID")
        );
        for (Map.Entry<String, String> c : deleteCases) {
            MvcResult res = mockMvc.perform(post("/api/type-library/drafts/delete")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(c.getKey()))
                    .andReturn();
            assertThat(toCapabilityEnvelopeAndVerifyHttpContract("delFmt", res).path("error").asText())
                    .isEqualTo(c.getValue());
        }

        // POST /designs/abandon expected_drafts 格式校验
        List<Map.Entry<String, String>> abandonCases = List.of(
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":null}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":\"not_array\"}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[null]}", "FORMAT_STRUCTURE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[123]}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[\"  \"]}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[\"def/core/text\"]}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[\"def/ns/x@1\"]}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[\"{dyn}\"]}", "FORMAT_VALUE_INVALID"),
                Map.entry("{\"design\":\"甲\",\"expected_drafts\":[\"def/ns/x\",\"def/ns/x\"]}", "FORMAT_VALUE_INVALID")
        );
        for (Map.Entry<String, String> c : abandonCases) {
            MvcResult res = mockMvc.perform(post("/api/type-library/designs/abandon")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(c.getKey()))
                    .andReturn();
            assertThat(toCapabilityEnvelopeAndVerifyHttpContract("abandonFmt", res).path("error").asText())
                    .isEqualTo(c.getValue());
        }
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("docs/design/types/samples.json"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("未找到仓库根目录");
    }

    // ==================== 内部辅助 ====================

    private record QueryCheckCounts(int getDesigns, int getDesignDetail, int getVersions) {
    }

    private QueryCheckCounts verifyThreeQueryEndpointsAgainstAfterState(
            String caseId,
            JsonNode after,
            List<String> failures
    ) throws Exception {
        int designsCalls = 0;
        int detailCalls = 0;
        int versionsCalls = 0;

        // 1) GET /designs 与 after.designs 逐项及顺序一致
        MvcResult designsRes = mockMvc.perform(get("/api/type-library/designs"))
                .andExpect(status().isOk())
                .andReturn();
        designsCalls++;
        JsonNode actualDesigns = MAPPER.readTree(designsRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
        ObjectNode expectedDesignsRoot = NF.objectNode();
        ArrayNode expectedDesignsArr = expectedDesignsRoot.putArray("designs");
        for (JsonNode d : after.get("designs")) {
            ObjectNode summary = NF.objectNode();
            summary.set("name", d.get("name"));
            if (d.has("description")) {
                summary.set("description", d.get("description"));
            }
            summary.set("status", d.get("status"));
            int draftCount = d.has("types") ? d.get("types").size() : 0;
            summary.put("draft_count", draftCount);
            expectedDesignsArr.add(summary);
        }
        if (!JsonResultComparator.equalsStrict(expectedDesignsRoot, actualDesigns)) {
            failures.add(caseId + " GET /designs 与 after.designs 不一致:\n期望: "
                    + JsonResultComparator.formatJson(expectedDesignsRoot)
                    + "\n实际: " + JsonResultComparator.formatJson(actualDesigns));
        }

        // 2) after.designs 里每个设计调用 GET /designs/detail 比对
        for (JsonNode d : after.get("designs")) {
            String designName = d.get("name").textValue();
            MvcResult detailRes = mockMvc.perform(get("/api/type-library/designs/detail")
                            .param("name", designName))
                    .andExpect(status().isOk())
                    .andReturn();
            detailCalls++;
            JsonNode actualDetail = MAPPER.readTree(detailRes.getResponse().getContentAsString(StandardCharsets.UTF_8));

            ObjectNode expectedDesignObj = NF.objectNode();
            expectedDesignObj.set("name", d.get("name"));
            if (d.has("description")) {
                expectedDesignObj.set("description", d.get("description"));
            }
            expectedDesignObj.set("status", d.get("status"));
            if (d.has("types")) {
                expectedDesignObj.set("types", d.get("types").deepCopy());
            } else {
                expectedDesignObj.putArray("types");
            }
            if (d.has("cascade_causes")) {
                expectedDesignObj.set("cascade_causes", d.get("cascade_causes").deepCopy());
            }
            ObjectNode expectedDetailRoot = NF.objectNode();
            expectedDetailRoot.set("design", expectedDesignObj);

            if (!JsonResultComparator.equalsStrict(expectedDetailRoot, actualDetail)) {
                failures.add(caseId + " GET /designs/detail (" + designName + ") 与 after 不一致:\n期望: "
                        + JsonResultComparator.formatJson(expectedDetailRoot)
                        + "\n实际: " + JsonResultComparator.formatJson(actualDetail));
            }
        }

        // 3) after.finalized 里出现的每个类型全名调用 GET /versions 比对（after.finalized 已按 (identifier, version) 升序）
        Map<String, ArrayNode> versionsByType = new LinkedHashMap<>();
        for (JsonNode fin : after.get("finalized")) {
            String ident = fin.get("identifier").textValue();
            versionsByType.computeIfAbsent(ident, k -> NF.arrayNode()).add(fin.deepCopy());
        }
        for (Map.Entry<String, ArrayNode> entry : versionsByType.entrySet()) {
            String ident = entry.getKey();
            MvcResult verRes = mockMvc.perform(get("/api/type-library/versions")
                            .param("identifier", ident))
                    .andExpect(status().isOk())
                    .andReturn();
            versionsCalls++;
            JsonNode actualVersions = MAPPER.readTree(verRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
            ObjectNode strippedActual = ((ObjectNode) actualVersions).deepCopy();
            JsonNode versArr = strippedActual.get("versions");
            if (versArr != null && versArr.isArray()) {
                for (JsonNode vItem : versArr) {
                    String finAt = vItem.path("finalized_at").asText(null);
                    if (!TypeLibraryReadCrossVerifier.isValidStoredDateTimeText(finAt)) {
                        failures.add(caseId + " GET /versions (" + ident + ") 缺少合法 finalized_at: " + vItem);
                    }
                    if (vItem.isObject()) {
                        ((ObjectNode) vItem).remove("finalized_at");
                    }
                }
            }

            ObjectNode expectedVersionsRoot = NF.objectNode();
            expectedVersionsRoot.put("identifier", ident);
            expectedVersionsRoot.set("versions", entry.getValue());

            if (!JsonResultComparator.equalsStrict(expectedVersionsRoot, strippedActual)) {
                failures.add(caseId + " GET /versions (" + ident + ") 剥离 finalized_at 后与 after.finalized 不一致:\n期望: "
                        + JsonResultComparator.formatJson(expectedVersionsRoot)
                        + "\n实际: " + JsonResultComparator.formatJson(strippedActual));
            }
        }

        return new QueryCheckCounts(designsCalls, detailCalls, versionsCalls);
    }

    private TypeLibraryReadCrossVerifier.ReadClient buildMockMvcReadClient() {
        return new TypeLibraryReadCrossVerifier.ReadClient() {
            @Override
            public JsonNode getTypes() throws Exception {
                MvcResult res = mockMvc.perform(get("/api/type-library/types"))
                        .andExpect(status().isOk())
                        .andReturn();
                return MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
            }

            @Override
            public JsonNode getTypeDetail(String name, String view) throws Exception {
                MockHttpServletRequestBuilder req = get("/api/type-library/types/detail").param("name", name);
                if (view != null) {
                    req = req.param("view", view);
                }
                MvcResult res = mockMvc.perform(req)
                        .andExpect(status().isOk())
                        .andReturn();
                return MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
            }

            @Override
            public HttpLikeResponse previewDesign(String designName) throws Exception {
                ObjectNode body = NF.objectNode();
                body.put("design", designName);
                MvcResult res = mockMvc.perform(post("/api/type-library/designs/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(MAPPER.writeValueAsBytes(body)))
                        .andReturn();
                JsonNode respJson = MAPPER.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
                return new HttpLikeResponse(res.getResponse().getStatus(), respJson);
            }
        };
    }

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

        Integer expectedStatus = DOC_ERROR_STATUS_TABLE.get(errorCode);
        assertThat(expectedStatus)
                .as(caseId + " 出现了文档错误码状态码表之外的错误码: " + errorCode)
                .isNotNull();
        assertThat(status)
                .as(caseId + " 错误码 " + errorCode + " 对应的 HTTP 状态码与文档表不符")
                .isEqualTo(expectedStatus);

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

    // ==================== 计划 2.9b：预演按概念视角与定稿依据校验测试 ====================

    @Test
    void previewWithIncludeConceptsReturnsStructuredConceptDetailsAndRuntimeDynamicFields() throws Exception {
        resetCleanLibraryWithBuiltins();
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/p9b/ext_val",
                      "version": 1,
                      "name": "外部基元",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "文本值", "quantity": "必填", "type": "def/core/text", "description": "基础文本" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "设计29b预演",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/p9b/composite",
                          "name": "复合概念",
                          "sentence": "{ext} {spec} {dyn}。",
                          "fields": [
                            { "identifier": "ext", "name": "外部", "quantity": "必填", "type": "def/p9b/ext_val@1" },
                            { "identifier": "spec", "name": "定义", "quantity": "必填", "type": "def/p9b/val_spec" },
                            { "identifier": "dyn", "name": "动态值", "quantity": "必填", "type": "{spec.vdef}", "description": "动态值说明" }
                          ]
                        },
                        {
                          "identifier": "def/p9b/val_spec",
                          "name": "值规格",
                          "sentence": "{vdef}。",
                          "fields": [
                            { "identifier": "vdef", "name": "值定义字段", "quantity": "必填", "type": "def/core/value_type_def", "description": "说明" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        JsonNode initialState = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        // 1. 不传 include_concepts 时保持原有返回体不含 concepts
        String defaultPreviewStr = mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"设计29b预演\"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        JsonNode defaultPreview = MAPPER.readTree(defaultPreviewStr);
        assertThat(defaultPreview.has("concepts")).isFalse();
        assertThat(defaultPreview.path("finalized").asBoolean()).isTrue();

        // 2. include_concepts: true 时按设计内顺序（composite 在前、val_spec 在后）返回各概念审阅详情
        String richPreviewStr = mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"设计29b预演\",\"include_concepts\":true}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        JsonNode richPreview = MAPPER.readTree(richPreviewStr);
        assertThat(richPreview.path("finalized").asBoolean()).isTrue();
        assertThat(richPreview.path("design").asText()).isEqualTo("设计29b预演");
        JsonNode concepts = richPreview.get("concepts");
        assertThat(concepts).hasSize(2);

        JsonNode c0 = concepts.get(0);
        assertThat(c0.path("identifier").asText()).isEqualTo("def/p9b/composite");
        assertThat(c0.path("target_version").asInt()).isEqualTo(1);
        assertThat(c0.path("check_result").path("passed").asBoolean()).isTrue();
        assertThat(c0.path("check_result").path("other_draft_error_count").asInt()).isZero();
        assertThat(c0.path("canonical_text").asText()).contains("\"identifier\": \"def/p9b/composite\"");
        // V2 锁定后 definition 中的同设计引用 def/p9b/val_spec 已带 @1
        assertThat(c0.path("definition").path("fields").get(1).path("type").asText())
                .isEqualTo("def/p9b/val_spec@1");
        assertThat(c0.path("sentence_display").asText()).isEqualTo("{外部} {定义} {动态值}。");

        // 引用的静态类型：外部 def/p9b/ext_val@1 + 同设计 def/p9b/val_spec@1
        assertThat(c0.path("referenced_types")).hasSize(2);
        assertThat(c0.path("referenced_types").get(0).path("target").asText()).isEqualTo("def/p9b/ext_val@1");
        assertThat(c0.path("referenced_types").get(0).path("in_design").asBoolean()).isFalse();
        assertThat(c0.path("referenced_types").get(1).path("target").asText()).isEqualTo("def/p9b/val_spec@1");
        assertThat(c0.path("referenced_types").get(1).path("in_design").asBoolean()).isTrue();

        // 动态字段 S16 解析：指向 def/p9b/val_spec@1#vdef（值类型定义）
        assertThat(c0.path("dynamic_fields")).hasSize(1);
        JsonNode df = c0.path("dynamic_fields").get(0);
        assertThat(df.path("field_identifier").asText()).isEqualTo("dyn");
        assertThat(df.path("path").asText()).isEqualTo("spec.vdef");
        assertThat(df.path("runtime_check").asBoolean()).isTrue();
        assertThat(df.path("kind").asText()).isEqualTo("VALUE_DEF");
        assertThat(df.path("kind_label").asText()).isEqualTo("值类型定义");
        assertThat(df.path("source_owner").asText()).isEqualTo("def/p9b/val_spec");
        assertThat(df.path("source_owner_version").asInt()).isEqualTo(1);
        assertThat(df.path("source_field").asText()).isEqualTo("vdef");

        // 预演不改库
        assertThat(JsonResultComparator.equalsStrict(initialState, LibraryStateExporter.read(dataSource))).isTrue();
    }

    @Test
    void finalizeWithExpectedSucceedsAndRejectsStaleStatesInSingleTransaction() throws Exception {
        resetCleanLibraryWithBuiltins();
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/fin9b/ext",
                      "version": 1,
                      "name": "外部项",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "初版" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "依据定稿设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/fin9b/consumer",
                          "name": "消费项",
                          "sentence": "{e}。",
                          "fields": [
                            { "identifier": "e", "name": "外", "quantity": "必填", "type": "def/fin9b/ext@1" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "外部分支升级",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/fin9b/ext",
                          "name": "外部项二",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二版" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        // 1. 预演「依据定稿设计」拿到 expected
        JsonNode preview1 = MAPPER.readTree(mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"依据定稿设计\",\"include_concepts\":true}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        assertThat(preview1.path("finalized").asBoolean()).isTrue();
        ArrayNode expectedArr = buildExpectedArrayFromPreview(preview1);

        // 2. 草稿内容变了 → 带原 expected 定稿报 409 FINALIZE_PREVIEW_STALE，库状态不变
        ObjectNode modifiedDraftBody = NF.objectNode();
        modifiedDraftBody.put("design", "依据定稿设计");
        ObjectNode modifiedEntry = (ObjectNode) preview1.get("concepts").get(0).get("definition").deepCopy();
        modifiedEntry.put("name", "消费项已修改");
        modifiedDraftBody.set("entry", modifiedEntry);
        mockMvc.perform(put("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(modifiedDraftBody)))
                .andExpect(status().isOk());

        JsonNode afterDraftEdit = LibraryStateExporter.read(dataSource);
        ObjectNode staleFin1 = NF.objectNode().put("design", "依据定稿设计");
        staleFin1.set("expected", expectedArr.deepCopy());
        MvcResult r1 = mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(staleFin1)))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(toCapabilityEnvelopeAndVerifyHttpContract("fin:draft_changed", r1).path("error").asText())
                .isEqualTo("FINALIZE_PREVIEW_STALE");
        assertThat(JsonResultComparator.equalsStrict(afterDraftEdit, LibraryStateExporter.read(dataSource))).isTrue();

        // 3. 把草稿改回原样，然后给设计新加一份草稿（清单变了）→ 报 409 FINALIZE_PREVIEW_STALE，库状态不变
        ObjectNode revertDraftBody = NF.objectNode().put("design", "依据定稿设计");
        revertDraftBody.set("entry", preview1.get("concepts").get(0).get("definition").deepCopy());
        mockMvc.perform(put("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(revertDraftBody)))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "design": "依据定稿设计",
                                  "entry": {
                                    "identifier": "def/fin9b/extra",
                                    "name": "额外草稿",
                                    "sentence": "{x}。",
                                    "fields": [
                                      { "identifier": "x", "name": "甲", "quantity": "必填", "type": "def/core/text", "description": "无" }
                                    ]
                                  }
                                }
                                """))
                .andExpect(status().isOk());

        JsonNode afterExtraAdded = LibraryStateExporter.read(dataSource);
        MvcResult r2 = mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(staleFin1)))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(toCapabilityEnvelopeAndVerifyHttpContract("fin:list_changed", r2).path("error").asText())
                .isEqualTo("FINALIZE_PREVIEW_STALE");
        assertThat(JsonResultComparator.equalsStrict(afterExtraAdded, LibraryStateExporter.read(dataSource))).isTrue();

        // 删除额外草稿恢复到与 expected 一致的草稿清单
        mockMvc.perform(post("/api/type-library/drafts/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"依据定稿设计\",\"identifier\":\"def/fin9b/extra\"}"))
                .andExpect(status().isOk());

        // 4. 目标版本号不匹配（假传 version: 99）→ 报 409 FINALIZE_PREVIEW_STALE，且库状态不变
        JsonNode beforeWrongVer = LibraryStateExporter.read(dataSource);
        ObjectNode wrongVerBody = NF.objectNode().put("design", "依据定稿设计");
        ArrayNode wrongVerArr = expectedArr.deepCopy();
        ((ObjectNode) wrongVerArr.get(0)).put("version", 99);
        wrongVerBody.set("expected", wrongVerArr);
        MvcResult r3 = mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(wrongVerBody)))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(toCapabilityEnvelopeAndVerifyHttpContract("fin:wrong_ver", r3).path("error").asText())
                .isEqualTo("FINALIZE_PREVIEW_STALE");
        assertThat(JsonResultComparator.equalsStrict(beforeWrongVer, LibraryStateExporter.read(dataSource))).isTrue();

        // 5. 期间外部类型 def/fin9b/ext 定稿出 @2，使消费者写 ext@1 不满足 V3 → 报 409 FINALIZE_PREVIEW_STALE，状态不变
        mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"外部分支升级\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.finalized").value(true));

        JsonNode beforeV3Fail = LibraryStateExporter.read(dataSource);
        MvcResult r4 = mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(staleFin1)))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(toCapabilityEnvelopeAndVerifyHttpContract("fin:v3_stale", r4).path("error").asText())
                .isEqualTo("FINALIZE_PREVIEW_STALE");
        assertThat(JsonResultComparator.equalsStrict(beforeV3Fail, LibraryStateExporter.read(dataSource))).isTrue();

        // 6. 把消费者改为引用 ext@2 并重新预演，再携带新 expected 定稿 → 200 成功
        ObjectNode updatedConsumer = (ObjectNode) preview1.get("concepts").get(0).get("definition").deepCopy();
        ((ObjectNode) updatedConsumer.get("fields").get(0)).put("type", "def/fin9b/ext@2");
        ObjectNode updateReq = NF.objectNode().put("design", "依据定稿设计");
        updateReq.set("entry", updatedConsumer);
        mockMvc.perform(put("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(updateReq)))
                .andExpect(status().isOk());

        JsonNode preview2 = MAPPER.readTree(mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"依据定稿设计\",\"include_concepts\":true}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        ObjectNode okFin = NF.objectNode().put("design", "依据定稿设计");
        okFin.set("expected", buildExpectedArrayFromPreview(preview2));
        mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(okFin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.finalized").value(true))
                .andExpect(jsonPath("$.versions[0].identifier").value("def/fin9b/consumer"))
                .andExpect(jsonPath("$.versions[0].version").value(1));
    }

    @Test
    void finalizeWithExpectedSucceedsWhenOnlyCascadeOutcomeChanges() throws Exception {
        resetCleanLibraryWithBuiltins();
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/cas9b/low",
                      "version": 1,
                      "name": "底层",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "初版" }
                      ]
                    },
                    {
                      "identifier": "def/cas9b/up",
                      "version": 1,
                      "name": "上层",
                      "sentence": "{l}。",
                      "fields": [
                        { "identifier": "l", "name": "底层", "quantity": "必填", "type": "def/cas9b/low@1" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "改底层",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/cas9b/low",
                          "name": "底层改",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "新版" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "另起草稿改上层",
                      "status": "进行中"
                    }
                  ]
                }
                """;
        LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        // 1. 预演「改底层」时，上层在级联中本来是“已升级”
        JsonNode preview = MAPPER.readTree(mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"改底层\",\"include_concepts\":true}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        assertThat(preview.path("cascade").get(0).path("result").asText()).isEqualTo("已升级");

        // 2. 期间别人给 def/cas9b/up 建了进行中草稿（仅改变级联结果为“已有草稿”，本设计 def/cas9b/low 不变）
        mockMvc.perform(post("/api/type-library/drafts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"另起草稿改上层\",\"identifier\":\"def/cas9b/up\"}"))
                .andExpect(status().isOk());

        // 3. 携带原 expected 定稿「改底层」：因级联不参与 expected 比对，应 200 定稿成功，实际级联反映最新“已有草稿”
        ObjectNode finReq = NF.objectNode().put("design", "改底层");
        finReq.set("expected", buildExpectedArrayFromPreview(preview));
        MvcResult res = mockMvc.perform(post("/api/type-library/designs/finalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(finReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.finalized").value(true))
                .andExpect(jsonPath("$.versions[0].identifier").value("def/cas9b/low"))
                .andExpect(jsonPath("$.versions[0].version").value(2))
                .andExpect(jsonPath("$.cascade[0].identifier").value("def/cas9b/up"))
                .andExpect(jsonPath("$.cascade[0].result").value("已有草稿"))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void finalizeExpectedAndPreviewIncludeConceptsValidateParameters() throws Exception {
        resetCleanLibraryWithBuiltins();
        for (String badPreview : List.of(
                "{\"design\":\"d\",\"include_concepts\":null}",
                "{\"design\":\"d\",\"include_concepts\":\"true\"}",
                "{\"design\":\"d\",\"include_concepts\":1}"
        )) {
            MvcResult r = mockMvc.perform(post("/api/type-library/designs/preview")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badPreview))
                    .andExpect(status().isBadRequest())
                    .andReturn();
            String code = toCapabilityEnvelopeAndVerifyHttpContract("prev:bad:" + badPreview, r).path("error").asText();
            assertThat(code).startsWith("FORMAT_");
        }

        for (String badFin : List.of(
                "{\"design\":\"d\",\"expected\":null}",
                "{\"design\":\"d\",\"expected\":\"not_arr\"}",
                "{\"design\":\"d\",\"expected\":[null]}",
                "{\"design\":\"d\",\"expected\":[{}]}",
                "{\"design\":\"d\",\"expected\":[{\"identifier\":\"def/a/b\",\"canonical_text\":\"x\",\"version\":1,\"check_passed\":true,\"extra\":1}]}",
                "{\"design\":\"d\",\"expected\":[{\"identifier\":\"def/a/b@1\",\"canonical_text\":\"x\",\"version\":1,\"check_passed\":true}]}",
                "{\"design\":\"d\",\"expected\":[{\"identifier\":\"def/a/b\",\"canonical_text\":\"x\",\"version\":0,\"check_passed\":true}]}",
                "{\"design\":\"d\",\"expected\":[{\"identifier\":\"def/a/b\",\"canonical_text\":\"x\",\"version\":1,\"check_passed\":\"yes\"}]}",
                "{\"design\":\"d\",\"expected\":[{\"identifier\":\"def/a/b\",\"canonical_text\":\"x\",\"version\":1,\"check_passed\":true},{\"identifier\":\"def/a/b\",\"canonical_text\":\"y\",\"version\":1,\"check_passed\":true}]}"
        )) {
            MvcResult r = mockMvc.perform(post("/api/type-library/designs/finalize")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badFin))
                    .andExpect(status().isBadRequest())
                    .andReturn();
            String code = toCapabilityEnvelopeAndVerifyHttpContract("fin:bad:" + badFin, r).path("error").asText();
            assertThat(code).startsWith("FORMAT_");
        }
    }

    @Test
    void previewEmptyOpenDesignReturns409DesignEmptyWithAndWithoutIncludeConcepts() throws Exception {
        resetCleanLibraryWithBuiltins();
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/emp9b/item",
                      "version": 1,
                      "name": "基线已定稿项",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "基线" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "空进行中预演设计",
                      "status": "进行中"
                    }
                  ]
                }
                """;
        JsonNode before = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        MvcResult defaultRes = mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"空进行中预演设计\"}"))
                .andExpect(status().isConflict())
                .andReturn();
        ObjectNode defaultEnv = toCapabilityEnvelopeAndVerifyHttpContract("preview:empty:default", defaultRes);

        MvcResult falseRes = mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"空进行中预演设计\",\"include_concepts\":false}"))
                .andExpect(status().isConflict())
                .andReturn();
        ObjectNode falseEnv = toCapabilityEnvelopeAndVerifyHttpContract("preview:empty:false", falseRes);

        MvcResult withConceptsRes = mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"空进行中预演设计\",\"include_concepts\":true}"))
                .andExpect(status().isConflict())
                .andReturn();
        ObjectNode withConceptsEnv = toCapabilityEnvelopeAndVerifyHttpContract("preview:empty:concepts", withConceptsRes);

        assertThat(defaultEnv.path("error").asText()).isEqualTo("DESIGN_EMPTY");
        assertThat(withConceptsRes.getResponse().getStatus())
                .isEqualTo(defaultRes.getResponse().getStatus())
                .isEqualTo(falseRes.getResponse().getStatus())
                .isEqualTo(409);
        assertThat(withConceptsEnv.path("error").asText())
                .isEqualTo(defaultEnv.path("error").asText())
                .isEqualTo(falseEnv.path("error").asText())
                .isEqualTo("DESIGN_EMPTY");
        assertThat(JsonResultComparator.equalsStrict(before, LibraryStateExporter.read(dataSource))).isTrue();
    }

    @Test
    void previewWithIncludeConceptsStrippedOfDesignAndConceptsStrictlyEqualsDefaultPreview() throws Exception {
        resetCleanLibraryWithBuiltins();
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/eq9b/low_ok",
                      "version": 1,
                      "name": "可自动升版底层",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "初版" }
                      ]
                    },
                    {
                      "identifier": "def/eq9b/up_ok",
                      "version": 1,
                      "name": "自动级联上层",
                      "sentence": "{l}。",
                      "fields": [
                        { "identifier": "l", "name": "底层", "quantity": "必填", "type": "def/eq9b/low_ok@1" }
                      ]
                    },
                    {
                      "identifier": "def/eq9b/up_has_draft",
                      "version": 1,
                      "name": "已有草稿上层",
                      "sentence": "{l}。",
                      "fields": [
                        { "identifier": "l", "name": "底层", "quantity": "必填", "type": "def/eq9b/low_ok@1" }
                      ]
                    },
                    {
                      "identifier": "def/eq9b/low_break",
                      "version": 1,
                      "name": "改类型底层",
                      "sentence": "{v}。",
                      "fields": [
                        { "identifier": "v", "name": "数值", "quantity": "必填", "type": "def/core/number", "description": "初版数值" }
                      ]
                    },
                    {
                      "identifier": "def/eq9b/up_fail",
                      "version": 1,
                      "name": "级联失败上层",
                      "sentence": "{l}。",
                      "fields": [
                        { "identifier": "l", "name": "底层", "quantity": "必填", "type": "def/eq9b/low_break@1" }
                      ],
                      "type_checks": [
                        { "scope": "本身", "form": "表达式", "content": "{l.v} 不高于 100" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "通过且有级联预演设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/eq9b/low_ok",
                          "name": "可自动升版底层二版",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二版说明" }
                          ]
                        },
                        {
                          "identifier": "def/eq9b/low_break",
                          "name": "改类型底层二版",
                          "sentence": "{v}。",
                          "fields": [
                            { "identifier": "v", "name": "改为文本", "quantity": "必填", "type": "def/core/text", "description": "二版文本" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "旁路持有上层草稿",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/eq9b/up_has_draft",
                          "name": "正在改的上层",
                          "sentence": "{l}。",
                          "fields": [
                            { "identifier": "l", "name": "底层", "quantity": "必填", "type": "def/eq9b/low_ok@1" }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "静态检查不通过预演设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/eq9b/bad_one",
                          "name": "类型不匹配草稿",
                          "sentence": "{n}。",
                          "fields": [
                            {
                              "identifier": "n",
                              "name": "数",
                              "quantity": "必填",
                              "type": "def/core/number",
                              "description": "数值说明",
                              "field_checks": [
                                { "scope": "本身", "form": "表达式", "content": "{n} 等于 \\"文字\\"" }
                              ]
                            }
                          ]
                        },
                        {
                          "identifier": "def/eq9b/bad_two",
                          "name": "未补齐引用草稿",
                          "sentence": "{m}。",
                          "fields": [
                            { "identifier": "m", "name": "缺失", "quantity": "必填", "type": "def/eq9b/missing_type" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        JsonNode initialState = LibraryStateSeeder.seed(dataSource, MAPPER.readTree(seedJson));

        // 场景一：定稿通过且有级联（含已升级、已有草稿、检查不通过与 cascade_design）
        JsonNode passDefault = MAPPER.readTree(mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"通过且有级联预演设计\"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        ObjectNode passWithConcepts = (ObjectNode) MAPPER.readTree(
                mockMvc.perform(post("/api/type-library/designs/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"design\":\"通过且有级联预演设计\",\"include_concepts\":true}"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString(StandardCharsets.UTF_8));

        assertThat(passDefault.path("finalized").asBoolean()).isTrue();
        assertThat(passDefault.path("cascade")).isNotEmpty();
        assertThat(passDefault.path("cascade_design").asText()).isEqualTo("级联：通过且有级联预演设计");
        assertThat(passWithConcepts.path("design").asText()).isEqualTo("通过且有级联预演设计");
        assertThat(passWithConcepts.path("concepts")).hasSize(2);

        ObjectNode passStripped = passWithConcepts.deepCopy();
        passStripped.remove("design");
        passStripped.remove("concepts");
        assertThat(JsonResultComparator.equalsStrict(passDefault, passStripped))
                .as("定稿通过且有级联场景：去掉 design 与 concepts 后应与默认预演严格相等")
                .isTrue();
        assertThat(JsonResultComparator.equalsStrict(initialState, LibraryStateExporter.read(dataSource))).isTrue();

        // 场景二：定稿不通过（含多份草稿的多条静态检查错误）
        JsonNode failDefault = MAPPER.readTree(mockMvc.perform(post("/api/type-library/designs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"design\":\"静态检查不通过预演设计\"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        ObjectNode failWithConcepts = (ObjectNode) MAPPER.readTree(
                mockMvc.perform(post("/api/type-library/designs/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"design\":\"静态检查不通过预演设计\",\"include_concepts\":true}"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString(StandardCharsets.UTF_8));

        assertThat(failDefault.path("finalized").asBoolean()).isFalse();
        assertThat(failDefault.path("errors")).hasSize(2);
        assertThat(failWithConcepts.path("design").asText()).isEqualTo("静态检查不通过预演设计");
        assertThat(failWithConcepts.path("concepts")).hasSize(2);

        ObjectNode failStripped = failWithConcepts.deepCopy();
        failStripped.remove("design");
        failStripped.remove("concepts");
        assertThat(JsonResultComparator.equalsStrict(failDefault, failStripped))
                .as("定稿不通过场景：去掉 design 与 concepts 后应与默认预演严格相等")
                .isTrue();
        assertThat(JsonResultComparator.equalsStrict(initialState, LibraryStateExporter.read(dataSource))).isTrue();
    }

    private static ArrayNode buildExpectedArrayFromPreview(JsonNode previewResp) {
        ArrayNode arr = NF.arrayNode();
        for (JsonNode c : previewResp.get("concepts")) {
            ObjectNode item = NF.objectNode();
            item.put("identifier", c.get("identifier").asText());
            item.put("canonical_text", c.get("canonical_text").asText());
            item.put("version", c.get("target_version").asInt());
            item.put("check_passed", c.get("check_result").get("passed").asBoolean());
            arr.add(item);
        }
        return arr;
    }
}
