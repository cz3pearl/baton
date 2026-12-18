package me.mzj.baton.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.execution.ExecutionPlanApiErrorCode;
import me.mzj.baton.execution.ExecutionPlanApiException;
import me.mzj.baton.execution.ExecutionPlanService;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.link.ExecutionPlanValidator;
import me.mzj.baton.lang.model.BuiltinTypes;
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
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
}
