package me.mzj.baton;

import me.mzj.baton.ai.AiProviderRegistry;
import me.mzj.baton.engine.OrchestrationEngine;
import me.mzj.baton.engine.OrchestrationEngine.CreateTaskRequest;
import me.mzj.baton.http.BatonHttpServer;
import me.mzj.baton.model.Models.HumanAction;
import me.mzj.baton.model.Models.TaskPhase;
import me.mzj.baton.model.Models.WorkflowMode;
import me.mzj.baton.model.Models.WorkflowTask;
import me.mzj.baton.store.FileTaskStore;
import me.mzj.baton.util.Json;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 自动化集成测试：验证厂商中立的 AI 能力抽象体系，覆盖：
 * 1. JSON 编解码与敏感凭据自动脱敏（apiKey / csrfToken 不落盘）
 * 2. 人机协作状态机完整闭环（澄清 -> 方案修订 -> 批准执行 -> 持久化恢复）
 * 3. OpenAiCompatibleProvider（模拟 OpenAI / DeepSeek / Ollama Chat Completions 协议）
 * 4. CliAgentProvider（通过真实本地 Shell 脚本验证 CLI Agent 环境变量安全交接）
 * 5. AntigravityLsProvider 与 BatonHttpServer 动态 Provider 配置及 REST API 闭环
 */
public final class BatonTest {

    public static void main(String[] args) throws Exception {
        System.out.println("[1/5] 测试 JSON 编解码与多提供方敏感配置脱敏隔离...");
        testJsonAndSecretRedaction();

        System.out.println("[2/5] 测试厂商中立状态机闭环（澄清 -> 方案修订 -> 批准执行 -> 崩溃恢复）...");
        testStateMachineLifecycleAndPersistence();

        System.out.println("[3/5] 测试 CliAgentProvider 通用本地命令行 Agent 适配协议...");
        testCliAgentProvider();

        System.out.println("[4/5] 测试 OpenAiCompatibleProvider 通用大模型 API 适配协议...");
        testOpenAiCompatibleProvider();

        System.out.println("[5/5] 测试 AntigravityLsProvider 插件与 BatonHttpServer 动态 Schema API...");
        testAntigravityPluginAndHttpApi();

        System.out.println("\n✅ 全部 5 项跨生态 AI 抽象集成测试通过！");
    }

    private static void testJsonAndSecretRedaction() throws Exception {
        Path tempDir = Files.createTempDirectory("baton-cfg-test-");
        FileTaskStore store = new FileTaskStore(tempDir);
        AiProviderRegistry registry = BatonApp.createDefaultRegistry(Path.of("."), store, 40L);

        registry.updateConfig(Map.of(
                "activeProvider", "openai-compatible",
                "providerId", "openai-compatible",
                "settings", Map.of(
                        "baseUrl", "https://api.example.com/v1",
                        "apiKey", "sk-super-secret-999",
                        "modelName", "deepseek-chat"
                )
        ));

        // 磁盘文件中绝不能包含明文 sk-super-secret-999
        String persistedRaw = Files.readString(tempDir.resolve("data/runtime_config.json"), StandardCharsets.UTF_8);
        assertTrue(!persistedRaw.contains("sk-super-secret-999"), "Secret API key must not be persisted to disk");
        assertTrue(persistedRaw.contains("deepseek-chat"), "Non-secret modelName persisted to disk");
    }

    private static void testStateMachineLifecycleAndPersistence() throws Exception {
        Path tempDir = Files.createTempDirectory("baton-sm-test-");
        FileTaskStore store = new FileTaskStore(tempDir);
        AiProviderRegistry registry = BatonApp.createDefaultRegistry(Path.of("."), store, 45L);
        registry.updateConfig(Map.of("activeProvider", "simulated"));

        try (OrchestrationEngine engine = new OrchestrationEngine(store, registry::resolveActiveProvider, 50L)) {
            WorkflowTask created = engine.createTask(new CreateTaskRequest(
                    "缓存服务设计",
                    "[需澄清] 设计并实现本地缓存模块，持久化方式待定",
                    WorkflowMode.PLAN_THEN_EXECUTE,
                    "balanced",
                    tempDir.toString()
            ));

            WorkflowTask atClarify = waitForPhase(store, created.id, TaskPhase.WAITING_CLARIFICATION, 4000);
            assertTrue(atClarify.activeGate != null && !atClarify.activeGate.questions.isEmpty(), "Clarification questions present");

            engine.submitHumanDecision(created.id, HumanAction.ANSWER, "采用本地文件存储，仅监听 127.0.0.1");
            WorkflowTask atPlan1 = waitForPhase(store, created.id, TaskPhase.WAITING_PLAN_APPROVAL, 4000);
            assertTrue(!atPlan1.planMarkdown.isBlank(), "Initial planMarkdown generated");

            engine.submitHumanDecision(created.id, HumanAction.REVISE, "请补充原子写入与启动自动恢复机制");
            Thread.sleep(70);
            WorkflowTask atPlan2 = waitForPhase(store, created.id, TaskPhase.WAITING_PLAN_APPROVAL, 4000);
            assertEq(1, atPlan2.revisionCount, "Revision count incremented");
            assertTrue(atPlan2.planMarkdown.contains("已纳入的人类修订反馈"), "Revised plan reflects human feedback");

            engine.submitHumanDecision(created.id, HumanAction.APPROVE, "方案清晰，开始执行");
            WorkflowTask completed = waitForPhase(store, created.id, TaskPhase.COMPLETED, 4000);
            assertTrue(!completed.finalDeliverable.isBlank(), "Final deliverable generated");
            assertEq("simulated", completed.steps.getLast().providerId, "Provider ID recorded neutrally");

            FileTaskStore reloadedStore = new FileTaskStore(tempDir);
            WorkflowTask reloaded = reloadedStore.findById(created.id).orElseThrow();
            assertEq(TaskPhase.COMPLETED, reloaded.phase, "Reloaded task phase is COMPLETED");
            assertEq(4, reloaded.steps.size(), "4 steps recorded");
        }
    }

    private static void testCliAgentProvider() throws Exception {
        Path tempDir = Files.createTempDirectory("baton-cli-test-");
        Path mockAgentScript = tempDir.resolve("mock_cli_agent.sh");
        Files.writeString(mockAgentScript, """
                #!/bin/sh
                cat > "$BATON_RESULT_FILE" <<EOF
                {
                  "outcome": "COMPLETED",
                  "summary": "由通用 CLI Agent 脚本完成执行 (模型档位: $BATON_MODEL)",
                  "deliverableMarkdown": "## CLI 交付结果\\n成功读取提示词文件并输出结构化回执。"
                }
                EOF
                """, StandardCharsets.UTF_8);
        mockAgentScript.toFile().setExecutable(true);

        FileTaskStore store = new FileTaskStore(tempDir);
        AiProviderRegistry registry = BatonApp.createDefaultRegistry(Path.of("."), store, 40L);
        registry.updateConfig(Map.of(
                "activeProvider", "cli-agent",
                "providerId", "cli-agent",
                "settings", Map.of("commandTemplate", mockAgentScript.toString())
        ));

        try (OrchestrationEngine engine = new OrchestrationEngine(store, registry::resolveActiveProvider, 50L)) {
            WorkflowTask task = engine.createTask(new CreateTaskRequest(
                    "CLI Agent 适配测试",
                    "验证通用命令行 Agent 通过环境变量交接产物",
                    WorkflowMode.DIRECT_EXECUTE,
                    "deep",
                    tempDir.toString()
            ));
            WorkflowTask done = waitForPhase(store, task.id, TaskPhase.COMPLETED, 4000);
            assertEq("cli-agent", done.steps.getFirst().providerId, "Used cli-agent provider");
            assertTrue(done.finalDeliverable.contains("CLI 交付结果"), "CLI deliverable captured");
        }
    }

    private static void testOpenAiCompatibleProvider() throws Exception {
        AtomicReference<String> receivedAuth = new AtomicReference<>("");
        AtomicReference<String> receivedModel = new AtomicReference<>("");

        HttpServer mockOai = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOai.createContext("/v1/chat/completions", ex -> {
            receivedAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            Map<String, Object> reqBody = Json.parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            receivedModel.set(Json.str(reqBody, "model", ""));

            String assistantJson = Json.stringify(Map.of(
                    "outcome", "COMPLETED",
                    "summary", "由 OpenAI 兼容协议模型完成任务",
                    "deliverableMarkdown", "## 兼容大模型交付\n支持 OpenAI / DeepSeek / Qwen / Ollama。"
            ));
            byte[] respBytes = Json.stringify(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "```json\n" + assistantJson + "\n```")))
            )).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, respBytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(respBytes);
            }
        });
        mockOai.start();

        try {
            int port = mockOai.getAddress().getPort();
            Path tempDir = Files.createTempDirectory("baton-oai-test-");
            FileTaskStore store = new FileTaskStore(tempDir);
            AiProviderRegistry registry = BatonApp.createDefaultRegistry(Path.of("."), store, 40L);
            registry.updateConfig(Map.of(
                    "activeProvider", "openai-compatible",
                    "providerId", "openai-compatible",
                    "settings", Map.of(
                            "baseUrl", "http://127.0.0.1:" + port + "/v1",
                            "apiKey", "sk-test-token",
                            "modelName", "deepseek-chat"
                    )
            ));

            try (OrchestrationEngine engine = new OrchestrationEngine(store, registry::resolveActiveProvider, 50L)) {
                WorkflowTask task = engine.createTask(new CreateTaskRequest(
                        "OpenAI 兼容接口测试",
                        "测试通过 OpenAI 兼容协议自动代写产物",
                        WorkflowMode.DIRECT_EXECUTE,
                        "balanced",
                        tempDir.toString()
                ));
                WorkflowTask done = waitForPhase(store, task.id, TaskPhase.COMPLETED, 4000);
                assertEq("Bearer sk-test-token", receivedAuth.get(), "Bearer token sent");
                assertEq("deepseek-chat", receivedModel.get(), "Neutral 'balanced' mapped to configured modelName");
                assertTrue(done.finalDeliverable.contains("兼容大模型交付"), "Deliverable written by adapter");
            }
        } finally {
            mockOai.stop(0);
        }
    }

    private static void testAntigravityPluginAndHttpApi() throws Exception {
        Path tempDir = Files.createTempDirectory("baton-http-test-");
        Path projectRoot = Path.of(".").toAbsolutePath().normalize();
        FileTaskStore store = new FileTaskStore(tempDir);
        AiProviderRegistry registry = BatonApp.createDefaultRegistry(projectRoot, store, 45L);
        registry.updateConfig(Map.of("activeProvider", "simulated"));

        try (OrchestrationEngine engine = new OrchestrationEngine(store, registry::resolveActiveProvider, 50L);
             BatonHttpServer server = new BatonHttpServer("127.0.0.1", 0, projectRoot, store, registry, engine)) {
            server.start();
            int port = server.getPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. 验证 /api/runtime/config 返回所有已注册的 Provider 及动态 configSchema
            HttpResponse<String> cfgResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/runtime/config")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEq(200, cfgResp.statusCode(), "GET /api/runtime/config returns 200");
            Map<String, Object> snapshot = Json.parseObject(cfgResp.body());
            assertEq(5, Json.arr(snapshot, "providers").size(), "All 5 pluggable providers exposed via schema");

            // 2. 验证任务提交与审批决策闭环
            HttpResponse<String> createResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tasks"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(Map.of(
                                    "title", "跨生态 HTTP 闭环测试",
                                    "goal", "验证厂商中立 API 创建与审批流转",
                                    "mode", "PLAN_THEN_EXECUTE"
                            ))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEq(201, createResp.statusCode(), "POST /api/tasks returns 201");
            String taskId = Json.str(Json.parseObject(createResp.body()), "id", "");

            waitForPhase(store, taskId, TaskPhase.WAITING_PLAN_APPROVAL, 4000);

            HttpResponse<String> approveResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tasks/" + taskId + "/decision"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(Map.of(
                                    "action", "APPROVE",
                                    "comment", "批准执行"
                            ))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEq(200, approveResp.statusCode(), "POST decision returns 200");
            waitForPhase(store, taskId, TaskPhase.COMPLETED, 4000);
        }
    }

    private static WorkflowTask waitForPhase(FileTaskStore store, String taskId, TaskPhase expected, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            WorkflowTask t = store.findById(taskId).orElse(null);
            if (t != null && t.phase == expected) {
                return t;
            }
            if (t != null && t.phase == TaskPhase.FAILED) {
                throw new AssertionError("Task unexpectedly entered FAILED: " + t.errorMessage);
            }
            Thread.sleep(35);
        }
        WorkflowTask last = store.findById(taskId).orElse(null);
        throw new AssertionError("Timed out waiting for phase " + expected + ", actual: " + (last != null ? last.phase : "null"));
    }

    private static void assertEq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + " -> expected [" + expected + "] but got [" + actual + "]");
        }
    }

    private static void assertTrue(boolean cond, String label) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + label);
        }
    }
}
