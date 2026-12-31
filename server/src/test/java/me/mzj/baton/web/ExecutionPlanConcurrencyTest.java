package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import me.mzj.baton.ai.AiConfigManagementService;
import me.mzj.baton.ai.AiConfigManagementService.InstanceUpsertCommand;
import me.mzj.baton.ai.AiConfigManagementService.ProviderUpsertCommand;
import me.mzj.baton.ai.model.ProviderConfigView;
import me.mzj.baton.execution.ExecutionPlanApiErrorCode;
import me.mzj.baton.execution.ExecutionPlanApiException;
import me.mzj.baton.execution.ExecutionPlanService;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.link.ExecutionPlanValidator;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.typelibrary.TypeLibraryApiException;
import me.mzj.baton.typelibrary.TypeLibraryLock;
import me.mzj.baton.typelibrary.TypeLibraryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 跨模块共享公平锁（{@link TypeLibraryLock}）并发测试（计划 3.4）：
 * <ol>
 *   <li>核对 Spring 容器中 {@link TypeLibraryService} 与 {@link ExecutionPlanService} 持有完全同一个公平锁单例；</li>
 *   <li>多线程并发交替执行类型库新建设计/定稿多层自动级联升版/标为不再推荐，以及执行计划预览、准备保存、列表、详情读取与作废，
 *       断言零 500/零 SQLException、{@code run_ident} 序号与标识严格连续唯一无跳号无碰撞、每次读取计划均通过
 *       {@link ExecutionPlanValidator#validate(JsonNode, boolean)} 全层校验、已落库快照在并发升版与作废后 100% 逐字节不变。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:baton_exec_concurrency_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
public class ExecutionPlanConcurrencyTest {

    private static final String ISOLATED_DB_NAME = "baton_exec_concurrency_test";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private TypeLibraryService typeLibraryService;

    @Autowired
    private ExecutionPlanService executionPlanService;

    @Autowired
    private TypeLibraryLock containerLock;

    @Autowired
    private AiConfigManagementService aiConfigManagementService;

    @BeforeEach
    void verifyIsolatedH2Guard() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            assertThat(meta.getDatabaseProductName()).isEqualToIgnoringCase("H2");
            assertThat(meta.getURL()).startsWith("jdbc:h2:mem:").contains(ISOLATED_DB_NAME);
        }
    }

    @Test
    void typeLibraryServiceAndExecutionPlanServiceShareExactSameFairLock() {
        assertSame(containerLock, typeLibraryService.sharedLock(),
                "TypeLibraryService 必须注入容器唯一的 TypeLibraryLock 实例");
        assertSame(containerLock, executionPlanService.sharedLock(),
                "ExecutionPlanService 必须注入与 TypeLibraryService 完全相同的 TypeLibraryLock 实例");
        assertThat(containerLock.isFair()).as("共享锁必须启用公平模式 ReentrantLock(true)").isTrue();
    }

    @Test
    void concurrentTypeLibraryFinalizeDeprecateAndExecutionPreviewPrepareReadVoidNeverTearOrCorrupt() throws Exception {
        CrossModuleExecutionConcurrencyVerifier.ConcurrencyClient mockMvcClient =
                new CrossModuleExecutionConcurrencyVerifier.ConcurrencyClient() {
                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult postJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(post(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult putJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(put(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutions(String status)
                            throws Exception {
                        var req = get("/api/executions");
                        if (status != null) {
                            req = req.param("status", status);
                        }
                        return parseMvcResult(mockMvc.perform(req).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionDetail(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/detail")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionPlan(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/plan")
                                .param("execution_id", executionId)).andReturn());
                    }
                };

        String summary = CrossModuleExecutionConcurrencyVerifier.verify(
                dataSource,
                mockMvcClient,
                12,
                "H2(MockMvc)"
        );
        System.out.println("[ExecutionPlanConcurrencyTest] " + summary);
        assertThat(summary).contains("零撕裂、零异常、标识严格连续唯一、快照 100% 逐字节不变");
    }

    @Test
    void concurrentStartResumeRuntimeReadAndTypeLibraryMutationsNeverDeadlockOrTear() throws Exception {
        CrossModuleRuntimeConcurrencyVerifier.RuntimeConcurrencyClient mockMvcRuntimeClient =
                new CrossModuleRuntimeConcurrencyVerifier.RuntimeConcurrencyClient() {
                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult postJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(post(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult putJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(put(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutions(String status)
                            throws Exception {
                        var req = get("/api/executions");
                        if (status != null) {
                            req = req.param("status", status);
                        }
                        return parseMvcResult(mockMvc.perform(req).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionDetail(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/detail")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionPlan(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/plan")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionRuntime(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/runtime")
                                .param("execution_id", executionId)).andReturn());
                    }
                };

        String summary = CrossModuleRuntimeConcurrencyVerifier.verifyAll(
                dataSource,
                mockMvcRuntimeClient,
                baseUrl -> registerDefaultOpenAiStubModel(aiConfigManagementService, baseUrl),
                6,
                8,
                "H2(MockMvc)"
        );
        System.out.println("[ExecutionPlanConcurrencyTest] " + summary);
        assertThat(summary).contains("并发双启动互斥、跨模块运行态读写零死锁零撕裂与 V9 快照不变性全部通过");
    }

    @Test
    void concurrentAnswerAndMarkMissingTempWithRuntimeReadsNeverTear() throws Exception {
        CrossModuleRuntimeConcurrencyVerifier.RuntimeConcurrencyClient mockMvcRuntimeClient =
                new CrossModuleRuntimeConcurrencyVerifier.RuntimeConcurrencyClient() {
                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult postJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(post(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult putJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(put(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutions(String status)
                            throws Exception {
                        var req = get("/api/executions");
                        if (status != null) {
                            req = req.param("status", status);
                        }
                        return parseMvcResult(mockMvc.perform(req).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionDetail(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/detail")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionPlan(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/plan")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionRuntime(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/runtime")
                                .param("execution_id", executionId)).andReturn());
                    }
                };

        String summary = CrossModuleRuntimeConcurrencyVerifier.verifyConcurrentGuideAnswerAndMissingTemp(
                dataSource,
                mockMvcRuntimeClient,
                baseUrl -> registerDefaultOpenAiStubModel(aiConfigManagementService, baseUrl),
                3,
                "H2(MockMvc)"
        );
        System.out.println("[ExecutionPlanConcurrencyTest] " + summary);
        assertThat(summary).contains("并发回答与记暂缺严格 1 胜 1 报 409、运行态快照读取零死锁零撕裂");
    }

    @Test
    void concurrentConfirmMissingTempWithRuntimeReadsNeverTear() throws Exception {
        CrossModuleRuntimeConcurrencyVerifier.RuntimeConcurrencyClient mockMvcRuntimeClient =
                new CrossModuleRuntimeConcurrencyVerifier.RuntimeConcurrencyClient() {
                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult postJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(post(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult putJson(String path, ObjectNode body)
                            throws Exception {
                        byte[] raw = MAPPER.writeValueAsBytes(body);
                        MvcResult res = mockMvc.perform(put(path)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(raw))
                                .andReturn();
                        return parseMvcResult(res);
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutions(String status)
                            throws Exception {
                        var req = get("/api/executions");
                        if (status != null) {
                            req = req.param("status", status);
                        }
                        return parseMvcResult(mockMvc.perform(req).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionDetail(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/detail")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionPlan(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/plan")
                                .param("execution_id", executionId)).andReturn());
                    }

                    @Override
                    public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionRuntime(String executionId)
                            throws Exception {
                        return parseMvcResult(mockMvc.perform(get("/api/executions/runtime")
                                .param("execution_id", executionId)).andReturn());
                    }
                };

        String summary = CrossModuleRuntimeConcurrencyVerifier.verifyConcurrentConfirmMissingTemp(
                dataSource,
                mockMvcRuntimeClient,
                baseUrl -> registerDefaultOpenAiStubModel(aiConfigManagementService, baseUrl),
                3,
                "H2(MockMvc)"
        );
        System.out.println("[ExecutionPlanConcurrencyTest] " + summary);
        assertThat(summary).contains("并发暂缺人工确认（确认完成 vs 放弃及重复确认）严格 1 胜其余报 409、运行态快照读取零死锁零撕裂");
    }

    public static void registerDefaultOpenAiStubModel(
            AiConfigManagementService managementService,
            String stubBaseUrl
    ) {
        ProviderConfigView provider = managementService.createProvider(new ProviderUpsertCommand(
                "local-openai-stub",
                "本地确定性 OpenAI HTTP 桩",
                "openai",
                stubBaseUrl,
                "stub-local-api-key-123456",
                false,
                null,
                30,
                2048,
                true,
                "仅绑定 127.0.0.1 回环端口，零外部网络请求"
        ));
        managementService.createInstance(new InstanceUpsertCommand(
                "local-openai-default",
                "本地确定性默认模型实例",
                provider.id(),
                "gpt-4o-mini-stub",
                true,
                true,
                "步骤 5.9 测试默认启用模型"
        ));
    }

    private static CrossModuleExecutionConcurrencyVerifier.ApiCallResult parseMvcResult(MvcResult res)
            throws Exception {
        int status = res.getResponse().getStatus();
        String text = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode json = MAPPER.readTree(text);
        return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(status, json);
    }

    /**
     * 跨模块公平锁并发读写核对器（供 H2 MockMvc 与真实临时 MySQL 直接服务调用同源复用）。
     */
    public static final class CrossModuleExecutionConcurrencyVerifier {

        public record ApiCallResult(int status, JsonNode body) {
        }

        public interface ConcurrencyClient {
            ApiCallResult postJson(String path, ObjectNode body) throws Exception;

            ApiCallResult putJson(String path, ObjectNode body) throws Exception;

            ApiCallResult getExecutions(String status) throws Exception;

            ApiCallResult getExecutionDetail(String executionId) throws Exception;

            ApiCallResult getExecutionPlan(String executionId) throws Exception;
        }

        private CrossModuleExecutionConcurrencyVerifier() {
        }

        public static ConcurrencyClient directServiceClient(
                TypeLibraryService typeService,
                ExecutionPlanService execService
        ) {
            return new ConcurrencyClient() {
                @Override
                public ApiCallResult postJson(String path, ObjectNode body) throws Exception {
                    byte[] raw = MAPPER.writeValueAsBytes(body);
                    try {
                        ObjectNode ok = switch (path) {
                            case "/api/type-library/designs" -> typeService.createDesign(raw);
                            case "/api/type-library/drafts" -> typeService.createDraft(raw);
                            case "/api/type-library/designs/finalize" -> typeService.finalizeDesign(raw);
                            case "/api/type-library/versions/deprecate" -> typeService.deprecateVersion(raw);
                            case "/api/executions/preview" -> execService.preview(raw);
                            case "/api/executions/prepare" -> execService.prepare(raw);
                            case "/api/executions/void" -> execService.voidExecution(raw);
                            default -> throw new IllegalArgumentException("未知 POST 路径: " + path);
                        };
                        return new ApiCallResult(200, ok);
                    } catch (TypeLibraryApiException ex) {
                        return errorResult(ex.status().value(), ex.errorCode(), ex.getMessage());
                    } catch (ExecutionPlanApiException ex) {
                        return errorResult(ex.status().value(), ex.errorCode(), ex.getMessage());
                    }
                }

                @Override
                public ApiCallResult putJson(String path, ObjectNode body) throws Exception {
                    byte[] raw = MAPPER.writeValueAsBytes(body);
                    try {
                        if ("/api/type-library/drafts".equals(path)) {
                            return new ApiCallResult(200, typeService.saveDraft(raw));
                        }
                        throw new IllegalArgumentException("未知 PUT 路径: " + path);
                    } catch (TypeLibraryApiException ex) {
                        return errorResult(ex.status().value(), ex.errorCode(), ex.getMessage());
                    }
                }

                @Override
                public ApiCallResult getExecutions(String status) {
                    try {
                        return new ApiCallResult(200, execService.listExecutions(status));
                    } catch (ExecutionPlanApiException ex) {
                        return errorResult(ex.status().value(), ex.errorCode(), ex.getMessage());
                    }
                }

                @Override
                public ApiCallResult getExecutionDetail(String executionId) {
                    try {
                        return new ApiCallResult(200, execService.getExecutionDetail(executionId));
                    } catch (ExecutionPlanApiException ex) {
                        return errorResult(ex.status().value(), ex.errorCode(), ex.getMessage());
                    }
                }

                @Override
                public ApiCallResult getExecutionPlan(String executionId) {
                    try {
                        return new ApiCallResult(200, execService.getExecutionPlan(executionId));
                    } catch (ExecutionPlanApiException ex) {
                        return errorResult(ex.status().value(), ex.errorCode(), ex.getMessage());
                    }
                }

                private ApiCallResult errorResult(int status, String code, String message) {
                    ObjectNode err = MAPPER.createObjectNode();
                    err.put("error", code);
                    err.put("message", message);
                    return new ApiCallResult(status, err);
                }
            };
        }

        public static String verify(
                DataSource dataSource,
                ConcurrencyClient client,
                int evolutionRounds,
                String engineLabel
        ) throws Exception {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            }
            new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());

            // 预置三层依赖树：def/conc/leaf@1 <- def/conc/mid@1 <- def/conc/entry@1
            seedInitialThreeLayerTypes(client);

            AtomicInteger latestVersion = new AtomicInteger(1);
            AtomicBoolean writerFinished = new AtomicBoolean(false);
            ConcurrentHashMap<String, String> savedSnapshots = new ConcurrentHashMap<>();
            CopyOnWriteArrayList<String> createdExecutionIds = new CopyOnWriteArrayList<>();
            AtomicInteger previewCalls = new AtomicInteger();
            AtomicInteger prepareSuccessCount = new AtomicInteger();
            AtomicInteger staleConflictCount = new AtomicInteger();
            AtomicInteger planReadChecks = new AtomicInteger();
            AtomicInteger voidSuccessCount = new AtomicInteger();

            CyclicBarrier startGate = new CyclicBarrier(4);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                // 线程 1：持续演进 leaf -> 触发 mid、entry 自动级联升版，并将上一版 leaf 标为不再推荐
                Callable<Void> libraryEvolutionTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    try {
                        for (int r = 1; r <= evolutionRounds; r++) {
                            String designName = "并发演进_" + r;
                            ObjectNode createDesign = MAPPER.createObjectNode();
                            createDesign.put("name", designName);
                            expectOk(client.postJson("/api/type-library/designs", createDesign), "createDesign");

                            ObjectNode createDraft = MAPPER.createObjectNode();
                            createDraft.put("design", designName);
                            createDraft.put("identifier", "def/conc/leaf");
                            expectOk(client.postJson("/api/type-library/drafts", createDraft), "createDraft");

                            ObjectNode saveDraft = MAPPER.createObjectNode();
                            saveDraft.put("design", designName);
                            saveDraft.set("entry", buildLeafEntry("并发演进第" + (r + 1) + "版说明"));
                            expectOk(client.putJson("/api/type-library/drafts", saveDraft), "saveDraft");

                            ObjectNode finReq = MAPPER.createObjectNode();
                            finReq.put("design", designName);
                            ApiCallResult finRes = client.postJson("/api/type-library/designs/finalize", finReq);
                            expectOk(finRes, "finalizeDesign");
                            assertThat(finRes.body().path("finalized").asBoolean()).isTrue();
                            int newVer = r + 1;
                            latestVersion.set(newVer);

                            ObjectNode depReq = MAPPER.createObjectNode();
                            depReq.put("name", "def/conc/leaf@" + r);
                            expectOk(client.postJson("/api/type-library/versions/deprecate", depReq), "deprecate");
                        }
                    } finally {
                        writerFinished.set(true);
                    }
                    return null;
                };

                // 线程 2：并发对最新或历史版本执行 preview + 带确认依据 prepare
                Callable<Void> previewAndPrepareTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    int seq = 0;
                    while (!writerFinished.get() || seq < evolutionRounds * 2) {
                        seq++;
                        int maxVer = latestVersion.get();
                        int chosenVer = (seq % 2 == 0) ? maxVer : Math.max(1, maxVer - 1);
                        String targetEntry = "def/conc/entry@" + chosenVer;

                        ObjectNode prevReq = MAPPER.createObjectNode();
                        prevReq.put("entry_type", targetEntry);
                        ApiCallResult prevRes = client.postJson("/api/executions/preview", prevReq);
                        expectOk(prevRes, "preview");
                        previewCalls.incrementAndGet();
                        assertThat(prevRes.body().path("linked").asBoolean()).isTrue();
                        ExecutionPlanValidator.validate(prevRes.body().get("plan"), true);
                        String previewPlanJson = prevRes.body().get("plan_json").asText();

                        ObjectNode prepReq = buildPreparePayload("conc_stage_" + seq, targetEntry, previewPlanJson);
                        ApiCallResult prepRes = client.postJson("/api/executions/prepare", prepReq);
                        if (prepRes.status() == 200) {
                            String execId = prepRes.body().path("execution").path("execution_id").asText();
                            String savedJson = prepRes.body().path("plan_json").asText();
                            assertThat(savedJson).isEqualTo(previewPlanJson);
                            ExecutionPlanValidator.validate(prepRes.body().get("plan"), true);
                            savedSnapshots.put(execId, savedJson);
                            createdExecutionIds.add(execId);
                            prepareSuccessCount.incrementAndGet();
                        } else {
                            // 仅允许预览后 leaf@chosenVer 恰好被线程 1 标为不再推荐触发 409 PLAN_PREVIEW_STALE
                            assertThat(prepRes.status()).isEqualTo(409);
                            assertThat(prepRes.body().path("error").asText())
                                    .isEqualTo(ExecutionPlanApiErrorCode.PLAN_PREVIEW_STALE.name());
                            staleConflictCount.incrementAndGet();
                        }
                    }
                    return null;
                };

                // 线程 3：高频读取列表与全部已保存快照，逐次做全层结构核验与逐字节不变核对
                Callable<Void> snapshotReaderTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    int loops = 0;
                    while (!writerFinished.get() || loops < 10) {
                        loops++;
                        ApiCallResult listRes = client.getExecutions(null);
                        expectOk(listRes, "listExecutions");
                        assertThat(listRes.body().path("executions").isArray()).isTrue();

                        for (Map.Entry<String, String> entry : savedSnapshots.entrySet()) {
                            ApiCallResult planRes = client.getExecutionPlan(entry.getKey());
                            expectOk(planRes, "getExecutionPlan(" + entry.getKey() + ")");
                            ExecutionPlanValidator.validate(planRes.body().get("plan"), true);
                            assertThat(planRes.body().path("plan_json").asText())
                                    .as("并发演进与作废期间已存快照必须逐字节不变: " + entry.getKey())
                                    .isEqualTo(entry.getValue());
                            planReadChecks.incrementAndGet();
                        }
                    }
                    return null;
                };

                // 线程 4：并发读取当前状态确认依据并作废部分执行，验证防覆盖与作废后快照保留
                Callable<Void> voidExecutionTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    int cursor = 0;
                    while (!writerFinished.get() || cursor < createdExecutionIds.size()) {
                        int size = createdExecutionIds.size();
                        if (cursor >= size) {
                            Thread.yield();
                            continue;
                        }
                        String execId = createdExecutionIds.get(cursor);
                        cursor += 2; // 每隔一条作废一条，同时保留已就绪与已作废两类记录
                        ApiCallResult detailRes = client.getExecutionDetail(execId);
                        expectOk(detailRes, "getExecutionDetail(" + execId + ")");
                        JsonNode execNode = detailRes.body().get("execution");
                        if ("已结束".equals(execNode.path("status").asText())) {
                            continue;
                        }
                        ObjectNode voidReq = MAPPER.createObjectNode();
                        voidReq.put("execution_id", execId);
                        ObjectNode expCur = MAPPER.createObjectNode();
                        expCur.put("stage", execNode.path("stage").asText());
                        expCur.put("entry_type", execNode.path("entry_type").asText());
                        expCur.put("status", execNode.path("status").asText());
                        voidReq.set("expected_current", expCur);

                        ApiCallResult voidRes = client.postJson("/api/executions/void", voidReq);
                        assertThat(voidRes.status()).isEqualTo(200);
                        assertThat(voidRes.body().path("execution").path("status").asText()).isEqualTo("已结束");
                        assertThat(voidRes.body().path("execution").path("outcome").asText()).isEqualTo("已作废");
                        voidSuccessCount.incrementAndGet();

                        ApiCallResult afterVoidPlan = client.getExecutionPlan(execId);
                        expectOk(afterVoidPlan, "getExecutionPlanAfterVoid(" + execId + ")");
                        assertThat(afterVoidPlan.body().path("plan_json").asText())
                                .isEqualTo(savedSnapshots.get(execId));
                    }
                    return null;
                };

                List<Future<Void>> futures = List.of(
                        pool.submit(libraryEvolutionTask),
                        pool.submit(previewAndPrepareTask),
                        pool.submit(snapshotReaderTask),
                        pool.submit(voidExecutionTask)
                );
                for (Future<Void> f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            int totalPrepared = prepareSuccessCount.get();
            assertThat(totalPrepared).isGreaterThanOrEqualTo(evolutionRounds);
            assertThat(savedSnapshots).hasSize(totalPrepared);
            assertThat(voidSuccessCount.get()).isPositive();
            assertThat(planReadChecks.get()).isPositive();

            // 终态数据库不变量核对：run_ident 严格 1..K 连续无跳号无碰撞，所有 409 回滚零标识消耗
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT seq, ident FROM run_ident ORDER BY seq ASC");
                 ResultSet rs = ps.executeQuery()) {
                List<String> actualIdents = new ArrayList<>();
                long expectedSeq = 1L;
                while (rs.next()) {
                    assertThat(rs.getLong(1)).isEqualTo(expectedSeq);
                    assertThat(rs.getString(2)).isEqualTo(String.format("r%02d", expectedSeq));
                    actualIdents.add(rs.getString(2));
                    expectedSeq++;
                }
                assertThat(actualIdents).hasSize(totalPrepared);
            }

            // 终态全部已保存快照二次逐条逐字节核对
            for (Map.Entry<String, String> entry : savedSnapshots.entrySet()) {
                ApiCallResult planRes = client.getExecutionPlan(entry.getKey());
                expectOk(planRes, "finalCheck(" + entry.getKey() + ")");
                ExecutionPlanValidator.validate(planRes.body().get("plan"), true);
                assertThat(planRes.body().path("plan_json").asText()).isEqualTo(entry.getValue());
            }

            return String.format(
                    "%s 跨模块公平锁并发核对通过：演进 %d 轮，preview %d 次，prepare 成功 %d 次（过期拦截 %d 次零标识消耗），作废 %d 次，快照读取校验 %d 次，零撕裂、零异常、标识严格连续唯一、快照 100%% 逐字节不变",
                    engineLabel,
                    evolutionRounds,
                    previewCalls.get(),
                    totalPrepared,
                    staleConflictCount.get(),
                    voidSuccessCount.get(),
                    planReadChecks.get()
            );
        }

        private static void seedInitialThreeLayerTypes(ConcurrencyClient client) throws Exception {
            ObjectNode createDesign = MAPPER.createObjectNode();
            createDesign.put("name", "初始三层基础设计");
            expectOk(client.postJson("/api/type-library/designs", createDesign), "seed.createDesign");

            for (ObjectNode entry : List.of(
                    buildLeafEntry("底层叶子初版"),
                    buildMidEntry(),
                    buildTopEntry()
            )) {
                ObjectNode req = MAPPER.createObjectNode();
                req.put("design", "初始三层基础设计");
                req.set("entry", entry);
                expectOk(client.postJson("/api/type-library/drafts", req), "seed.createDraft");
            }

            ObjectNode finReq = MAPPER.createObjectNode();
            finReq.put("design", "初始三层基础设计");
            ApiCallResult finRes = client.postJson("/api/type-library/designs/finalize", finReq);
            expectOk(finRes, "seed.finalize");
            assertThat(finRes.body().path("finalized").asBoolean()).isTrue();
        }

        private static ObjectNode buildLeafEntry(String descText) throws Exception {
            ObjectNode node = (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/conc/leaf",
                      "name": "并发底层",
                      "description": "底层说明",
                      "sentence": "{val}。",
                      "fields": [
                        {
                          "identifier": "val",
                          "name": "底层值",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "文本值"
                        }
                      ]
                    }
                    """);
            node.put("description", descText);
            return node;
        }

        private static ObjectNode buildMidEntry() throws Exception {
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/conc/mid",
                      "name": "并发中层",
                      "sentence": "{leaf_item}。",
                      "fields": [
                        {
                          "identifier": "leaf_item",
                          "name": "叶子项",
                          "quantity": "必填",
                          "type": "def/conc/leaf"
                        }
                      ]
                    }
                    """);
        }

        private static ObjectNode buildTopEntry() throws Exception {
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/conc/entry",
                      "name": "并发入口",
                      "sentence": "{title}：{mid_item}。",
                      "fields": [
                        {
                          "identifier": "title",
                          "name": "入口标题",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "标题描述"
                        },
                        {
                          "identifier": "mid_item",
                          "name": "中层项",
                          "quantity": "必填",
                          "type": "def/conc/mid"
                        }
                      ]
                    }
                    """);
        }

        private static ObjectNode buildPreparePayload(String stage, String entryType, String planJson) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("stage", stage);
            req.put("entry_type", entryType);
            ObjectNode exp = MAPPER.createObjectNode();
            exp.put("entry_type", entryType);
            exp.put("plan_json", planJson);
            req.set("expected_preview", exp);
            return req;
        }

        private static void expectOk(ApiCallResult res, String op) {
            if (res.status() != 200) {
                throw new IllegalStateException(op + " 期望 HTTP 200，实际 " + res.status() + ": " + res.body());
            }
        }
    }

    /**
     * 绑定 {@code 127.0.0.1:0} 的本地确定性 OpenAI {@code /v1/chat/completions} HTTP 桩服务器
     * （零外部网络请求，驱动真实 {@code RealModelInvocationBackend -> AiService -> OpenAiHttpClient} 全链路；
     * 类名不以 {@code Test} 结尾，符合 {@code DEC-20261221-01}）。
     */
    public static final class LocalOpenAiStub implements AutoCloseable {

        public record StubRequest(
                int callSeq,
                String model,
                String authHeader,
                String callKind,
                JsonNode input,
                String rawPrompt
        ) {
        }

        public record StubResponse(int httpStatus, String rawHttpBody) {

            public static StubResponse chatReply(String modelReplyContent) {
                ObjectNode root = MAPPER.createObjectNode();
                root.put("id", "chatcmpl-local-stub");
                root.put("object", "chat.completion");
                ArrayNode choices = MAPPER.createArrayNode();
                ObjectNode choice0 = MAPPER.createObjectNode();
                choice0.put("index", 0);
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("role", "assistant");
                msg.put("content", Objects.requireNonNull(modelReplyContent, "modelReplyContent"));
                choice0.set("message", msg);
                choice0.put("finish_reason", "stop");
                choices.add(choice0);
                root.set("choices", choices);
                return new StubResponse(200, CanonicalJsonPrinter.printCompactJsonNode(root));
            }

            public static StubResponse chatJson(JsonNode replyJson) {
                Objects.requireNonNull(replyJson, "replyJson");
                return chatReply(CanonicalJsonPrinter.printCompactJsonNode(replyJson));
            }

            public static StubResponse httpError(int httpStatus, String errorMessage) {
                ObjectNode root = MAPPER.createObjectNode();
                ObjectNode err = MAPPER.createObjectNode();
                err.put("message", errorMessage != null ? errorMessage : "stub error");
                err.put("type", "stub_upstream_error");
                root.set("error", err);
                return new StubResponse(httpStatus, CanonicalJsonPrinter.printCompactJsonNode(root));
            }
        }

        @FunctionalInterface
        public interface StubHandler {
            StubResponse handle(StubRequest request) throws Exception;
        }

        private final HttpServer server;
        private final ExecutorService executor;
        private final AtomicInteger callCounter = new AtomicInteger();
        private final CopyOnWriteArrayList<StubRequest> capturedRequests = new CopyOnWriteArrayList<>();
        private volatile StubHandler handler;

        public LocalOpenAiStub(StubHandler initialHandler) throws IOException {
            this.handler = Objects.requireNonNull(initialHandler, "initialHandler");
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            AtomicInteger threadSeq = new AtomicInteger();
            this.executor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "baton-local-openai-stub-" + threadSeq.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
            this.server.setExecutor(this.executor);
            this.server.createContext("/v1/chat/completions", this::handleChatCompletions);
            this.server.start();
        }

        public String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        public void setHandler(StubHandler newHandler) {
            this.handler = Objects.requireNonNull(newHandler, "newHandler");
        }

        public int totalHttpCalls() {
            return callCounter.get();
        }

        public List<StubRequest> capturedRequests() {
            return List.copyOf(capturedRequests);
        }

        public void clearCapturedRequests() {
            capturedRequests.clear();
            callCounter.set(0);
        }

        private void handleChatCompletions(HttpExchange exchange) throws IOException {
            try {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    writeResponse(exchange, 405, "{\"error\":{\"message\":\"method not allowed\"}}");
                    return;
                }
                byte[] reqBytes = exchange.getRequestBody().readAllBytes();
                JsonNode reqJson = MAPPER.readTree(new String(reqBytes, StandardCharsets.UTF_8));
                String model = reqJson.path("model").asText("");
                String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
                String rawPrompt = reqJson.path("messages").path(0).path("content").asText("");

                ParsedTemplatePrompt parsed = parseRenderedPrompt(rawPrompt);
                int seq = callCounter.incrementAndGet();
                StubRequest stubReq = new StubRequest(
                        seq,
                        model,
                        authHeader,
                        parsed.callKind(),
                        parsed.inputJson(),
                        rawPrompt
                );
                capturedRequests.add(stubReq);

                StubResponse resp = handler.handle(stubReq);
                writeResponse(exchange, resp.httpStatus(), resp.rawHttpBody());
            } catch (Throwable ex) {
                ObjectNode errRoot = MAPPER.createObjectNode();
                ObjectNode err = MAPPER.createObjectNode();
                err.put("message", "LocalOpenAiStub handler exception: " + ex);
                errRoot.set("error", err);
                writeResponse(exchange, 500, CanonicalJsonPrinter.printCompactJsonNode(errRoot));
            }
        }

        private static void writeResponse(HttpExchange exchange, int status, String bodyText) throws IOException {
            byte[] bytes = bodyText.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private record ParsedTemplatePrompt(String callKind, JsonNode inputJson) {
        }

        private static ParsedTemplatePrompt parseRenderedPrompt(String rawPrompt) throws IOException {
            String[] lines = rawPrompt.split("\n");
            String firstLine = lines.length > 0 ? lines[0].trim() : "";
            final String callKind;
            if (firstLine.startsWith("[baton-prompt/")) {
                int closeIdx = firstLine.indexOf(']');
                callKind = closeIdx >= 0 ? firstLine.substring(closeIdx + 1).trim() : firstLine;
            } else if (firstLine.contains("“抽取”调用模型")) {
                callKind = "抽取";
            } else if (firstLine.contains("“选择”调用模型")) {
                callKind = "选择";
            } else if (firstLine.contains("“字段校验（自然语言）”调用模型")) {
                callKind = "字段校验（自然语言）";
            } else {
                throw new IllegalStateException("无法从渲染提示词首行识别调用种类: " + firstLine);
            }

            String jsonLine = null;
            for (int i = 0; i < lines.length; i++) {
                String trimmed = lines[i].trim();
                if ("【固定输入 JSON】".equals(trimmed) || "输入 JSON：".equals(trimmed)) {
                    for (int j = i + 1; j < lines.length; j++) {
                        String candidate = lines[j].trim();
                        if (!candidate.isEmpty()) {
                            jsonLine = candidate;
                            break;
                        }
                    }
                    if (jsonLine != null) {
                        break;
                    }
                }
            }
            if (jsonLine == null) {
                throw new IllegalStateException("无法从渲染提示词定位固定输入 JSON 行: " + rawPrompt);
            }
            return new ParsedTemplatePrompt(callKind, MAPPER.readTree(jsonLine));
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    /**
     * 步骤 5.9 跨模块共享公平锁（{@link TypeLibraryLock}）执行启动、继续、运行态只读快照与类型库演进并发核对器
     * （供 H2 {@code MockMvc} 与真实临时 MySQL 直接服务调用同源复用；类名不以 {@code Test} 结尾）。
     */
    public static final class CrossModuleRuntimeConcurrencyVerifier {

        public interface RuntimeConcurrencyClient extends CrossModuleExecutionConcurrencyVerifier.ConcurrencyClient {
            CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionRuntime(String executionId)
                    throws Exception;
        }

        @FunctionalInterface
        public interface StubModelSeeder {
            void seedDefaultStubModel(String stubBaseUrl) throws Exception;
        }

        private CrossModuleRuntimeConcurrencyVerifier() {
        }

        public static RuntimeConcurrencyClient directServiceClient(
                TypeLibraryService typeService,
                ExecutionPlanService execService
        ) {
            CrossModuleExecutionConcurrencyVerifier.ConcurrencyClient base =
                    CrossModuleExecutionConcurrencyVerifier.directServiceClient(typeService, execService);
            return new RuntimeConcurrencyClient() {
                @Override
                public CrossModuleExecutionConcurrencyVerifier.ApiCallResult postJson(String path, ObjectNode body)
                        throws Exception {
                    byte[] raw = MAPPER.writeValueAsBytes(body);
                    if ("/api/executions/start".equals(path)) {
                        try {
                            return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                    200,
                                    execService.start(raw)
                            );
                        } catch (ExecutionPlanApiException ex) {
                            return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                        }
                    }
                    if ("/api/executions/resume".equals(path)) {
                        try {
                            return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                    200,
                                    execService.resume(raw)
                            );
                        } catch (ExecutionPlanApiException ex) {
                            return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                        }
                    }
                    if ("/api/executions/guide-question".equals(path)) {
                        try {
                            return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                    200,
                                    execService.guideQuestion(raw)
                            );
                        } catch (ExecutionPlanApiException ex) {
                            return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                        }
                    }
                    if ("/api/executions/answer".equals(path)) {
                        try {
                            return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                    200,
                                    execService.answer(raw)
                            );
                        } catch (ExecutionPlanApiException ex) {
                            return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                        }
                    }
                    if ("/api/executions/mark-missing-temp".equals(path)) {
                        try {
                            return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                    200,
                                    execService.markMissingTemp(raw)
                            );
                        } catch (ExecutionPlanApiException ex) {
                            return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                        }
                    }
                    if ("/api/executions/confirm-missing-temp".equals(path)) {
                        try {
                            return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                    200,
                                    execService.confirmMissingTemp(raw)
                            );
                        } catch (ExecutionPlanApiException ex) {
                            return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                        }
                    }
                    return base.postJson(path, body);
                }

                @Override
                public CrossModuleExecutionConcurrencyVerifier.ApiCallResult putJson(String path, ObjectNode body)
                        throws Exception {
                    return base.putJson(path, body);
                }

                @Override
                public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutions(String status)
                        throws Exception {
                    return base.getExecutions(status);
                }

                @Override
                public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionDetail(String executionId)
                        throws Exception {
                    return base.getExecutionDetail(executionId);
                }

                @Override
                public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionPlan(String executionId)
                        throws Exception {
                    return base.getExecutionPlan(executionId);
                }

                @Override
                public CrossModuleExecutionConcurrencyVerifier.ApiCallResult getExecutionRuntime(String executionId) {
                    try {
                        return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(
                                200,
                                execService.getExecutionRuntime(executionId)
                        );
                    } catch (ExecutionPlanApiException ex) {
                        return errorNode(ex.status().value(), ex.errorCode(), ex.getMessage());
                    }
                }

                private CrossModuleExecutionConcurrencyVerifier.ApiCallResult errorNode(
                        int status,
                        String code,
                        String message
                ) {
                    ObjectNode err = MAPPER.createObjectNode();
                    err.put("error", code);
                    err.put("message", message);
                    return new CrossModuleExecutionConcurrencyVerifier.ApiCallResult(status, err);
                }
            };
        }

        public static String verifyAll(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                int dualStartRounds,
                int evolutionRounds,
                String engineLabel
        ) throws Exception {
            Set<String> triggeredMidwayFailures = ConcurrentHashMap.newKeySet();
            try (LocalOpenAiStub stub = new LocalOpenAiStub(
                    req -> handleRuntimeConcurrencyPrompt(req, triggeredMidwayFailures)
            )) {
                // 第一部分：CyclicBarrier 双线程并发 start 竞争同一 "已就绪" 执行
                for (int round = 1; round <= dualStartRounds; round++) {
                    verifySingleDualStartRound(dataSource, client, modelSeeder, stub.baseUrl(), round);
                }

                // 第二部分：多线程跨模块并发交错（TypeLibrary 定稿升版/不再推荐 + prepare/start/resume/void/plan/runtime）
                String stressSummary = verifyInterleavedCrossModuleStress(
                        dataSource,
                        client,
                        modelSeeder,
                        stub.baseUrl(),
                        triggeredMidwayFailures,
                        evolutionRounds,
                        engineLabel
                );
                return String.format(
                        "%s 并发双启动互斥（%d 轮）与 %s；并发双启动互斥、跨模块运行态读写零死锁零撕裂与 V9 快照不变性全部通过",
                        engineLabel,
                        dualStartRounds,
                        stressSummary
                );
            }
        }

        private static void verifySingleDualStartRound(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                String stubBaseUrl,
                int round
        ) throws Exception {
            resetCleanTablesAndSeedTypesAndModel(dataSource, client, modelSeeder, stubBaseUrl);

            ObjectNode prevReq = MAPPER.createObjectNode().put("entry_type", "def/rtconc/entry@1");
            var prevRes = client.postJson("/api/executions/preview", prevReq);
            assertThat(prevRes.status()).isEqualTo(200);
            String planJson = prevRes.body().path("plan_json").asText();

            var prepRes = client.postJson(
                    "/api/executions/prepare",
                    buildPrepareBody("dual_start_s" + round, "def/rtconc/entry@1", planJson)
            );
            assertThat(prepRes.status()).isEqualTo(200);
            String execId = prepRes.body().path("execution").path("execution_id").asText();
            assertThat(execId).isEqualTo("r01");

            ObjectNode startA = buildStartBody(
                    execId,
                    "dual_start_s" + round,
                    "def/rtconc/entry@1",
                    "已就绪",
                    "【游离甲🚀】标题《甲案_" + round + "》：子项〖标题《甲案_" + round + "》叶值100〗。",
                    "补充🚀备注：甲案备注通过。"
            );
            ObjectNode startB = buildStartBody(
                    execId,
                    "dual_start_s" + round,
                    "def/rtconc/entry@1",
                    "已就绪",
                    "【游离乙🚀】标题《乙案_" + round + "》：子项〖标题《乙案_" + round + "》叶值200〗。",
                    "补充🚀备注：乙案备注通过。"
            );

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<CrossModuleExecutionConcurrencyVerifier.ApiCallResult> fa = pool.submit(() -> {
                    barrier.await(15, TimeUnit.SECONDS);
                    return client.postJson("/api/executions/start", startA);
                });
                Future<CrossModuleExecutionConcurrencyVerifier.ApiCallResult> fb = pool.submit(() -> {
                    barrier.await(15, TimeUnit.SECONDS);
                    return client.postJson("/api/executions/start", startB);
                });

                var ra = fa.get(30, TimeUnit.SECONDS);
                var rb = fb.get(30, TimeUnit.SECONDS);

                boolean aWon = ra.status() == 200;
                boolean bWon = rb.status() == 200;
                assertThat(aWon ^ bWon)
                        .as("round " + round + ": 并发双 start 必须严格 1 胜 1 败，实际 status=("
                                + ra.status() + ", " + rb.status() + ")")
                        .isTrue();

                var winner = aWon ? ra : rb;
                var loser = aWon ? rb : ra;
                assertThat(loser.status()).isEqualTo(409);
                assertThat(loser.body().path("error").asText())
                        .isEqualTo(ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name());

                assertThat(winner.body().path("execution").path("status").asText()).isEqualTo("已结束");
                assertThat(winner.body().path("execution").path("outcome").asText()).isEqualTo("完成");
                assertThat(winner.body().path("material_docs")).hasSize(2);
                assertThat(winner.body().path("instances")).hasSize(2);
                assertRuntimeSnapshotReferentialClosure(winner.body());

                var runtimeRes = client.getExecutionRuntime(execId);
                assertThat(runtimeRes.status()).isEqualTo(200);
                assertThat(runtimeRes.body().path("material_docs")).hasSize(2);
                assertThat(runtimeRes.body().path("instances")).hasSize(2);
                assertRuntimeSnapshotReferentialClosure(runtimeRes.body());

                // 严格仅分配 r01（执行/根实例）与 r02（唯一子复合实例），连续唯一无空洞
                assertRunIdentContiguousAndExactCount(dataSource, 2);
            } finally {
                pool.shutdownNow();
            }
        }

        private static String verifyInterleavedCrossModuleStress(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                String stubBaseUrl,
                Set<String> triggeredMidwayFailures,
                int evolutionRounds,
                String engineLabel
        ) throws Exception {
            triggeredMidwayFailures.clear();
            resetCleanTablesAndSeedTypesAndModel(dataSource, client, modelSeeder, stubBaseUrl);

            AtomicInteger latestVersion = new AtomicInteger(1);
            AtomicBoolean evolutionFinished = new AtomicBoolean(false);
            AtomicBoolean executionWriterFinished = new AtomicBoolean(false);
            ConcurrentHashMap<String, String> savedPlanSnapshots = new ConcurrentHashMap<>();
            CopyOnWriteArrayList<String> createdExecutionIds = new CopyOnWriteArrayList<>();

            AtomicInteger startCompletedCount = new AtomicInteger();
            AtomicInteger midwayFailThenResumeCount = new AtomicInteger();
            AtomicInteger voidCompletedCount = new AtomicInteger();
            AtomicInteger runtimeSnapshotChecks = new AtomicInteger();
            AtomicInteger planSnapshotChecks = new AtomicInteger();

            CyclicBarrier startGate = new CyclicBarrier(5);
            ExecutorService pool = Executors.newFixedThreadPool(5);
            try {
                // 线程 1：持续演进 def/rtconc/leaf -> 自动级联升版 def/rtconc/entry，并将旧版本标为不再推荐
                Callable<Void> libraryEvolutionTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    try {
                        for (int r = 1; r <= evolutionRounds; r++) {
                            String designName = "运行态并发演进_" + r;
                            expect200(client.postJson(
                                    "/api/type-library/designs",
                                    MAPPER.createObjectNode().put("name", designName)
                            ), "createDesign");
                            expect200(client.postJson(
                                    "/api/type-library/drafts",
                                    MAPPER.createObjectNode()
                                            .put("design", designName)
                                            .put("identifier", "def/rtconc/leaf")
                            ), "createDraft");
                            ObjectNode saveDraft = MAPPER.createObjectNode();
                            saveDraft.put("design", designName);
                            saveDraft.set("entry", buildRuntimeConcLeaf("第" + (r + 1) + "版并发叶子说明"));
                            expect200(client.putJson("/api/type-library/drafts", saveDraft), "saveDraft");

                            var finRes = client.postJson(
                                    "/api/type-library/designs/finalize",
                                    MAPPER.createObjectNode().put("design", designName)
                            );
                            expect200(finRes, "finalizeDesign");
                            assertThat(finRes.body().path("finalized").asBoolean()).isTrue();
                            latestVersion.set(r + 1);

                            expect200(client.postJson(
                                    "/api/type-library/versions/deprecate",
                                    MAPPER.createObjectNode().put("name", "def/rtconc/leaf@" + r)
                            ), "deprecateVersion");
                        }
                    } finally {
                        evolutionFinished.set(true);
                    }
                    return null;
                };

                // 线程 2：并发执行 preview -> prepare -> start（含中途 502 失败后携带 expected_current 调用 resume 续跑完结）
                Callable<Void> startAndResumeTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    try {
                        int seq = 0;
                        while (!evolutionFinished.get() || seq < evolutionRounds + 4) {
                            seq++;
                            int ver = Math.max(1, latestVersion.get());
                            String entryType = "def/rtconc/entry@" + ver;
                            String stage = "rt_conc_" + seq;

                            var prevRes = client.postJson(
                                    "/api/executions/preview",
                                    MAPPER.createObjectNode().put("entry_type", entryType)
                            );
                            expect200(prevRes, "preview");
                            String planJson = prevRes.body().path("plan_json").asText();

                            var prepRes = client.postJson(
                                    "/api/executions/prepare",
                                    buildPrepareBody(stage, entryType, planJson)
                            );
                            if (prepRes.status() != 200) {
                                assertThat(prepRes.status()).isEqualTo(409);
                                assertThat(prepRes.body().path("error").asText())
                                        .isEqualTo(ExecutionPlanApiErrorCode.PLAN_PREVIEW_STALE.name());
                                continue;
                            }

                            String execId = prepRes.body().path("execution").path("execution_id").asText();
                            savedPlanSnapshots.put(execId, planJson);
                            createdExecutionIds.add(execId);

                            boolean simulateMidway502 = (seq % 3 == 2);
                            String noteDoc = simulateMidway502
                                    ? "补充🚀备注：模拟首轮中断标记【MIDWAY_502_" + seq + "】通过。"
                                    : "补充🚀备注：常规批次_" + seq + "通过。";

                            ObjectNode startReq = buildStartBody(
                                    execId,
                                    stage,
                                    entryType,
                                    "已就绪",
                                    "【游离🚀_" + seq + "】标题《批次_" + seq + "》：子项〖标题《批次_" + seq + "》叶值" + (10 + seq) + "〗。",
                                    noteDoc
                            );
                            var startRes = client.postJson("/api/executions/start", startReq);
                            if (!simulateMidway502) {
                                if (startRes.status() == 200) {
                                    assertThat(startRes.body().path("execution").path("status").asText())
                                            .isEqualTo("已结束");
                                    assertThat(startRes.body().path("execution").path("outcome").asText())
                                            .isEqualTo("完成");
                                    assertRuntimeSnapshotReferentialClosure(startRes.body());
                                    startCompletedCount.incrementAndGet();
                                } else {
                                    // 仅允许与作废线程竞争时返回 409 EXECUTION_STATE_CHANGED
                                    assertThat(startRes.status()).isEqualTo(409);
                                    assertThat(startRes.body().path("error").asText())
                                            .isEqualTo(ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name());
                                }
                            } else {
                                if (startRes.status() == 502) {
                                    assertThat(startRes.body().path("error").asText())
                                            .isEqualTo("AI_INVOCATION_FAILED");
                                    ObjectNode resumeReq = buildResumeBody(execId, stage, entryType, "执行中");
                                    var resumeRes = client.postJson("/api/executions/resume", resumeReq);
                                    if (resumeRes.status() == 200) {
                                        assertThat(resumeRes.body().path("execution").path("status").asText())
                                                .isEqualTo("已结束");
                                        assertThat(resumeRes.body().path("execution").path("outcome").asText())
                                                .isEqualTo("完成");
                                        assertRuntimeSnapshotReferentialClosure(resumeRes.body());
                                        midwayFailThenResumeCount.incrementAndGet();
                                    } else {
                                        assertThat(resumeRes.status()).isEqualTo(409);
                                        assertThat(resumeRes.body().path("error").asText())
                                                .isEqualTo(ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name());
                                    }
                                } else {
                                    assertThat(startRes.status()).isEqualTo(409);
                                    assertThat(startRes.body().path("error").asText())
                                            .isEqualTo(ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name());
                                }
                            }
                        }
                    } finally {
                        executionWriterFinished.set(true);
                    }
                    return null;
                };

                // 线程 3：并发对部分未结束执行发起带确认依据的作废操作（仅抽样 seq % 3 == 0 的记录，与 start 真实竞争且不饿死续跑分支）
                Callable<Void> voidTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    int idx = 2; // 对应第 3、6、9... 条创建记录
                    while (!executionWriterFinished.get() || idx < createdExecutionIds.size()) {
                        int curSize = createdExecutionIds.size();
                        if (idx >= curSize) {
                            Thread.yield();
                            continue;
                        }
                        String targetId = createdExecutionIds.get(idx);
                        idx += 3;

                        var detailRes = client.getExecutionDetail(targetId);
                        expect200(detailRes, "getExecutionDetail(" + targetId + ")");
                        JsonNode execMeta = detailRes.body().path("execution");
                        String curStatus = execMeta.path("status").asText();
                        if ("已结束".equals(curStatus)) {
                            continue;
                        }
                        ObjectNode voidReq = MAPPER.createObjectNode();
                        voidReq.put("execution_id", targetId);
                        ObjectNode expCur = MAPPER.createObjectNode();
                        expCur.put("stage", execMeta.path("stage").asText());
                        expCur.put("entry_type", execMeta.path("entry_type").asText());
                        expCur.put("status", curStatus);
                        voidReq.set("expected_current", expCur);

                        var voidRes = client.postJson("/api/executions/void", voidReq);
                        if (voidRes.status() == 200) {
                            assertThat(voidRes.body().path("execution").path("status").asText()).isEqualTo("已结束");
                            assertThat(voidRes.body().path("execution").path("outcome").asText()).isEqualTo("已作废");
                            voidCompletedCount.incrementAndGet();
                        } else {
                            assertThat(voidRes.status()).isEqualTo(409);
                            assertThat(voidRes.body().path("error").asText())
                                    .isIn(
                                            ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name(),
                                            "EXECUTION_ALREADY_ENDED"
                                    );
                        }
                    }
                    return null;
                };

                // 线程 4：高频调用 GET /api/executions/runtime，对每次跨表快照执行严格引用闭合与零撕裂断言
                Callable<Void> runtimeReaderTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    int loops = 0;
                    while (!executionWriterFinished.get() || loops < 6) {
                        loops++;
                        for (String execId : createdExecutionIds) {
                            var rtRes = client.getExecutionRuntime(execId);
                            expect200(rtRes, "getExecutionRuntime(" + execId + ")");
                            assertRuntimeSnapshotReferentialClosure(rtRes.body());
                            runtimeSnapshotChecks.incrementAndGet();
                        }
                        Thread.yield();
                    }
                    return null;
                };

                // 线程 5：高频调用 GET /api/executions/plan，验证并发演进/启动/续跑/作废期间已存 plan_json 逐字节不变（V9）
                Callable<Void> planReaderTask = () -> {
                    startGate.await(15, TimeUnit.SECONDS);
                    int loops = 0;
                    while (!executionWriterFinished.get() || loops < 6) {
                        loops++;
                        for (Map.Entry<String, String> entry : savedPlanSnapshots.entrySet()) {
                            var planRes = client.getExecutionPlan(entry.getKey());
                            expect200(planRes, "getExecutionPlan(" + entry.getKey() + ")");
                            ExecutionPlanValidator.validate(planRes.body().get("plan"), true);
                            assertThat(planRes.body().path("plan_json").asText())
                                    .as("V9 快照不变性: " + entry.getKey())
                                    .isEqualTo(entry.getValue());
                            planSnapshotChecks.incrementAndGet();
                        }
                        Thread.yield();
                    }
                    return null;
                };

                List<Future<Void>> futures = List.of(
                        pool.submit(libraryEvolutionTask),
                        pool.submit(startAndResumeTask),
                        pool.submit(voidTask),
                        pool.submit(runtimeReaderTask),
                        pool.submit(planReaderTask)
                );
                for (Future<Void> f : futures) {
                    f.get(90, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            assertThat(startCompletedCount.get()).isPositive();
            assertThat(midwayFailThenResumeCount.get()).isPositive();
            assertThat(runtimeSnapshotChecks.get()).isPositive();
            assertThat(planSnapshotChecks.get()).isPositive();

            // 终态核对：run_ident 从 1..K 严格连续唯一无跳号无空洞，且全部已存计划快照逐字节不变
            assertRunIdentContiguousNonEmpty(dataSource);
            for (Map.Entry<String, String> entry : savedPlanSnapshots.entrySet()) {
                var planRes = client.getExecutionPlan(entry.getKey());
                expect200(planRes, "finalPlanCheck(" + entry.getKey() + ")");
                assertThat(planRes.body().path("plan_json").asText()).isEqualTo(entry.getValue());

                var rtRes = client.getExecutionRuntime(entry.getKey());
                expect200(rtRes, "finalRuntimeCheck(" + entry.getKey() + ")");
                assertRuntimeSnapshotReferentialClosure(rtRes.body());
            }

            return String.format(
                    "跨模块交错演进 %d 轮（直接启动完结 %d 笔，中途 502 续跑完结 %d 笔，并发作废 %d 笔，运行态跨表快照闭合核验 %d 次，V9 计划快照核验 %d 次）",
                    evolutionRounds,
                    startCompletedCount.get(),
                    midwayFailThenResumeCount.get(),
                    voidCompletedCount.get(),
                    runtimeSnapshotChecks.get(),
                    planSnapshotChecks.get()
            );
        }

        public static void assertRuntimeSnapshotReferentialClosure(JsonNode rt) {
            List<String> topKeys = fieldNames(rt);
            boolean hasActiveRoot = rt.has("active_root_instance_id");
            assertThat(rt.has("rendered_root")).isEqualTo(hasActiveRoot);
            boolean hasPendingConfirm = rt.has("pending_missing_confirmation");
            JsonNode exec = rt.get("execution");
            String execId = exec.path("execution_id").asText();
            String execStatus = exec.path("status").asText();

            if (!hasActiveRoot) {
                assertThat(hasPendingConfirm).isFalse();
                assertThat(topKeys).containsExactly(
                        "execution",
                        "type_metadata",
                        "material_docs",
                        "instances",
                        "problems",
                        "unassigned",
                        "annotations",
                        "ai_call_summary",
                        "ai_call_logs"
                );
                assertThat(rt.get("annotations")).isEmpty();
            } else if (hasPendingConfirm) {
                assertThat(execStatus)
                        .as("pending_missing_confirmation 仅允许在 status == 执行中 时输出")
                        .isEqualTo("执行中");
                assertThat(topKeys).containsExactly(
                        "execution",
                        "active_root_instance_id",
                        "rendered_root",
                        "pending_missing_confirmation",
                        "type_metadata",
                        "material_docs",
                        "instances",
                        "problems",
                        "unassigned",
                        "annotations",
                        "ai_call_summary",
                        "ai_call_logs"
                );
            } else {
                assertThat(topKeys).containsExactly(
                        "execution",
                        "active_root_instance_id",
                        "rendered_root",
                        "type_metadata",
                        "material_docs",
                        "instances",
                        "problems",
                        "unassigned",
                        "annotations",
                        "ai_call_summary",
                        "ai_call_logs"
                );
            }

            Map<Integer, Integer> docCharCountByNo = new HashMap<>();
            Map<Integer, String> docSourceByNo = new HashMap<>();
            int expectedDocNo = 1;
            for (JsonNode doc : rt.get("material_docs")) {
                int docNo = doc.path("doc_no").asInt();
                assertThat(docNo).isEqualTo(expectedDocNo++);
                assertThat(doc.path("doc").asText()).isEqualTo("src/d" + docNo);
                String content = doc.path("content").asText();
                int charCount = doc.path("char_count").asInt();
                assertThat(content.codePointCount(0, content.length())).isEqualTo(charCount);
                docCharCountByNo.put(docNo, charCount);
                docSourceByNo.put(docNo, doc.path("source").asText());
            }

            JsonNode typeMeta = rt.get("type_metadata");
            Map<String, JsonNode> instancesById = new HashMap<>();
            List<JsonNode> activeRoots = new ArrayList<>();
            for (JsonNode inst : rt.get("instances")) {
                String iid = inst.path("instance_id").asText();
                assertThat(inst.path("execution_id").asText()).isEqualTo(execId);
                assertThat(inst.path("rendered_sentence").asText()).isNotBlank();
                String typeName = inst.path("type").asText();
                assertThat(typeMeta.has(typeName)).as("type_metadata 须包含 " + typeName).isTrue();
                instancesById.put(iid, inst);
                if (!inst.path("voided").asBoolean() && !inst.has("parent_instance_id")) {
                    activeRoots.add(inst);
                }
                for (JsonNode mat : inst.path("materials")) {
                    assertValidMaterialPos(mat.path("position").asText(), docCharCountByNo);
                }
            }

            assertThat(activeRoots.size()).isLessThanOrEqualTo(1);
            if (activeRoots.size() == 1) {
                JsonNode activeRoot = activeRoots.getFirst();
                assertThat(hasActiveRoot).isTrue();
                assertThat(rt.path("active_root_instance_id").asText())
                        .isEqualTo(activeRoot.path("instance_id").asText());
                assertThat(rt.path("rendered_root").asText())
                        .isEqualTo(activeRoot.path("rendered_sentence").asText());
            } else {
                assertThat(hasActiveRoot).isFalse();
            }

            Set<String> problemIds = new HashSet<>();
            int expectedProbNo = 1;
            for (JsonNode prob : rt.get("problems")) {
                int pno = prob.path("problem_no").asInt();
                assertThat(pno).isEqualTo(expectedProbNo++);
                String pid = prob.path("problem_id").asText();
                assertThat(pid).isEqualTo("p" + pno);
                if (prob.has("cause_problem_id")) {
                    assertThat(problemIds).contains(prob.path("cause_problem_id").asText());
                }
                problemIds.add(pid);
                if (prob.has("candidate_sources")) {
                    for (JsonNode cs : prob.get("candidate_sources")) {
                        assertValidMaterialPos(cs.asText(), docCharCountByNo);
                    }
                }
                JsonNode judgment = prob.path("judgment");
                if (judgment.has("evidence")) {
                    for (JsonNode ev : judgment.get("evidence")) {
                        assertValidMaterialPos(ev.asText(), docCharCountByNo);
                    }
                }
            }

            for (JsonNode inst : rt.get("instances")) {
                if (inst.path("voided").asBoolean() && inst.has("voided_by")) {
                    assertThat(instancesById).containsKey(inst.path("voided_by").asText());
                }
                for (JsonNode fld : inst.path("fields")) {
                    if (fld.has("blocked_by_problem")) {
                        assertThat(problemIds).contains(fld.path("blocked_by_problem").asText());
                    }
                    if (fld.has("result")) {
                        assertResultClosure(fld.get("result"), instancesById, docCharCountByNo);
                    }
                    if (fld.has("items")) {
                        for (JsonNode item : fld.get("items")) {
                            assertResultClosure(item, instancesById, docCharCountByNo);
                        }
                    }
                }
            }

            for (JsonNode u : rt.get("unassigned")) {
                assertThat(instancesById).containsKey(u.path("instance_id").asText());
                assertValidMaterialPos(u.path("position").asText(), docCharCountByNo);
                String uStatus = u.path("status").asText();
                if ("已消去".equals(uStatus)) {
                    assertThat(u.path("eliminated").asBoolean()).isTrue();
                    assertThat(instancesById).containsKey(u.path("eliminated_by_instance_id").asText());
                    assertThat(u.path("eliminated_by_field").asText()).isNotBlank();
                } else if ("已上报".equals(uStatus)) {
                    assertThat(u.path("eliminated").asBoolean()).isFalse();
                    assertThat(problemIds).contains(u.path("reported_problem_id").asText());
                }
            }

            Set<String> seenAnnotationDocs = new HashSet<>();
            int expectedAnnNo = 1;
            for (JsonNode ann : rt.get("annotations")) {
                int annNo = ann.path("annotation_no").asInt();
                assertThat(annNo).isEqualTo(expectedAnnNo++);
                assertThat(ann.path("annotation_id").asText()).isEqualTo("a" + annNo);
                assertThat(ann.path("execution_id").asText()).isEqualTo(execId);

                String impactStatus = ann.path("impact_status").asText();
                assertThat(impactStatus).isIn("DEFAULT_LOCAL", "NO_PROPAGATE", "PROPAGATED");
                boolean hasRegen = ann.has("regen_start_instance_id");
                assertThat(ann.has("new_start_instance_id")).isEqualTo(hasRegen);

                List<String> expectedAnnKeys = new ArrayList<>(List.of(
                        "annotation_id",
                        "annotation_no",
                        "execution_id",
                        "asking_instance_id",
                        "asking_position",
                        "asking_field",
                        "problem_id",
                        "material_doc",
                        "question_text",
                        "impact_status"
                ));
                if ("PROPAGATED".equals(impactStatus)) {
                    expectedAnnKeys.add("target_instance_id");
                    expectedAnnKeys.add("target_position");
                    expectedAnnKeys.add("evidence_positions");
                }
                if ("NO_PROPAGATE".equals(impactStatus) || "PROPAGATED".equals(impactStatus)) {
                    expectedAnnKeys.add("impact_reason");
                }
                if (hasRegen) {
                    expectedAnnKeys.add("regen_start_instance_id");
                    expectedAnnKeys.add("new_start_instance_id");
                }
                assertThat(fieldNames(ann)).containsExactlyElementsOf(expectedAnnKeys);

                String askingInstId = ann.path("asking_instance_id").asText();
                JsonNode askingInst = instancesById.get(askingInstId);
                assertThat(askingInst).as("annotation asking_instance_id 须存在: " + askingInstId).isNotNull();
                assertThat(ann.path("asking_position").asText()).isEqualTo(askingInst.path("position").asText());
                String askingField = ann.path("asking_field").asText();
                assertThat(typeMeta.path(askingInst.path("type").asText()).path("fields").has(askingField))
                        .as("annotation asking_field 须已在提问类型声明: " + askingField)
                        .isTrue();

                assertThat(problemIds).contains(ann.path("problem_id").asText());

                String matDocPos = ann.path("material_doc").asText();
                MaterialPosition parsedAnnDoc = MaterialPosition.parse(matDocPos);
                assertThat(parsedAnnDoc.hasRange()).isFalse();
                assertThat(docCharCountByNo).containsKey(parsedAnnDoc.doc());
                assertThat(docSourceByNo.get(parsedAnnDoc.doc())).isEqualTo("用户补充");
                assertThat(seenAnnotationDocs.add(matDocPos))
                        .as("同执行内 material_doc 在 annotations 中须唯一: " + matDocPos)
                        .isTrue();
                assertThat(ann.path("question_text").asText()).isNotBlank();

                if ("PROPAGATED".equals(impactStatus)) {
                    String targetInstId = ann.path("target_instance_id").asText();
                    assertThat(targetInstId).isNotEqualTo(askingInstId);
                    JsonNode targetInst = instancesById.get(targetInstId);
                    assertThat(targetInst).isNotNull();
                    assertThat(ann.path("target_position").asText()).isEqualTo(targetInst.path("position").asText());
                    assertThat(ann.path("evidence_positions")).isNotEmpty();
                    for (JsonNode ev : ann.get("evidence_positions")) {
                        MaterialPosition evMp = MaterialPosition.parse(ev.asText());
                        assertThat(evMp.hasRange()).isTrue();
                        assertThat(evMp.doc()).isEqualTo(parsedAnnDoc.doc());
                        assertValidMaterialPos(ev.asText(), docCharCountByNo);
                    }
                    assertThat(ann.path("impact_reason").asText()).isNotBlank();
                } else if ("NO_PROPAGATE".equals(impactStatus)) {
                    assertThat(ann.path("impact_reason").asText()).isNotBlank();
                }

                if (hasRegen) {
                    String regenStartId = ann.path("regen_start_instance_id").asText();
                    String newStartId = ann.path("new_start_instance_id").asText();
                    assertThat(regenStartId).isNotEqualTo(newStartId);
                    String expectedRegenStart = "PROPAGATED".equals(impactStatus)
                            ? ann.path("target_instance_id").asText()
                            : askingInstId;
                    assertThat(regenStartId).isEqualTo(expectedRegenStart);
                    assertThat(instancesById).containsKey(regenStartId);
                    assertThat(instancesById).containsKey(newStartId);
                    assertThat(instancesById.get(regenStartId).path("voided").asBoolean()).isTrue();
                }
            }

            JsonNode summary = rt.get("ai_call_summary");
            JsonNode logs = rt.get("ai_call_logs");
            int total = summary.path("total_calls").asInt();
            int cacheHit = summary.path("cache_hit_calls").asInt();
            int modelInvoked = summary.path("model_invoked_calls").asInt();
            int succeeded = summary.path("succeeded_calls").asInt();
            int failed = summary.path("failed_calls").asInt();
            assertThat(logs.size()).isEqualTo(total);
            assertThat(cacheHit + modelInvoked).isEqualTo(total);
            assertThat(succeeded + failed).isEqualTo(total);

            int expectedSeq = 1;
            for (JsonNode log : logs) {
                assertThat(log.path("seq").asInt()).isEqualTo(expectedSeq++);
                long durationMs = log.path("duration_ms").asLong();
                assertThat(durationMs).isGreaterThanOrEqualTo(0L);
                if (log.path("cache_hit").asBoolean()) {
                    assertThat(durationMs).isZero();
                }
            }

            if ("已结束".equals(execStatus) && "完成".equals(exec.path("outcome").asText())) {
                assertThat(hasPendingConfirm).isFalse();
                assertThat(activeRoots).hasSize(1);
                assertThat(activeRoots.getFirst().path("status").asText()).isEqualTo("已完成");
            }

            Map<String, JsonNode> activeBusinessByPos = new HashMap<>();
            Set<String> actualActiveMissingPositions = new HashSet<>();
            for (JsonNode inst : rt.get("instances")) {
                if (inst.path("voided").asBoolean()) {
                    continue;
                }
                String typeName = inst.path("type").asText();
                if (InstRuntimeService.R6_BUILTIN_COMPOSITES.contains(typeName)) {
                    continue;
                }
                String instPos = inst.path("position").asText();
                activeBusinessByPos.put(instPos, inst);
                boolean instHasMissing = false;
                boolean instHasBlocked = false;
                boolean instHasUndecided = false;
                for (JsonNode fld : inst.path("fields")) {
                    String fStatus = fld.path("status").asText();
                    if ("暂缺".equals(fStatus)) {
                        instHasMissing = true;
                        actualActiveMissingPositions.add(instPos + "/" + fld.path("field").asText());
                        assertThat(fld.path("provided_by").asText()).isNotBlank();
                        assertThat(fld.path("provide_when").asText()).isNotBlank();
                    } else if ("受阻".equals(fStatus)) {
                        instHasBlocked = true;
                        instHasUndecided = true;
                    } else if ("待处理".equals(fStatus) || "待引导".equals(fStatus)) {
                        instHasUndecided = true;
                    }
                    if (hasPendingConfirm) {
                        assertThat(fStatus)
                                .as("输出 pending_missing_confirmation 时活跃实例不得含待处理/待引导/受阻字段")
                                .isNotIn("待处理", "待引导", "受阻");
                    }
                }
                if ("执行中".equals(execStatus) && (instHasMissing || instHasUndecided)) {
                    assertThat(inst.path("status").asText()).isEqualTo("处理中");
                }
                if ("已结束".equals(execStatus)
                        && "未完成".equals(exec.path("outcome").asText())
                        && (instHasMissing || instHasBlocked)) {
                    assertThat(inst.path("status").asText()).isEqualTo("处理中");
                }
                if ("已结束".equals(execStatus) && "完成".equals(exec.path("outcome").asText())) {
                    assertThat(inst.path("status").asText()).isEqualTo("已完成");
                }
            }

            if (hasPendingConfirm) {
                JsonNode pmc = rt.get("pending_missing_confirmation");
                assertThat(fieldNames(pmc)).containsExactly("missing_fields", "deferred_checks");

                JsonNode mfArr = pmc.get("missing_fields");
                assertThat(mfArr.isArray()).isTrue();
                assertThat(mfArr).isNotEmpty();
                Set<String> seenMf = new HashSet<>();
                for (JsonNode mfElem : mfArr) {
                    assertThat(mfElem.isTextual()).isTrue();
                    String mfPos = mfElem.asText();
                    InstancePosition parsedMf = InstancePosition.parse(mfPos);
                    assertThat(parsedMf.path()).isNotEmpty();
                    assertThat(parsedMf.path().get(parsedMf.path().size() - 1).hasId()).isFalse();
                    assertThat(seenMf.add(mfPos)).as("pending_missing_confirmation.missing_fields 不得重复").isTrue();
                    int slash = mfPos.lastIndexOf('/');
                    String hostPos = mfPos.substring(0, slash);
                    String fieldIdent = mfPos.substring(slash + 1);
                    JsonNode hostInst = activeBusinessByPos.get(hostPos);
                    assertThat(hostInst).as("missing_fields 宿主活跃实例须存在: " + mfPos).isNotNull();
                    boolean matchedMissingField = false;
                    for (JsonNode fld : hostInst.path("fields")) {
                        if (fieldIdent.equals(fld.path("field").asText())) {
                            assertThat(fld.path("status").asText()).isEqualTo("暂缺");
                            matchedMissingField = true;
                            break;
                        }
                    }
                    assertThat(matchedMissingField).isTrue();
                }
                assertThat(seenMf).isEqualTo(actualActiveMissingPositions);

                JsonNode dcArr = pmc.get("deferred_checks");
                assertThat(dcArr.isArray()).isTrue();
                Set<String> seenDc = new HashSet<>();
                for (JsonNode dcElem : dcArr) {
                    assertThat(dcElem.isTextual()).isTrue();
                    String dcPos = dcElem.asText();
                    DefPosition parsedDc = DefPosition.parse(dcPos);
                    DefMember mem = parsedDc.member();
                    assertThat((mem instanceof DefMember.TypeCheck) || (mem instanceof DefMember.FieldCheck))
                            .as("deferred_checks 元素须为类型校验或字段校验定义位置: " + dcPos)
                            .isTrue();
                    assertThat(seenDc.add(dcPos)).as("pending_missing_confirmation.deferred_checks 不得重复").isTrue();
                    int hashIdx = dcPos.indexOf('#');
                    assertThat(hashIdx).isPositive();
                    assertThat(typeMeta.has(dcPos.substring(0, hashIdx)))
                            .as("deferred_checks 所属类型须在 type_metadata 中存在: " + dcPos)
                            .isTrue();
                }
            }
        }

        private static void assertResultClosure(
                JsonNode res,
                Map<String, JsonNode> instancesById,
                Map<Integer, Integer> docCharCountByNo
        ) {
            if ("下层实例".equals(res.path("value_kind").asText())) {
                assertThat(instancesById).containsKey(res.path("child_instance_id").asText());
            }
            for (JsonNode mp : res.path("source").path("materials")) {
                assertValidMaterialPos(mp.asText(), docCharCountByNo);
            }
        }

        private static void assertValidMaterialPos(String posText, Map<Integer, Integer> docCharCountByNo) {
            MaterialPosition mp = MaterialPosition.parse(posText);
            Integer charCount = docCharCountByNo.get(mp.doc());
            assertThat(charCount).as("素材位置引用文档须存在: " + posText).isNotNull();
            if (mp.hasRange()) {
                assertThat(mp.end()).isLessThanOrEqualTo(charCount);
            }
        }

        private static LocalOpenAiStub.StubResponse handleRuntimeConcurrencyPrompt(
                LocalOpenAiStub.StubRequest req,
                Set<String> triggeredMidwayFailures
        ) {
            JsonNode in = req.input();
            String mat0 = in.path("materials").path(0).asText("");
            String matAll = collectMaterialsJoined(in.path("materials"));

            switch (req.callKind()) {
                case "抽取" -> {
                    String fieldName = in.path("field").path("name").asText("");
                    if ("标题".equals(fieldName)) {
                        int open = matAll.indexOf('《');
                        int close = matAll.indexOf('》', open + 1);
                        String titleVal = matAll.substring(open + 1, close);
                        String quote = "标题《" + titleVal + "》：";
                        return LocalOpenAiStub.StubResponse.chatJson(
                                MAPPER.createObjectNode()
                                        .put("found", true)
                                        .put("value", titleVal)
                                        .put("quote", quote)
                        );
                    }
                    if ("底层数值".equals(fieldName)) {
                        int idx = mat0.indexOf("叶值");
                        int end = idx + 2;
                        while (end < mat0.length() && Character.isDigit(mat0.charAt(end))) {
                            end++;
                        }
                        String num = mat0.substring(idx + 2, end);
                        return LocalOpenAiStub.StubResponse.chatJson(
                                MAPPER.createObjectNode()
                                        .put("found", true)
                                        .put("value", num)
                                        .put("quote", "叶值" + num)
                        );
                    }
                    if ("备注".equals(fieldName)) {
                        int markerStart = matAll.indexOf("【MIDWAY_502_");
                        if (markerStart >= 0) {
                            int markerEnd = matAll.indexOf('】', markerStart);
                            String marker = matAll.substring(markerStart, markerEnd + 1);
                            if (triggeredMidwayFailures.add(marker)) {
                                return LocalOpenAiStub.StubResponse.httpError(
                                        500,
                                        "模拟并发中途首轮上游 HTTP 500 故障 " + marker
                                );
                            }
                        }
                        for (JsonNode m : in.path("materials")) {
                            String txt = m.asText("");
                            int p = txt.indexOf("备注：");
                            if (p >= 0) {
                                int dot = txt.indexOf('。', p + 3);
                                String val = dot > p + 3 ? txt.substring(p + 3, dot) : txt.substring(p + 3);
                                return LocalOpenAiStub.StubResponse.chatJson(
                                        MAPPER.createObjectNode()
                                                .put("found", true)
                                                .put("value", val)
                                                .put("quote", "备注：" + val)
                                );
                            }
                        }
                        return LocalOpenAiStub.StubResponse.chatJson(
                                MAPPER.createObjectNode().put("found", false).put("result", "没有")
                        );
                    }
                    throw new IllegalStateException("未预期的并发测试抽取字段: " + fieldName);
                }
                case "定位出处" -> {
                    int open = matAll.indexOf('〖');
                    int close = matAll.indexOf('〗', open + 1);
                    String subQuote = matAll.substring(open + 1, close);
                    return LocalOpenAiStub.StubResponse.chatJson(
                            MAPPER.createObjectNode().put("found", true).put("quote", subQuote)
                    );
                }
                case "还原检查" -> {
                    String sentence = in.path("rendered_sentence").asText("");
                    ObjectNode out = MAPPER.createObjectNode();
                    ArrayNode covered = MAPPER.createArrayNode();
                    ArrayNode omitted = MAPPER.createArrayNode();
                    ArrayNode unassigned = MAPPER.createArrayNode();
                    if (sentence.startsWith("叶值")) {
                        int open = mat0.indexOf("标题《");
                        int close = mat0.indexOf('》', open);
                        if (open >= 0 && close > open) {
                            String dupTitleQuote = mat0.substring(open, close + 1);
                            unassigned.add(MAPPER.createObjectNode()
                                    .put("quote", dupTitleQuote)
                                    .put("reason", "子层前置标题交上层标题字段消去"));
                        }
                    } else {
                        int tOpen = mat0.indexOf("标题《");
                        int tClose = mat0.indexOf('》', tOpen);
                        if (tOpen >= 0 && tClose > tOpen) {
                            String titleVal = mat0.substring(tOpen + 3, tClose);
                            String coverChildDup = "子项〖标题《" + titleVal + "》";
                            if (mat0.contains(coverChildDup)) {
                                covered.add(MAPPER.createObjectNode()
                                        .put("field", "title")
                                        .put("quote", coverChildDup));
                            }
                        }
                        int open = mat0.indexOf("【游离");
                        int close = mat0.indexOf('】', open);
                        if (open >= 0 && close > open) {
                            unassigned.add(MAPPER.createObjectNode()
                                    .put("quote", mat0.substring(open, close + 1))
                                    .put("reason", "根级游离标注上报设计"));
                        }
                    }
                    out.set("covered", covered);
                    out.set("omitted", omitted);
                    out.set("unassigned", unassigned);
                    return LocalOpenAiStub.StubResponse.chatJson(out);
                }
                default -> throw new IllegalStateException("未预期的并发测试 AI 调用种类: " + req.callKind());
            }
        }

        private static String collectMaterialsJoined(JsonNode mats) {
            StringBuilder sb = new StringBuilder();
            if (mats != null && mats.isArray()) {
                for (JsonNode m : mats) {
                    sb.append(m.asText("")).append('\n');
                }
            }
            return sb.toString();
        }

        private static void resetCleanTablesAndSeedTypesAndModel(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                String stubBaseUrl
        ) throws Exception {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
            new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
            modelSeeder.seedDefaultStubModel(stubBaseUrl);

            String designName = "运行态并发初始设计";
            expect200(client.postJson(
                    "/api/type-library/designs",
                    MAPPER.createObjectNode().put("name", designName)
            ), "seed.createDesign");

            for (ObjectNode entry : List.of(buildRuntimeConcLeaf("初始叶子说明"), buildRuntimeConcEntry())) {
                ObjectNode draftReq = MAPPER.createObjectNode();
                draftReq.put("design", designName);
                draftReq.set("entry", entry);
                expect200(client.postJson("/api/type-library/drafts", draftReq), "seed.createDraft");
            }
            var finRes = client.postJson(
                    "/api/type-library/designs/finalize",
                    MAPPER.createObjectNode().put("design", designName)
            );
            expect200(finRes, "seed.finalize");
            assertThat(finRes.body().path("finalized").asBoolean()).isTrue();
        }

        private static ObjectNode buildRuntimeConcLeaf(String desc) throws Exception {
            ObjectNode node = (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/rtconc/leaf",
                      "name": "运行并发叶",
                      "description": "叶子说明",
                      "sentence": "叶值为{num}。",
                      "fields": [
                        {
                          "identifier": "num",
                          "name": "底层数值",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "正整数值"
                        }
                      ]
                    }
                    """);
            node.put("description", desc);
            return node;
        }

        private static ObjectNode buildRuntimeConcEntry() throws Exception {
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/rtconc/entry",
                      "name": "运行并发入口",
                      "sentence": "{title}，含{leaf_item}[，备注为{note} | ，无备注]。",
                      "fields": [
                        {
                          "identifier": "title",
                          "name": "标题",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "入口标题"
                        },
                        {
                          "identifier": "leaf_item",
                          "name": "子项",
                          "quantity": "必填",
                          "type": "def/rtconc/leaf"
                        },
                        {
                          "identifier": "note",
                          "name": "备注",
                          "quantity": "可选",
                          "type": "def/core/text",
                          "description": "补充备注"
                        }
                      ]
                    }
                    """);
        }

        private static ObjectNode buildPrepareBody(String stage, String entryType, String planJson) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("stage", stage);
            req.put("entry_type", entryType);
            ObjectNode exp = MAPPER.createObjectNode();
            exp.put("entry_type", entryType);
            exp.put("plan_json", planJson);
            req.set("expected_preview", exp);
            return req;
        }

        private static ObjectNode buildStartBody(
                String executionId,
                String stage,
                String entryType,
                String status,
                String rawDoc1,
                String rawDoc2
        ) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("execution_id", executionId);
            ObjectNode exp = MAPPER.createObjectNode();
            exp.put("stage", stage);
            exp.put("entry_type", entryType);
            exp.put("status", status);
            req.set("expected_current", exp);
            ArrayNode docs = MAPPER.createArrayNode();
            docs.add(rawDoc1);
            docs.add(MAPPER.createObjectNode()
                    .put("source", "用户补充")
                    .put("content", rawDoc2));
            req.set("raw_docs", docs);
            return req;
        }

        private static ObjectNode buildResumeBody(
                String executionId,
                String stage,
                String entryType,
                String status
        ) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("execution_id", executionId);
            ObjectNode exp = MAPPER.createObjectNode();
            exp.put("stage", stage);
            exp.put("entry_type", entryType);
            exp.put("status", status);
            req.set("expected_current", exp);
            return req;
        }

        private static void assertRunIdentContiguousAndExactCount(DataSource dataSource, int expectedCount)
                throws Exception {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT seq, ident FROM run_ident ORDER BY seq ASC");
                 ResultSet rs = ps.executeQuery()) {
                long expectedSeq = 1L;
                int count = 0;
                while (rs.next()) {
                    assertThat(rs.getLong(1)).isEqualTo(expectedSeq);
                    assertThat(rs.getString(2)).isEqualTo(RunIdentAllocator.formatCandidate(expectedSeq));
                    expectedSeq++;
                    count++;
                }
                assertThat(count).isEqualTo(expectedCount);
            }
        }

        private static void assertRunIdentContiguousNonEmpty(DataSource dataSource) throws Exception {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT seq, ident FROM run_ident ORDER BY seq ASC");
                 ResultSet rs = ps.executeQuery()) {
                long expectedSeq = 1L;
                int count = 0;
                while (rs.next()) {
                    assertThat(rs.getLong(1)).isEqualTo(expectedSeq);
                    assertThat(rs.getString(2)).isEqualTo(RunIdentAllocator.formatCandidate(expectedSeq));
                    expectedSeq++;
                    count++;
                }
                assertThat(count).isPositive();
            }
        }

        private static List<String> fieldNames(JsonNode node) {
            List<String> names = new ArrayList<>();
            for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
                names.add(it.next());
            }
            return names;
        }

        private static void expect200(CrossModuleExecutionConcurrencyVerifier.ApiCallResult res, String op) {
            if (res.status() != 200) {
                throw new IllegalStateException(op + " 期望 HTTP 200，实际 " + res.status() + ": " + res.body());
            }
        }

        /**
         * 步骤 6.2 双线程并发竞争同一待引导问题提交 {@code /answer} 或 {@code /mark-missing-temp}（覆盖双 answer 问题级防串位、
         * 双 mark-missing-temp 与 answer vs mark-missing-temp 混合竞争），伴随后台高频 {@code GET /runtime} 一致性只读快照核验。
         */
        public static String verifyConcurrentGuideAnswerAndMissingTemp(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                int roundsPerMode,
                String engineLabel
        ) throws Exception {
            try (LocalOpenAiStub stub = new LocalOpenAiStub(
                    CrossModuleRuntimeConcurrencyVerifier::handleGuideConcurrencyPrompt
            )) {
                resetCleanTablesAndSeedGuideTypesAndModel(dataSource, client, modelSeeder, stub.baseUrl());

                var prevRes = client.postJson(
                        "/api/executions/preview",
                        MAPPER.createObjectNode().put("entry_type", "def/gconc/pair@1")
                );
                expect200(prevRes, "guideConc.preview");
                String planJson = prevRes.body().path("plan_json").asText();

                AtomicInteger totalRuntimeReads = new AtomicInteger();
                AtomicInteger problemGuard409Count = new AtomicInteger();
                AtomicInteger stateChanged409Count = new AtomicInteger();

                for (int mode = 1; mode <= 3; mode++) {
                    for (int r = 1; r <= roundsPerMode; r++) {
                        String stage = "gconc_m" + mode + "_r" + r;
                        var prepRes = client.postJson(
                                "/api/executions/prepare",
                                buildPrepareBody(stage, "def/gconc/pair@1", planJson)
                        );
                        expect200(prepRes, "guideConc.prepare");
                        String execId = prepRes.body().path("execution").path("execution_id").asText();

                        // 模式 1：slot_a 与 slot_b 均缺失 -> 回答 slot_a 后执行仍保持 "执行中"，落后线程必命中 409 PROBLEM_NOT_AWAITING_GUIDE
                        // 模式 2 & 3：仅 slot_a 缺失，slot_b 已提供 -> 双 mark-missing-temp 或 answer vs mark-missing-temp 竞争
                        String initialDoc = (mode == 1)
                                ? "🚀双槽并发单_" + r + "：甲槽待补，乙槽待补。"
                                : "🚀单槽并发单_" + r + "：甲槽待补，乙值《乙已确认_" + r + "》。";

                        ObjectNode startReq = MAPPER.createObjectNode();
                        startReq.put("execution_id", execId);
                        startReq.set("expected_current", MAPPER.createObjectNode()
                                .put("stage", stage)
                                .put("entry_type", "def/gconc/pair@1")
                                .put("status", "已就绪"));
                        ArrayNode rawDocs = MAPPER.createArrayNode();
                        rawDocs.add(initialDoc);
                        startReq.set("raw_docs", rawDocs);

                        var startRes = client.postJson("/api/executions/start", startReq);
                        expect200(startRes, "guideConc.start");
                        assertThat(startRes.body().path("execution").path("status").asText()).isEqualTo("执行中");
                        assertRuntimeSnapshotReferentialClosure(startRes.body());

                        ObjectNode guideReq = MAPPER.createObjectNode();
                        guideReq.put("execution_id", execId);
                        guideReq.set("expected_current", MAPPER.createObjectNode()
                                .put("stage", stage)
                                .put("entry_type", "def/gconc/pair@1")
                                .put("status", "执行中"));
                        var guideRes = client.postJson("/api/executions/guide-question", guideReq);
                        expect200(guideRes, "guideConc.guideQuestion");
                        JsonNode guideNode = guideRes.body().path("guide");
                        String targetProbId = guideNode.path("problem_id").asText();
                        String targetField = guideNode.path("asking_field").asText();
                        String questionText = guideNode.path("question").asText();
                        assertThat(targetField).isEqualTo("slot_a");
                        assertRuntimeSnapshotReferentialClosure(guideRes.body().path("runtime"));

                        AtomicBoolean writersDone = new AtomicBoolean(false);
                        CyclicBarrier gate = new CyclicBarrier(3);
                        ExecutorService pool = Executors.newFixedThreadPool(3);
                        try {
                            final int currentMode = mode;
                            final int currentRound = r;

                            Future<CrossModuleExecutionConcurrencyVerifier.ApiCallResult> f1 = pool.submit(() -> {
                                gate.await(15, TimeUnit.SECONDS);
                                if (currentMode == 2) {
                                    return client.postJson(
                                            "/api/executions/mark-missing-temp",
                                            buildMarkMissingBody(
                                                    execId, stage, "def/gconc/pair@1", "执行中",
                                                    targetProbId, "甲组法务_" + currentRound, "本周五前"
                                            )
                                    );
                                }
                                return client.postJson(
                                        "/api/executions/answer",
                                        buildAnswerBody(
                                                execId, stage, "def/gconc/pair@1", "执行中",
                                                targetProbId, targetField, questionText,
                                                "🚀补充回答A：甲值【甲胜出A_" + currentRound + "】。"
                                        )
                                );
                            });

                            Future<CrossModuleExecutionConcurrencyVerifier.ApiCallResult> f2 = pool.submit(() -> {
                                gate.await(15, TimeUnit.SECONDS);
                                if (currentMode == 1) {
                                    return client.postJson(
                                            "/api/executions/answer",
                                            buildAnswerBody(
                                                    execId, stage, "def/gconc/pair@1", "执行中",
                                                    targetProbId, targetField, questionText,
                                                    "🚀补充回答B：甲值【甲胜出B_" + currentRound + "】。"
                                            )
                                    );
                                }
                                return client.postJson(
                                        "/api/executions/mark-missing-temp",
                                        buildMarkMissingBody(
                                                execId, stage, "def/gconc/pair@1", "执行中",
                                                targetProbId, "乙组财务_" + currentRound, "下周一前"
                                        )
                                );
                            });

                            Future<Void> readerFuture = pool.submit(() -> {
                                gate.await(15, TimeUnit.SECONDS);
                                int localReads = 0;
                                while (!writersDone.get() || localReads < 4) {
                                    var rtRes = client.getExecutionRuntime(execId);
                                    expect200(rtRes, "guideConc.runtimeRead");
                                    assertRuntimeSnapshotReferentialClosure(rtRes.body());
                                    localReads++;
                                    totalRuntimeReads.incrementAndGet();
                                }
                                return null;
                            });

                            CrossModuleExecutionConcurrencyVerifier.ApiCallResult r1;
                            CrossModuleExecutionConcurrencyVerifier.ApiCallResult r2;
                            try {
                                r1 = f1.get(30, TimeUnit.SECONDS);
                                r2 = f2.get(30, TimeUnit.SECONDS);
                            } finally {
                                writersDone.set(true);
                            }
                            readerFuture.get(30, TimeUnit.SECONDS);

                            boolean w1 = r1.status() == 200;
                            boolean w2 = r2.status() == 200;
                            assertThat(w1 ^ w2)
                                    .as("mode=" + mode + " round=" + r + ": 并发写必须严格 1 胜 1 败，实际 ("
                                            + r1.status() + ", " + r2.status() + ")")
                                    .isTrue();

                            var winner = w1 ? r1 : r2;
                            var loser = w1 ? r2 : r1;
                            assertThat(loser.status()).isEqualTo(409);
                            String errCode = loser.body().path("error").asText();
                            assertThat(errCode).isIn(
                                    "PROBLEM_NOT_AWAITING_GUIDE",
                                    ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name()
                            );
                            if ("PROBLEM_NOT_AWAITING_GUIDE".equals(errCode)) {
                                problemGuard409Count.incrementAndGet();
                            } else {
                                stateChanged409Count.incrementAndGet();
                            }

                            assertRuntimeSnapshotReferentialClosure(winner.body());
                            var finalRt = client.getExecutionRuntime(execId);
                            expect200(finalRt, "guideConc.finalRuntime");
                            assertRuntimeSnapshotReferentialClosure(finalRt.body());

                            if (mode == 1) {
                                // 双 answer 在多待引导项执行上竞争：执行仍为 "执行中"，落后线程必命中 PROBLEM_NOT_AWAITING_GUIDE，且严格只写 1 条 NO_PROPAGATE 注解
                                assertThat(errCode).isEqualTo("PROBLEM_NOT_AWAITING_GUIDE");
                                assertThat(finalRt.body().path("execution").path("status").asText()).isEqualTo("执行中");
                                assertThat(finalRt.body().path("annotations")).hasSize(1);
                                assertThat(finalRt.body().path("annotations").get(0).path("impact_status").asText())
                                        .isEqualTo("NO_PROPAGATE");
                                assertThat(finalRt.body().path("annotations").get(0).path("impact_reason").asText())
                                        .isEqualTo("补充回答仅针对当前实例自身字段，无需向上传递");
                                assertThat(finalRt.body().path("material_docs")).hasSize(2);
                            } else if (mode == 2) {
                                // 双 mark-missing-temp 竞争：执行保持 "执行中"，落后线程必命中 PROBLEM_NOT_AWAITING_GUIDE，annotations 为空，下游 derived_note 级联暂缺
                                assertThat(errCode).isEqualTo("PROBLEM_NOT_AWAITING_GUIDE");
                                assertThat(finalRt.body().path("execution").path("status").asText()).isEqualTo("执行中");
                                assertThat(finalRt.body().path("annotations")).isEmpty();
                                JsonNode activeRoot = finalRt.body().path("instances").get(0);
                                String winProvBy = w1 ? ("甲组法务_" + r) : ("乙组财务_" + r);
                                for (JsonNode fld : activeRoot.path("fields")) {
                                    String fn = fld.path("field").asText();
                                    if ("slot_a".equals(fn) || "derived_ref".equals(fn)) {
                                        assertThat(fld.path("status").asText()).isEqualTo("暂缺");
                                        assertThat(fld.path("provided_by").asText()).isEqualTo(winProvBy);
                                    }
                                }
                            } else {
                                // mode 3: answer (f1) vs mark-missing-temp (f2)
                                if (w1) {
                                    assertThat(finalRt.body().path("execution").path("status").asText())
                                            .isEqualTo("已结束");
                                    assertThat(finalRt.body().path("execution").path("outcome").asText())
                                            .isEqualTo("完成");
                                    assertThat(finalRt.body().path("annotations")).hasSize(1);
                                    assertThat(finalRt.body().path("annotations").get(0).path("impact_status").asText())
                                            .isEqualTo("NO_PROPAGATE");
                                    assertThat(finalRt.body().path("annotations").get(0).path("impact_reason").asText())
                                            .isEqualTo("补充回答仅针对当前实例自身字段，无需向上传递");
                                } else {
                                    assertThat(finalRt.body().path("execution").path("status").asText())
                                            .isEqualTo("执行中");
                                    assertThat(finalRt.body().path("annotations")).isEmpty();
                                }
                            }
                        } finally {
                            pool.shutdownNow();
                        }
                    }
                }

                assertRunIdentContiguousNonEmpty(dataSource);
                assertThat(problemGuard409Count.get()).isGreaterThanOrEqualTo(roundsPerMode * 2);
                assertThat(totalRuntimeReads.get()).isPositive();

                return String.format(
                        "%s 并发回答与记暂缺严格 1 胜 1 报 409、运行态快照读取零死锁零撕裂（共 %d 轮竞争，问题级防串位 409 %d 次，状态变更 409 %d 次，运行态闭合快照核验 %d 次）",
                        engineLabel,
                        roundsPerMode * 3,
                        problemGuard409Count.get(),
                        stateChanged409Count.get(),
                        totalRuntimeReads.get()
                );
            }
        }

        private static void resetCleanTablesAndSeedGuideTypesAndModel(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                String stubBaseUrl
        ) throws Exception {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
            new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
            modelSeeder.seedDefaultStubModel(stubBaseUrl);

            String designName = "引导并发核对设计";
            expect200(client.postJson(
                    "/api/type-library/designs",
                    MAPPER.createObjectNode().put("name", designName)
            ), "guideConc.createDesign");

            ObjectNode pairEntry = (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/gconc/pair",
                      "name": "并发引导双槽",
                      "sentence": "甲槽：{slot_a}，乙槽：{slot_b}[，关联甲项：{derived_ref} | ，无关联]。",
                      "fields": [
                        {
                          "identifier": "slot_a",
                          "name": "甲槽列表",
                          "quantity": "列表",
                          "list_spec": {
                            "min_items": 1,
                            "max_items": 3
                          },
                          "type": "def/core/text",
                          "description": "至少一项的甲槽文本列表"
                        },
                        {
                          "identifier": "slot_b",
                          "name": "乙槽",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "乙槽文本"
                        },
                        {
                          "identifier": "derived_ref",
                          "name": "关联甲项",
                          "quantity": "可选",
                          "ref_target": "slot_a",
                          "description": "引用甲槽列表中的首项"
                        }
                      ]
                    }
                    """);
            ObjectNode draftReq = MAPPER.createObjectNode();
            draftReq.put("design", designName);
            draftReq.set("entry", pairEntry);
            expect200(client.postJson("/api/type-library/drafts", draftReq), "guideConc.createDraft");

            var finRes = client.postJson(
                    "/api/type-library/designs/finalize",
                    MAPPER.createObjectNode().put("design", designName)
            );
            expect200(finRes, "guideConc.finalize");
            assertThat(finRes.body().path("finalized").asBoolean()).isTrue();
        }

        private static LocalOpenAiStub.StubResponse handleGuideConcurrencyPrompt(
                LocalOpenAiStub.StubRequest req
        ) {
            JsonNode in = req.input();
            String matAll = collectMaterialsJoined(in.path("materials"));
            switch (req.callKind()) {
                case "列项" -> {
                    ArrayNode items = MAPPER.createArrayNode();
                    for (JsonNode m : in.path("materials")) {
                        String txt = m.asText("");
                        int open = txt.indexOf('【');
                        int close = txt.indexOf('】', open + 1);
                        if (open >= 0 && close > open) {
                            items.add(MAPPER.createObjectNode().put("quote", txt.substring(open, close + 1)));
                        }
                    }
                    ObjectNode out = MAPPER.createObjectNode();
                    out.set("items", items);
                    return LocalOpenAiStub.StubResponse.chatJson(out);
                }
                case "列全核验" -> {
                    return LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                            .put("complete", true)
                            .put("has_duplicate", false)
                            .put("reason", "甲槽列项完整无重复"));
                }
                case "抽取" -> {
                    String fname = in.path("field").path("name").asText("");
                    if ("甲槽列表".equals(fname)) {
                        String m0 = in.path("materials").path(0).asText("");
                        int open = m0.indexOf('【');
                        int close = m0.indexOf('】', open + 1);
                        if (open >= 0 && close > open) {
                            String val = m0.substring(open + 1, close);
                            return LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                                    .put("found", true)
                                    .put("value", val)
                                    .put("quote", m0.substring(open, close + 1)));
                        }
                    }
                    if ("乙槽".equals(fname)) {
                        int open = matAll.indexOf('《');
                        int close = matAll.indexOf('》', open + 1);
                        if (open >= 0 && close > open) {
                            String val = matAll.substring(open + 1, close);
                            return LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                                    .put("found", true)
                                    .put("value", val)
                                    .put("quote", "《" + val + "》"));
                        }
                    }
                    return LocalOpenAiStub.StubResponse.chatJson(
                            MAPPER.createObjectNode().put("found", false).put("result", "没有")
                    );
                }
                case "选择" -> {
                    JsonNode opts = in.path("options");
                    if (opts != null && opts.isArray() && !opts.isEmpty()) {
                        String key = opts.get(0).path("key").asText("1");
                        for (JsonNode m : in.path("materials")) {
                            String txt = m.asText("");
                            int open = txt.indexOf('【');
                            int close = txt.indexOf('】', open + 1);
                            if (open >= 0 && close > open) {
                                return LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                                        .put("found", true)
                                        .put("selected", key)
                                        .put("quote", txt.substring(open, close + 1)));
                            }
                        }
                    }
                    return LocalOpenAiStub.StubResponse.chatJson(
                            MAPPER.createObjectNode().put("found", false).put("result", "没有")
                    );
                }
                case "推断" -> {
                    return LocalOpenAiStub.StubResponse.chatJson(
                            MAPPER.createObjectNode().put("found", false).put("result", "没有")
                    );
                }
                case "生成引导问题" -> {
                    String fm = in.path("field").path("fill_mode").asText("");
                    ObjectNode out = MAPPER.createObjectNode();
                    out.put("question", "请补充" + in.path("field").path("name").asText("") + "的具体内容。");
                    if ("选择".equals(fm)) {
                        out.set("options", in.path("field").path("options").deepCopy());
                    }
                    return LocalOpenAiStub.StubResponse.chatJson(out);
                }
                case "影响范围判定" -> {
                    return LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                            .put("propagate", false)
                            .put("reason", "补充回答仅针对当前实例自身字段，无需向上传递"));
                }
                case "还原检查" -> {
                    ObjectNode out = MAPPER.createObjectNode();
                    out.set("covered", MAPPER.createArrayNode());
                    out.set("omitted", MAPPER.createArrayNode());
                    out.set("unassigned", MAPPER.createArrayNode());
                    return LocalOpenAiStub.StubResponse.chatJson(out);
                }
                default -> throw new IllegalStateException("引导并发测试未预期的 AI 调用种类: " + req.callKind());
            }
        }

        private static ObjectNode buildAnswerBody(
                String executionId,
                String stage,
                String entryType,
                String status,
                String problemId,
                String askingField,
                String questionText,
                String answerText
        ) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("execution_id", executionId);
            req.set("expected_current", MAPPER.createObjectNode()
                    .put("stage", stage)
                    .put("entry_type", entryType)
                    .put("status", status));
            req.put("problem_id", problemId);
            req.put("asking_field", askingField);
            req.put("question_text", questionText);
            req.put("answer_text", answerText);
            return req;
        }

        private static ObjectNode buildMarkMissingBody(
                String executionId,
                String stage,
                String entryType,
                String status,
                String problemId,
                String providedBy,
                String provideWhen
        ) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("execution_id", executionId);
            req.set("expected_current", MAPPER.createObjectNode()
                    .put("stage", stage)
                    .put("entry_type", entryType)
                    .put("status", status));
            req.put("problem_id", problemId);
            req.put("provided_by", providedBy);
            req.put("provide_when", provideWhen);
            return req;
        }

        private record PreparedPendingConfirmCase(
                String executionId,
                String stage,
                int mode,
                int round,
                ArrayNode expectedMissingFields,
                ArrayNode expectedDeferredChecks,
                int aiCallCountBeforeConfirm
        ) {
        }

        /**
         * 步骤 6.4 多线程并发竞争同一待确认暂缺执行的 {@code POST /api/executions/confirm-missing-temp}
         *（覆盖 {@code "确认完成"} vs {@code "放弃"}、双 {@code "确认完成"} 重复确认、三写线程混合竞争，且在竞争前清空全部 AI 模型配置），
         * 伴随后台双读线程高频 {@code GET /api/executions/runtime} 一致性只读快照防撕裂核验。
         */
        public static String verifyConcurrentConfirmMissingTemp(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                int roundsPerMode,
                String engineLabel
        ) throws Exception {
            List<PreparedPendingConfirmCase> preparedCases = new ArrayList<>();
            try (LocalOpenAiStub stub = new LocalOpenAiStub(
                    CrossModuleRuntimeConcurrencyVerifier::handleConfirmMissingConcurrencyPrompt
            )) {
                resetCleanTablesAndSeedConfirmMissingTypesAndModel(dataSource, client, modelSeeder, stub.baseUrl());

                var prevRes = client.postJson(
                        "/api/executions/preview",
                        MAPPER.createObjectNode().put("entry_type", "def/cmconc/order@1")
                );
                expect200(prevRes, "confirmConc.preview");
                String planJson = prevRes.body().path("plan_json").asText();

                for (int mode = 1; mode <= 3; mode++) {
                    for (int r = 1; r <= roundsPerMode; r++) {
                        String stage = "cmconc_m" + mode + "_r" + r;
                        var prepRes = client.postJson(
                                "/api/executions/prepare",
                                buildPrepareBody(stage, "def/cmconc/order@1", planJson)
                        );
                        expect200(prepRes, "confirmConc.prepare");
                        String execId = prepRes.body().path("execution").path("execution_id").asText();

                        ObjectNode startReq = MAPPER.createObjectNode();
                        startReq.put("execution_id", execId);
                        startReq.set("expected_current", MAPPER.createObjectNode()
                                .put("stage", stage)
                                .put("entry_type", "def/cmconc/order@1")
                                .put("status", "已就绪"));
                        ArrayNode rawDocs = MAPPER.createArrayNode();
                        rawDocs.add("🚀并发订单《单号_" + mode + "_" + r + "》：主商品〖品名〈核心模块_" + r + "〉，单价120〗。");
                        startReq.set("raw_docs", rawDocs);

                        var startRes = client.postJson("/api/executions/start", startReq);
                        expect200(startRes, "confirmConc.start");
                        assertThat(startRes.body().path("execution").path("status").asText()).isEqualTo("执行中");
                        assertThat(startRes.body().has("pending_missing_confirmation")).isFalse();
                        assertRuntimeSnapshotReferentialClosure(startRes.body());

                        JsonNode problems = startRes.body().path("problems");
                        String awaitingProbId = problems.get(problems.size() - 1).path("problem_id").asText();

                        var missRes = client.postJson(
                                "/api/executions/mark-missing-temp",
                                buildMarkMissingBody(
                                        execId, stage, "def/cmconc/order@1", "执行中",
                                        awaitingProbId, "风控核查组_" + mode + "_" + r, "归档前补齐"
                                )
                        );
                        expect200(missRes, "confirmConc.markMissingTemp");
                        assertRuntimeSnapshotReferentialClosure(missRes.body());
                        assertThat(missRes.body().path("execution").path("status").asText()).isEqualTo("执行中");
                        assertThat(missRes.body().has("pending_missing_confirmation")).isTrue();
                        JsonNode pmc = missRes.body().get("pending_missing_confirmation");
                        assertThat(pmc.path("missing_fields")).hasSize(1);
                        assertThat(pmc.path("deferred_checks")).hasSize(1);
                        assertThat(pmc.path("deferred_checks").get(0).asText())
                                .isEqualTo("def/cmconc/item@1#类型校验1");

                        preparedCases.add(new PreparedPendingConfirmCase(
                                execId,
                                stage,
                                mode,
                                r,
                                (ArrayNode) pmc.get("missing_fields").deepCopy(),
                                (ArrayNode) pmc.get("deferred_checks").deepCopy(),
                                missRes.body().path("ai_call_summary").path("total_calls").asInt()
                        ));
                    }
                }
            }

            // 彻底清空全部 AI 模型与通道配置，并在无本地桩服务器状态下运行全部并发确认竞争
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("DELETE FROM ai_model_instance");
                stmt.executeUpdate("DELETE FROM ai_provider_config");
            }
            long identBeforeConfirmRaces = countTableRows(dataSource, "run_ident");
            long aiLogBeforeConfirmRaces = countTableRows(dataSource, "ai_call_log");

            AtomicInteger totalRuntimeReads = new AtomicInteger();
            AtomicInteger completeWins = new AtomicInteger();
            AtomicInteger abandonWins = new AtomicInteger();
            AtomicInteger conflict409Count = new AtomicInteger();

            for (PreparedPendingConfirmCase tc : preparedCases) {
                int writerCount = (tc.mode() == 3) ? 3 : 2;
                int readerCount = 2;
                AtomicBoolean writersDone = new AtomicBoolean(false);
                CyclicBarrier gate = new CyclicBarrier(writerCount + readerCount);
                ExecutorService pool = Executors.newFixedThreadPool(writerCount + readerCount);
                try {
                    List<String> writerDecisions = switch (tc.mode()) {
                        case 1 -> List.of("确认完成", "放弃");
                        case 2 -> List.of("确认完成", "确认完成");
                        case 3 -> List.of("确认完成", "放弃", "放弃");
                        default -> throw new IllegalStateException("未知 mode: " + tc.mode());
                    };

                    List<Future<CrossModuleExecutionConcurrencyVerifier.ApiCallResult>> writerFutures =
                            new ArrayList<>(writerCount);
                    for (int w = 0; w < writerCount; w++) {
                        final String decision = writerDecisions.get(w);
                        writerFutures.add(pool.submit(() -> {
                            gate.await(15, TimeUnit.SECONDS);
                            return client.postJson(
                                    "/api/executions/confirm-missing-temp",
                                    buildConfirmMissingBody(
                                            tc.executionId(),
                                            tc.stage(),
                                            "def/cmconc/order@1",
                                            "执行中",
                                            decision,
                                            tc.expectedMissingFields(),
                                            tc.expectedDeferredChecks()
                                    )
                            );
                        }));
                    }

                    List<Future<Void>> readerFutures = new ArrayList<>(readerCount);
                    for (int rd = 0; rd < readerCount; rd++) {
                        readerFutures.add(pool.submit(() -> {
                            gate.await(15, TimeUnit.SECONDS);
                            int localReads = 0;
                            while (!writersDone.get() || localReads < 4) {
                                var rtRes = client.getExecutionRuntime(tc.executionId());
                                expect200(rtRes, "confirmConc.runtimeRead");
                                assertRuntimeSnapshotReferentialClosure(rtRes.body());
                                localReads++;
                                totalRuntimeReads.incrementAndGet();
                            }
                            return null;
                        }));
                    }

                    List<CrossModuleExecutionConcurrencyVerifier.ApiCallResult> writerResults =
                            new ArrayList<>(writerCount);
                    try {
                        for (var wf : writerFutures) {
                            writerResults.add(wf.get(30, TimeUnit.SECONDS));
                        }
                    } finally {
                        writersDone.set(true);
                    }
                    for (var rf : readerFutures) {
                        rf.get(30, TimeUnit.SECONDS);
                    }

                    int winIdx = -1;
                    for (int w = 0; w < writerCount; w++) {
                        var res = writerResults.get(w);
                        if (res.status() == 200) {
                            assertThat(winIdx)
                                    .as("mode=" + tc.mode() + " round=" + tc.round() + " 并发确认只允许严格 1 胜")
                                    .isEqualTo(-1);
                            winIdx = w;
                        } else {
                            assertThat(res.status()).isEqualTo(409);
                            assertThat(res.body().path("error").asText()).isIn(
                                    ExecutionPlanApiErrorCode.EXECUTION_STATE_CHANGED.name(),
                                    "EXECUTION_STATE_INVALID"
                            );
                            conflict409Count.incrementAndGet();
                        }
                    }
                    assertThat(winIdx)
                            .as("mode=" + tc.mode() + " round=" + tc.round() + " 必须恰好有 1 个写线程胜出")
                            .isNotNegative();

                    String winningDecision = writerDecisions.get(winIdx);
                    JsonNode winBody = writerResults.get(winIdx).body();
                    assertRuntimeSnapshotReferentialClosure(winBody);
                    assertThat(winBody.has("pending_missing_confirmation")).isFalse();
                    assertThat(winBody.path("ai_call_summary").path("total_calls").asInt())
                            .isEqualTo(tc.aiCallCountBeforeConfirm());

                    var finalRt = client.getExecutionRuntime(tc.executionId());
                    expect200(finalRt, "confirmConc.finalRuntime");
                    assertRuntimeSnapshotReferentialClosure(finalRt.body());
                    assertThat(finalRt.body().has("pending_missing_confirmation")).isFalse();
                    assertThat(finalRt.body().path("execution").path("status").asText()).isEqualTo("已结束");

                    if ("确认完成".equals(winningDecision)) {
                        completeWins.incrementAndGet();
                        assertThat(finalRt.body().path("execution").path("outcome").asText()).isEqualTo("完成");
                        for (JsonNode inst : finalRt.body().path("instances")) {
                            if (!inst.path("voided").asBoolean()) {
                                assertThat(inst.path("status").asText()).isEqualTo("已完成");
                            }
                        }
                    } else {
                        abandonWins.incrementAndGet();
                        assertThat(finalRt.body().path("execution").path("outcome").asText()).isEqualTo("未完成");
                        for (JsonNode inst : finalRt.body().path("instances")) {
                            if (!inst.path("voided").asBoolean()) {
                                assertThat(inst.path("status").asText()).isEqualTo("处理中");
                            }
                        }
                    }
                } finally {
                    pool.shutdownNow();
                }
            }

            assertThat(countTableRows(dataSource, "run_ident")).isEqualTo(identBeforeConfirmRaces);
            assertThat(countTableRows(dataSource, "ai_call_log")).isEqualTo(aiLogBeforeConfirmRaces);
            assertRunIdentContiguousNonEmpty(dataSource);
            assertThat(conflict409Count.get()).isEqualTo(roundsPerMode * 4);
            assertThat(totalRuntimeReads.get()).isPositive();

            return String.format(
                    "%s 并发暂缺人工确认（确认完成 vs 放弃及重复确认）严格 1 胜其余报 409、运行态快照读取零死锁零撕裂（共 %d 轮竞争，确认完成胜 %d 次，放弃胜 %d 次，409 冲突拦截 %d 次，运行态闭合快照核验 %d 次）",
                    engineLabel,
                    preparedCases.size(),
                    completeWins.get(),
                    abandonWins.get(),
                    conflict409Count.get(),
                    totalRuntimeReads.get()
            );
        }

        private static long countTableRows(DataSource dataSource, String tableName) throws Exception {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + tableName);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }

        private static ObjectNode buildConfirmMissingBody(
                String executionId,
                String stage,
                String entryType,
                String status,
                String decision,
                ArrayNode expectedMissingFields,
                ArrayNode expectedDeferredChecks
        ) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("execution_id", executionId);
            req.set("expected_current", MAPPER.createObjectNode()
                    .put("stage", stage)
                    .put("entry_type", entryType)
                    .put("status", status));
            req.put("decision", decision);
            req.set("expected_missing_fields", expectedMissingFields.deepCopy());
            req.set("expected_deferred_checks", expectedDeferredChecks.deepCopy());
            return req;
        }

        private static void resetCleanTablesAndSeedConfirmMissingTypesAndModel(
                DataSource dataSource,
                RuntimeConcurrencyClient client,
                StubModelSeeder modelSeeder,
                String stubBaseUrl
        ) throws Exception {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
                TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
            }
            new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
            modelSeeder.seedDefaultStubModel(stubBaseUrl);

            String designName = "暂缺确认并发核对设计";
            expect200(client.postJson(
                    "/api/type-library/designs",
                    MAPPER.createObjectNode().put("name", designName)
            ), "confirmConc.createDesign");

            ObjectNode itemEntry = (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/cmconc/item",
                      "name": "并发商品项",
                      "sentence": "品名{item_name}[，单价{price}元 | ，单价待定]，封顶价{max_price}元。",
                      "fields": [
                        {
                          "identifier": "item_name",
                          "name": "品名",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "商品名称"
                        },
                        {
                          "identifier": "price",
                          "name": "单价",
                          "quantity": "可选",
                          "type": "def/core/number",
                          "description": "单价金额",
                          "field_checks": [
                            {
                              "scope": "本身",
                              "form": "表达式",
                              "content": "{price} 不低于 0"
                            }
                          ]
                        },
                        {
                          "identifier": "max_price",
                          "name": "封顶价",
                          "quantity": "必填",
                          "type": "def/core/number",
                          "description": "风控核定最高单价"
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{price} 为空 或 {price} 不高于 {max_price}"
                        }
                      ]
                    }
                    """);
            ObjectNode orderEntry = (ObjectNode) MAPPER.readTree("""
                    {
                      "identifier": "def/cmconc/order",
                      "name": "并发订单",
                      "sentence": "订单{order_title}，主商品为{main_item}。",
                      "fields": [
                        {
                          "identifier": "order_title",
                          "name": "订单标题",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "订单名称"
                        },
                        {
                          "identifier": "main_item",
                          "name": "主商品",
                          "quantity": "必填",
                          "type": "def/cmconc/item"
                        }
                      ]
                    }
                    """);
            for (ObjectNode entry : List.of(itemEntry, orderEntry)) {
                ObjectNode draftReq = MAPPER.createObjectNode();
                draftReq.put("design", designName);
                draftReq.set("entry", entry);
                expect200(client.postJson("/api/type-library/drafts", draftReq), "confirmConc.createDraft");
            }

            var finRes = client.postJson(
                    "/api/type-library/designs/finalize",
                    MAPPER.createObjectNode().put("design", designName)
            );
            expect200(finRes, "confirmConc.finalize");
            assertThat(finRes.body().path("finalized").asBoolean()).isTrue();
        }

        private static LocalOpenAiStub.StubResponse handleConfirmMissingConcurrencyPrompt(
                LocalOpenAiStub.StubRequest req
        ) {
            JsonNode in = req.input();
            String mat0 = in.path("materials").path(0).asText("");
            return switch (req.callKind()) {
                case "抽取" -> {
                    String fname = in.path("field").path("name").asText("");
                    if ("订单标题".equals(fname)) {
                        int open = mat0.indexOf('《');
                        int close = mat0.indexOf('》', open + 1);
                        String val = mat0.substring(open + 1, close);
                        yield LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                                .put("found", true)
                                .put("value", val)
                                .put("quote", "《" + val + "》"));
                    }
                    if ("品名".equals(fname)) {
                        int open = mat0.indexOf('〈');
                        int close = mat0.indexOf('〉', open + 1);
                        String val = mat0.substring(open + 1, close);
                        yield LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                                .put("found", true)
                                .put("value", val)
                                .put("quote", "〈" + val + "〉"));
                    }
                    if ("单价".equals(fname)) {
                        int idx = mat0.indexOf("单价");
                        if (idx >= 0) {
                            int end = idx + 2;
                            while (end < mat0.length() && Character.isDigit(mat0.charAt(end))) {
                                end++;
                            }
                            String num = mat0.substring(idx + 2, end);
                            yield LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                                    .put("found", true)
                                    .put("value", num)
                                    .put("quote", "单价" + num));
                        }
                    }
                    yield LocalOpenAiStub.StubResponse.chatJson(
                            MAPPER.createObjectNode().put("found", false).put("result", "没有")
                    );
                }
                case "定位出处" -> {
                    int open = mat0.indexOf('〖');
                    int close = mat0.indexOf('〗', open + 1);
                    yield LocalOpenAiStub.StubResponse.chatJson(MAPPER.createObjectNode()
                            .put("found", true)
                            .put("quote", mat0.substring(open + 1, close)));
                }
                case "推断" -> LocalOpenAiStub.StubResponse.chatJson(
                        MAPPER.createObjectNode().put("found", false).put("result", "没有")
                );
                case "还原检查" -> {
                    ObjectNode out = MAPPER.createObjectNode();
                    out.set("covered", MAPPER.createArrayNode());
                    out.set("omitted", MAPPER.createArrayNode());
                    out.set("unassigned", MAPPER.createArrayNode());
                    yield LocalOpenAiStub.StubResponse.chatJson(out);
                }
                default -> throw new IllegalStateException("暂缺确认并发测试未预期的 AI 调用种类: " + req.callKind());
            };
        }
    }
}
