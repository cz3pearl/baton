package me.mzj.baton.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import me.mzj.baton.ai.cli.CliExecutor;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import me.mzj.baton.ai.http.HttpJsonSupport;
import me.mzj.baton.ai.repository.AiCallLogRepository;
import me.mzj.baton.ai.repository.ModelInstanceRepository;
import me.mzj.baton.ai.repository.ProviderConfigRepository;
import me.mzj.baton.lang.ai.AiCallContractRegistry;
import me.mzj.baton.lang.ai.AiCallKind;
import me.mzj.baton.lang.ai.AiCallResult;
import me.mzj.baton.lang.ai.AiCallSpec;
import me.mzj.baton.lang.ai.AiErrorCode;
import me.mzj.baton.lang.ai.AiInvocationBackend.AiInvocationContext;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.ai.AiOutputPostValidator;
import me.mzj.baton.lang.ai.AiRuntimeService;
import me.mzj.baton.lang.ai.ExtractCallContract;
import me.mzj.baton.lang.ai.FieldCheckNlCallContract;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import me.mzj.baton.lang.ai.SelectCallContract;
import me.mzj.baton.lang.ai.state.AiStateExporter;
import me.mzj.baton.lang.ai.state.AiStateSeeder;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.prob.ProblemOutcome;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.lang.unit.CompositeFieldResult;
import me.mzj.baton.lang.unit.UnitErrorCode;
import me.mzj.baton.lang.unit.UnitRuntimeService;
import me.mzj.baton.lang.unit.ValueFieldResult;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import me.mzj.baton.security.ApiKeyCryptoService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 步骤 5.2（子目标 2/4）真实模型调用后端适配器 {@link RealModelInvocationBackend} 与
 * {@link AiService#invokeInstanceRawForFramework} 的零外部网络请求本地确定性桩单元测试。
 */
class RealModelInvocationBackendTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String DEMO_ENTRY_V1 = """
            {
              "identifier": "def/ai_demo/entry",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "AI适配器测试入口",
              "sentence": "会议为{event_name}，等级为{grade}，说明为{remark}。",
              "fields": [
                { "identifier": "event_name", "name": "会议名称", "quantity": "必填", "type": "def/core/text", "description": "会议正式名称" },
                { "identifier": "grade", "name": "评定等级", "quantity": "必填", "type": "def/core/text", "description": "评审结论等级" },
                { "identifier": "remark", "name": "核对说明", "quantity": "必填", "type": "def/core/text", "description": "核对一致性说明" }
              ]
            }
            """;

    private record CapturedCliCall(String executable, String modelId, String prompt) {
    }

    private static final class DeterministicStubCli implements CliExecutor {

        private final List<CapturedCliCall> calls = new ArrayList<>();
        private final Deque<Function<CapturedCliCall, CliResult>> handlers = new ArrayDeque<>();

        void enqueueJsonReply(String modelJsonText) {
            handlers.addLast(call -> {
                try {
                    String envelope = MAPPER.writeValueAsString(
                            Map.of("result", modelJsonText, "is_error", false)
                    );
                    return new CliResult(0, envelope, "");
                } catch (Exception ex) {
                    throw new IllegalStateException("序列化桩 CLI 响应失败", ex);
                }
            });
        }

        void enqueueThrow(RuntimeException exception) {
            handlers.addLast(call -> {
                throw exception;
            });
        }

        List<CapturedCliCall> calls() {
            return List.copyOf(calls);
        }

        @Override
        public CliResult execute(List<String> command, String stdinContent, java.time.Duration timeout) {
            assertThat(command).isNotEmpty();
            String executable = command.getFirst();
            int modelIdx = command.indexOf("--model");
            String modelId = (modelIdx >= 0 && modelIdx + 1 < command.size())
                    ? command.get(modelIdx + 1)
                    : "";
            int sepIdx = command.indexOf("--");
            String prompt = (sepIdx >= 0 && sepIdx + 1 < command.size())
                    ? command.get(sepIdx + 1)
                    : stdinContent;

            CapturedCliCall captured = new CapturedCliCall(executable, modelId, prompt);
            calls.add(captured);

            Function<CapturedCliCall, CliResult> handler = handlers.pollFirst();
            if (handler == null) {
                throw new AssertionError("未预期的底层模型调用: " + captured);
            }
            return handler.apply(captured);
        }
    }

    @Test
    void rendersExtractSelectAndFieldCheckNlTemplatesAndPassesModelIdThroughAiService() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            seedTwoExecutionsAndClaudeCliModel(dataSource);

            SrcRuntimeService srcService = new SrcRuntimeService(dataSource);
            srcService.registerDoc(
                    "r01",
                    "原始数据",
                    "架构评审会于2026-12-28召开，等级评定为甲级，各项数据口径完全吻合。",
                    null
            );

            DeterministicStubCli stubCli = new DeterministicStubCli();
            AiService aiService = buildAiService(dataSource, stubCli);
            RealModelInvocationBackend backend = new RealModelInvocationBackend(aiService);
            AiRuntimeService aiRuntimeService = new AiRuntimeService(dataSource);

            // 1. "抽取" -> /baton/prompts/extract/v1.txt
            JsonNode rawExtractInput = MAPPER.readTree("""
                    {
                      "materials": ["架构评审会于2026-12-28召开，等级评定为甲级，各项数据口径完全吻合。"],
                      "field": {
                        "name": "会议名称",
                        "description": "会议正式名称",
                        "type": { "base": "def/core/text" }
                      },
                      "params": [],
                      "prior_fields": []
                    }
                    """);
            stubCli.enqueueJsonReply("{\"found\":true,\"value\":\"架构评审会\",\"quote\":\"架构评审会\"}");

            // 2. "选择" -> /baton/prompts/select/v1.txt
            JsonNode rawSelectInput = MAPPER.readTree("""
                    {
                      "materials": ["架构评审会于2026-12-28召开，等级评定为甲级，各项数据口径完全吻合。"],
                      "field": {
                        "name": "评定等级",
                        "description": "评审结论等级"
                      },
                      "options": ["甲", "乙", "丙"]
                    }
                    """);
            stubCli.enqueueJsonReply("{\"found\":true,\"selected\":\"甲\",\"quote\":\"等级评定为甲级\"}");

            // 3. "字段校验（自然语言）" -> /baton/prompts/field_check_nl/v1.txt
            JsonNode rawNlInput = MAPPER.readTree("""
                    {
                      "field": {
                        "name": "核对说明",
                        "description": "核对一致性说明"
                      },
                      "scope": "本身",
                      "check_text": "{remark} 与 {grade} 评审结论一致",
                      "current": {
                        "value": "口径完全吻合",
                        "quote": "各项数据口径完全吻合"
                      },
                      "bindings": [
                        { "ref": "remark", "name": "核对说明", "value": "口径完全吻合" },
                        { "ref": "grade", "name": "评定等级", "value": "甲" }
                      ]
                    }
                    """);
            stubCli.enqueueJsonReply(
                    "{\"conclusion\":\"是\",\"evidence_quotes\":[\"口径完全吻合\"],\"reason\":\"说明与甲级评审结论一致\"}"
            );

            AiCallResult extractRes = runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    new AiCallSpec("抽取", "stub-claude-cli", "v1", "r01", "inst/s1[r01]/event_name", rawExtractInput),
                    backend,
                    (conn, execRowId) -> canonOut -> {
                        if (canonOut.get("found").booleanValue()) {
                            locateUniqueQuoteOrThrowInvalid(
                                    srcService, conn, execRowId, "r01", List.of("src/d1"),
                                    canonOut.get("quote").textValue()
                            );
                        }
                    }
            );
            assertThat(extractRes.cacheHit()).isFalse();
            assertThat(extractRes.output().path("value").asText()).isEqualTo("架构评审会");

            AiCallResult selectRes = runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    new AiCallSpec("选择", "stub-claude-cli", "v1", "r01", "inst/s1[r01]/grade", rawSelectInput),
                    backend,
                    (conn, execRowId) -> canonOut -> {
                        if (canonOut.get("found").booleanValue()) {
                            locateUniqueQuoteOrThrowInvalid(
                                    srcService, conn, execRowId, "r01", List.of("src/d1"),
                                    canonOut.get("quote").textValue()
                            );
                        }
                    }
            );
            assertThat(selectRes.cacheHit()).isFalse();
            assertThat(selectRes.output().path("selected").asText()).isEqualTo("甲");

            AiCallResult nlRes = runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    new AiCallSpec("字段校验（自然语言）", "stub-claude-cli", "v1", "r01", "inst/s1[r01]/remark", rawNlInput),
                    backend,
                    (conn, execRowId) -> canonOut -> {
                        for (JsonNode qNode : canonOut.get("evidence_quotes")) {
                            locateUniqueQuoteOrThrowInvalid(
                                    srcService, conn, execRowId, "r01", List.of("src/d1"),
                                    qNode.textValue()
                            );
                        }
                    }
            );
            assertThat(nlRes.cacheHit()).isFalse();
            assertThat(nlRes.output().path("conclusion").asText()).isEqualTo("是");

            // 验证底层模型调用层准确收到 3 次调用、准确的 modelId 以及真实类路径 v1.txt 渲染后的完整提示词
            List<CapturedCliCall> captured = stubCli.calls();
            assertThat(captured).hasSize(3);

            JsonNode canonExtract = ExtractCallContract.INSTANCE.validateAndCanonicalizeInput(rawExtractInput);
            String expectedExtractPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.EXTRACT, "v1", canonExtract);
            assertThat(captured.get(0).modelId()).isEqualTo("claude-sonnet-4-stub");
            assertThat(captured.get(0).prompt())
                    .isEqualTo(expectedExtractPrompt)
                    .contains("“抽取”调用模型（模板版本：v1）")
                    .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER);

            JsonNode canonSelect = SelectCallContract.INSTANCE.validateAndCanonicalizeInput(rawSelectInput);
            String expectedSelectPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.SELECT, "v1", canonSelect);
            assertThat(captured.get(1).modelId()).isEqualTo("claude-sonnet-4-stub");
            assertThat(captured.get(1).prompt())
                    .isEqualTo(expectedSelectPrompt)
                    .contains("“选择”调用模型（模板版本：v1）")
                    .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER);

            JsonNode canonNl = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(rawNlInput);
            String expectedNlPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.FIELD_CHECK_NL, "v1", canonNl);
            assertThat(captured.get(2).modelId()).isEqualTo("claude-sonnet-4-stub");
            assertThat(captured.get(2).prompt())
                    .isEqualTo(expectedNlPrompt)
                    .contains("“字段校验（自然语言）”调用模型（模板版本：v1）")
                    .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER);

            // 验证 ai_cache 写入 3 条，ai_call_log 仅写入 3 条框架日志（call_kind IS NULL 直调日志为 0）
            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(3L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(3L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }
        }
    }

    @Test
    void firstCallWritesSingleFrameworkLogAndCacheWhileSecondSameStrippedFingerprintHitsCacheWithoutModelCall()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            seedTwoExecutionsAndClaudeCliModel(dataSource);

            SrcRuntimeService srcService = new SrcRuntimeService(dataSource);
            srcService.registerDoc("r01", "原始数据", "统一评审结论：甲级，复核通过", null);
            srcService.registerDoc("r02", "原始数据", "统一评审结论：甲级，复核通过", null);

            DeterministicStubCli stubCli = new DeterministicStubCli();
            stubCli.enqueueJsonReply("{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲级\"}");

            AiService aiService = buildAiService(dataSource, stubCli);
            RealModelInvocationBackend backend = new RealModelInvocationBackend(aiService);
            AiRuntimeService aiRuntimeService = new AiRuntimeService(dataSource);

            // 首次调用（执行 r01，携带含实例标识的 previous_problem）
            JsonNode inputR01 = MAPPER.readTree("""
                    {
                      "materials": ["统一评审结论：甲级，复核通过"],
                      "field": { "name": "评定等级", "description": "评审结论等级" },
                      "options": ["甲", "乙", "丙"],
                      "previous_problem": {
                        "kind": "不清楚",
                        "position": "inst/s1[r01]/grade",
                        "found_at": "类型检查",
                        "reason": "重新核对等级"
                      }
                    }
                    """);

            AiCallResult firstResult = runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    new AiCallSpec("选择", "stub-claude-cli", "v1", "r01", "inst/s1[r01]/grade", inputR01),
                    backend,
                    (conn, execRowId) -> canonOut -> locateUniqueQuoteOrThrowInvalid(
                            srcService, conn, execRowId, "r01", List.of("src/d1"),
                            canonOut.get("quote").textValue()
                    )
            );

            assertThat(firstResult.cacheHit()).isFalse();
            assertThat(firstResult.output().path("selected").asText()).isEqualTo("甲");
            assertThat(stubCli.calls()).hasSize(1);

            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(1L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }

            ObjectNode stateAfterFirst = AiStateExporter.read(dataSource);
            JsonNode log0 = stateAfterFirst.path("ai_call_logs").get(0);
            assertThat(log0.path("instance_key").asText()).isEqualTo("stub-claude-cli");
            assertThat(log0.path("provider_type").asText()).isEqualTo("claude-cli");
            assertThat(log0.path("model_id").asText()).isEqualTo("claude-sonnet-4-stub");
            assertThat(log0.path("call_kind").asText()).isEqualTo("选择");
            assertThat(log0.path("prompt_version").asText()).isEqualTo("v1");
            assertThat(log0.path("fingerprint").asText()).isEqualTo(firstResult.fingerprint());
            assertThat(log0.path("cache_hit").asBoolean()).isFalse();
            assertThat(log0.path("execution_id").asText()).isEqualTo("r01");
            assertThat(log0.path("instance_position").asText()).isEqualTo("inst/s1[r01]/grade");
            assertThat(log0.path("status").asText()).isEqualTo("SUCCESS");
            assertThat(log0.path("reply").asText()).isEqualTo("{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲级\"}");
            assertThat(log0.has("error_message")).isFalse();

            // 第二次调用（跨执行 r02，剥离实例标识后指纹完全相同 -> 必须命中 ai_cache，底层模型调用次数保持为 1）
            JsonNode inputR02 = MAPPER.readTree("""
                    {
                      "materials": ["统一评审结论：甲级，复核通过"],
                      "field": { "name": "评定等级", "description": "评审结论等级" },
                      "options": ["甲", "乙", "丙"],
                      "previous_problem": {
                        "kind": "不清楚",
                        "position": "inst/s1[r02]/grade",
                        "found_at": "类型检查",
                        "reason": "重新核对等级"
                      }
                    }
                    """);

            AiCallResult secondResult = runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r02",
                    "s1",
                    new AiCallSpec("选择", "stub-claude-cli", "v1", "r02", "inst/s1[r02]/grade", inputR02),
                    backend,
                    (conn, execRowId) -> canonOut -> locateUniqueQuoteOrThrowInvalid(
                            srcService, conn, execRowId, "r02", List.of("src/d1"),
                            canonOut.get("quote").textValue()
                    )
            );

            assertThat(secondResult.cacheHit()).isTrue();
            assertThat(secondResult.fingerprint()).isEqualTo(firstResult.fingerprint());
            assertThat(secondResult.output()).isEqualTo(firstResult.output());
            assertThat(stubCli.calls()).hasSize(1);

            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(1L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(2L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }

            ObjectNode stateAfterSecond = AiStateExporter.read(dataSource);
            JsonNode log1 = stateAfterSecond.path("ai_call_logs").get(1);
            assertThat(log1.path("call_kind").asText()).isEqualTo("选择");
            assertThat(log1.path("fingerprint").asText()).isEqualTo(firstResult.fingerprint());
            assertThat(log1.path("cache_hit").asBoolean()).isTrue();
            assertThat(log1.path("execution_id").asText()).isEqualTo("r02");
            assertThat(log1.path("instance_position").asText()).isEqualTo("inst/s1[r02]/grade");
            assertThat(log1.path("status").asText()).isEqualTo("SUCCESS");
        }
    }

    @Test
    void nonJsonReplyAndHallucinatedQuoteThrowAiOutputInvalidRecordRawReplyAndLeaveCacheUnpolluted()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            seedTwoExecutionsAndClaudeCliModel(dataSource);

            SrcRuntimeService srcService = new SrcRuntimeService(dataSource);
            srcService.registerDoc("r01", "原始数据", "评审会定于2026-12-28下午召开。", null);

            DeterministicStubCli stubCli = new DeterministicStubCli();
            String nonJsonRawReply = "```json\n{\"found\":true,\"value\":\"评审会\",\"quote\":\"评审会\"}\n```";
            String hallucinatedQuoteReply =
                    "{\"found\":true,\"value\":\"架构评审会\",\"quote\":\"素材里根本不存在的幻觉引文\"}";
            stubCli.enqueueJsonReply(nonJsonRawReply);
            stubCli.enqueueJsonReply(hallucinatedQuoteReply);

            AiService aiService = buildAiService(dataSource, stubCli);
            RealModelInvocationBackend backend = new RealModelInvocationBackend(aiService);
            AiRuntimeService aiRuntimeService = new AiRuntimeService(dataSource);

            JsonNode extractInput = MAPPER.readTree("""
                    {
                      "materials": ["评审会定于2026-12-28下午召开。"],
                      "field": {
                        "name": "会议名称",
                        "description": "会议正式名称",
                        "type": { "base": "def/core/text" }
                      },
                      "params": [],
                      "prior_fields": []
                    }
                    """);
            AiCallSpec spec = new AiCallSpec(
                    "抽取",
                    "stub-claude-cli",
                    "v1",
                    "r01",
                    "inst/s1[r01]/event_name",
                    extractInput
            );

            // 1. 模型返回带 Markdown 围栏的非严格 JSON 文本 -> AI_OUTPUT_INVALID，保留原始 reply，ai_cache 零污染
            assertThatThrownBy(() -> runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    spec,
                    backend,
                    (conn, execRowId) -> canonOut -> {
                        if (canonOut.get("found").booleanValue()) {
                            locateUniqueQuoteOrThrowInvalid(
                                    srcService, conn, execRowId, "r01", List.of("src/d1"),
                                    canonOut.get("quote").textValue()
                            );
                        }
                    }
            ))
                    .isInstanceOf(me.mzj.baton.lang.ai.AiException.class)
                    .extracting(ex -> ((me.mzj.baton.lang.ai.AiException) ex).code())
                    .isEqualTo(AiErrorCode.AI_OUTPUT_INVALID);

            // 2. 模型返回合法 JSON 但 quote 在实例素材范围 locateQuoteOnConnection 中不存在 -> AI_OUTPUT_INVALID，ai_cache 零污染
            assertThatThrownBy(() -> runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    spec,
                    backend,
                    (conn, execRowId) -> canonOut -> {
                        if (canonOut.get("found").booleanValue()) {
                            locateUniqueQuoteOrThrowInvalid(
                                    srcService, conn, execRowId, "r01", List.of("src/d1"),
                                    canonOut.get("quote").textValue()
                            );
                        }
                    }
            ))
                    .isInstanceOf(me.mzj.baton.lang.ai.AiException.class)
                    .extracting(ex -> ((me.mzj.baton.lang.ai.AiException) ex).code())
                    .isEqualTo(AiErrorCode.AI_OUTPUT_INVALID);

            assertThat(stubCli.calls()).hasSize(2);
            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isZero();
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(2L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }

            ObjectNode exported = AiStateExporter.read(dataSource);
            JsonNode logs = exported.path("ai_call_logs");
            assertThat(logs).hasSize(2);

            assertThat(logs.get(0).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(0).path("cache_hit").asBoolean()).isFalse();
            assertThat(logs.get(0).path("reply").asText()).isEqualTo(nonJsonRawReply);
            assertThat(logs.get(0).path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");

            assertThat(logs.get(1).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(1).path("cache_hit").asBoolean()).isFalse();
            assertThat(logs.get(1).path("reply").asText()).isEqualTo(hallucinatedQuoteReply);
            assertThat(logs.get(1).path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");
        }
    }

    @Test
    void modelCallExceptionsConvertToInvocationFailureReturnAiInvocationFailedAndLeaveCacheUnpolluted()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            seedTwoExecutionsAndClaudeCliModel(dataSource);

            DeterministicStubCli stubCli = new DeterministicStubCli();
            stubCli.enqueueThrow(new AiException("模拟底层 CLI 通道调用超时 (timeout=30s)"));

            AiService aiService = buildAiService(dataSource, stubCli);
            RealModelInvocationBackend backendViaAiService = new RealModelInvocationBackend(aiService);
            AiRuntimeService aiRuntimeService = new AiRuntimeService(dataSource);

            JsonNode selectInput = MAPPER.readTree("""
                    {
                      "materials": ["统一评审结论：甲级"],
                      "field": { "name": "评定等级", "description": "评审结论等级" },
                      "options": ["甲", "乙", "丙"]
                    }
                    """);
            AiCallSpec spec = new AiCallSpec(
                    "选择",
                    "stub-claude-cli",
                    "v1",
                    "r01",
                    "inst/s1[r01]/grade",
                    selectInput
            );

            // 1. 经 AiService.invokeInstanceRawForFramework 抛出应用层 AiException -> AI_INVOCATION_FAILED
            assertThatThrownBy(() -> runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    spec,
                    backendViaAiService,
                    (conn, execRowId) -> null
            ))
                    .isInstanceOf(me.mzj.baton.lang.ai.AiException.class)
                    .satisfies(ex -> {
                        me.mzj.baton.lang.ai.AiException langEx = (me.mzj.baton.lang.ai.AiException) ex;
                        assertThat(langEx.code()).isEqualTo(AiErrorCode.AI_INVOCATION_FAILED);
                        assertThat(langEx.getMessage()).isEqualTo("模拟底层 CLI 通道调用超时 (timeout=30s)");
                    });

            // 2. 经包级构造器抛出无消息 RuntimeException -> 提取非空异常类名作为 InvocationFailure 消息
            AtomicInteger rawCallerCount = new AtomicInteger();
            RealModelInvocationBackend nullMessageExceptionBackend = new RealModelInvocationBackend((inst, prompt) -> {
                rawCallerCount.incrementAndGet();
                throw new IllegalStateException();
            });

            JsonNode canonSelect = SelectCallContract.INSTANCE.validateAndCanonicalizeInput(selectInput);
            BackendReply directFailureReply = nullMessageExceptionBackend.invoke(new AiInvocationContext(
                    AiCallKind.SELECT,
                    "stub-claude-cli",
                    "claude-cli",
                    "claude-sonnet-4-stub",
                    "v1",
                    "r01",
                    "inst/s1[r01]/grade",
                    canonSelect,
                    "{\"materials\":[\"统一评审结论：甲级\"]}",
                    "a".repeat(64),
                    "[baton-prompt/v1] 选择\n{}"
            ));
            assertThat(directFailureReply).isInstanceOf(BackendReply.InvocationFailure.class);
            assertThat(((BackendReply.InvocationFailure) directFailureReply).errorMessage())
                    .isEqualTo(IllegalStateException.class.getName());

            assertThatThrownBy(() -> runCallOnLockedExecution(
                    dataSource,
                    aiRuntimeService,
                    "r01",
                    "s1",
                    spec,
                    nullMessageExceptionBackend,
                    (conn, execRowId) -> null
            ))
                    .isInstanceOf(me.mzj.baton.lang.ai.AiException.class)
                    .extracting(ex -> ((me.mzj.baton.lang.ai.AiException) ex).code())
                    .isEqualTo(AiErrorCode.AI_INVOCATION_FAILED);

            // 3. 经包级构造器返回 null 回复时同样安全转为 InvocationFailure
            RealModelInvocationBackend nullReplyBackend = new RealModelInvocationBackend((inst, prompt) -> null);
            BackendReply nullReplyConverted = nullReplyBackend.invoke(new AiInvocationContext(
                    AiCallKind.SELECT,
                    "stub-claude-cli",
                    "claude-cli",
                    "claude-sonnet-4-stub",
                    "v1",
                    "r01",
                    "inst/s1[r01]/grade",
                    canonSelect,
                    "{\"materials\":[\"统一评审结论：甲级\"]}",
                    "b".repeat(64),
                    "[baton-prompt/v1] 选择\n{}"
            ));
            assertThat(nullReplyConverted).isInstanceOf(BackendReply.InvocationFailure.class);
            assertThat(((BackendReply.InvocationFailure) nullReplyConverted).errorMessage()).isNotBlank();

            assertThat(rawCallerCount.get()).isEqualTo(2);
            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isZero();
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(2L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }

            ObjectNode exported = AiStateExporter.read(dataSource);
            JsonNode logs = exported.path("ai_call_logs");
            assertThat(logs).hasSize(2);

            assertThat(logs.get(0).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(0).has("reply")).isFalse();
            assertThat(logs.get(0).path("error_message").asText())
                    .isEqualTo("模拟底层 CLI 通道调用超时 (timeout=30s)");

            assertThat(logs.get(1).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(1).has("reply")).isFalse();
            assertThat(logs.get(1).path("error_message").asText())
                    .isEqualTo(IllegalStateException.class.getName());
        }
    }

    @Test
    void invokeInstanceRawForFrameworkTrimsKeyValidatesAvailabilityAndNeverWritesDirectCallLogs() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            JsonNode state = MAPPER.readTree("""
                    {
                      "finalized": [%s],
                      "allocated_ids": ["r01"],
                      "executions": [
                        { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                      ],
                      "model_instances": [
                        {
                          "instance_key": "stub-claude-cli",
                          "name": "启用CLI实例",
                          "provider_key": "prov-claude-cli",
                          "provider_type": "claude-cli",
                          "provider_enabled": true,
                          "model_id": "claude-sonnet-4-stub",
                          "enabled": true,
                          "is_default": true
                        },
                        {
                          "instance_key": "disabled-cli",
                          "name": "停用CLI实例",
                          "provider_key": "prov-claude-cli",
                          "provider_type": "claude-cli",
                          "provider_enabled": true,
                          "model_id": "claude-haiku-stub",
                          "enabled": false,
                          "is_default": false
                        },
                        {
                          "instance_key": "unconfigured-openai",
                          "name": "未配密钥HTTP实例",
                          "provider_key": "prov-openai",
                          "provider_type": "openai",
                          "provider_enabled": true,
                          "model_id": "gpt-4o",
                          "enabled": true,
                          "is_default": false
                        }
                      ]
                    }
                    """.formatted(DEMO_ENTRY_V1));
            AiStateSeeder.seed(dataSource, state, true, AiCapabilities.CALL);

            DeterministicStubCli stubCli = new DeterministicStubCli();
            stubCli.enqueueJsonReply("{\"found\":false,\"result\":\"没有\"}");
            stubCli.enqueueJsonReply("direct-call-ok");

            AiService aiService = buildAiService(dataSource, stubCli);

            assertThatThrownBy(() -> aiService.invokeInstanceRawForFramework("stub-claude-cli", "   "))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> aiService.invokeInstanceRawForFramework("  ", "hello"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> aiService.invokeInstanceRawForFramework("missing-instance", "hello"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("missing-instance");
            assertThatThrownBy(() -> aiService.invokeInstanceRawForFramework("disabled-cli", "hello"))
                    .isInstanceOf(AiException.class)
                    .hasMessageContaining("disabled-cli");
            assertThatThrownBy(() -> aiService.invokeInstanceRawForFramework("unconfigured-openai", "hello"))
                    .isInstanceOf(AiException.class)
                    .hasMessageContaining("unconfigured-openai");

            String rawReply = aiService.invokeInstanceRawForFramework("  stub-claude-cli  ", "framework-prompt");
            assertThat(rawReply).isEqualTo("{\"found\":false,\"result\":\"没有\"}");

            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isZero();
            }

            // 对照验证既有直调入口 callInstance 行为零退化（仍写入 1 条 call_kind IS NULL 直调日志）
            String directReply = aiService.callInstance("stub-claude-cli", "direct-prompt");
            assertThat(directReply).isEqualTo("direct-call-ok");
            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(1L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isEqualTo(1L);
            }
        }
    }

    @Test
    void unitValueFieldEndToEndAutoRetryLoopWithRealModelInvocationBackendOnLocalStub() throws Exception {
        String personEntryV1 = """
                {
                  "identifier": "def/ai_demo/person",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "体检档案",
                  "sentence": "身高为{height}。",
                  "fields": [
                    {
                      "identifier": "height",
                      "name": "身高",
                      "quantity": "必填",
                      "type": "def/core/number",
                      "description": "实测身高米数",
                      "field_checks": [
                        { "scope": "本身", "form": "表达式", "content": "{height} 不低于 1 且 {height} 不高于 3" }
                      ]
                    }
                  ]
                }
                """;

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            JsonNode state = MAPPER.readTree("""
                    {
                      "finalized": [%s],
                      "allocated_ids": ["r01"],
                      "executions": [
                        { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/person@1", "status": "执行中" }
                      ],
                      "material_docs": [
                        { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "候选人实测身高为1.78米，体检合格。" }
                      ],
                      "instances": [
                        {
                          "instance_id": "r01",
                          "execution_id": "r01",
                          "type": "def/ai_demo/person@1",
                          "status": "处理中",
                          "voided": false,
                          "materials": [{ "position": "src/d1", "source": "上层传下" }],
                          "fields": [
                            { "field": "height", "quantity": "必填", "status": "待处理" }
                          ]
                        }
                      ],
                      "model_instances": [
                        {
                          "instance_key": "stub-claude-cli",
                          "name": "本地确定性桩Claude实例",
                          "provider_key": "prov-claude-cli",
                          "provider_type": "claude-cli",
                          "provider_enabled": true,
                          "model_id": "claude-sonnet-4-stub",
                          "enabled": true,
                          "is_default": true
                        }
                      ]
                    }
                    """.formatted(personEntryV1));
            ObjectNode before = UnitStateSeeder.seed(dataSource, state, true, UnitErrorCode.CAP_VALUE_FIELD);

            DeterministicStubCli stubCli = new DeterministicStubCli();
            // 第 1 轮返回带单位的 "1.78米" -> 字面量类型检查不通过记 p1 "不清楚"
            stubCli.enqueueJsonReply("{\"found\":true,\"value\":\"1.78米\",\"quote\":\"身高为1.78米\"}");
            // 第 2 轮携带 previous_problem 自动重试 1 次返回规范数值 "1.78" -> 类型检查与表达式校验均通过，p1 自动解决
            stubCli.enqueueJsonReply("{\"found\":true,\"value\":\"1.78\",\"quote\":\"1.78\"}");

            AiService aiService = buildAiService(dataSource, stubCli);
            RealModelInvocationBackend backend = new RealModelInvocationBackend(aiService);
            UnitRuntimeService unitService = new UnitRuntimeService(dataSource);

            ValueFieldResult result = unitService.valueField(
                    "r01",
                    "height",
                    Map.of(),
                    "stub-claude-cli",
                    "v1",
                    backend
            );

            assertThat(result.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(result.instance().fields()).hasSize(1);
            assertThat(result.instance().fields().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(result.instance().fields().get(0).result().literalValue()).isEqualTo("1.78");
            assertThat(result.instance().fields().get(0).result().source().materials())
                    .containsExactly("src/d1/9~12");
            assertThat(result.deferredChecks()).isEmpty();
            assertThat(result.problems()).hasSize(1);
            assertThat(result.problems().get(0).problemId()).isEqualTo("p1");
            assertThat(result.problems().get(0).outcome()).isEqualTo(ProblemOutcome.RESOLVED_AUTO);
            assertThat(result.problems().get(0).steps()).hasSize(1);
            assertThat(result.problems().get(0).steps().get(0).action()).isEqualTo("重新抽取");
            assertThat(result.problems().get(0).steps().get(0).result()).isEqualTo("自动重试通过");

            // 核对第 2 轮底层提示词已携带 previous_problem 确定性投影
            assertThat(stubCli.calls()).hasSize(2);
            assertThat(stubCli.calls().get(0).prompt()).doesNotContain("\"previous_problem\":");
            assertThat(stubCli.calls().get(1).prompt())
                    .contains("\"previous_problem\":")
                    .contains("\"inst/s1[r01]/height\"")
                    .contains("\"类型检查\"");

            // 核对 ai_cache 仅 2 条、ai_call_log 仅 2 条框架日志（call_kind IS NULL 直调日志为 0），且满足十项强不变量
            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(2L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(2L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }

            ObjectNode after = UnitStateExporter.read(dataSource);
            ObjectNode okResp = MAPPER.createObjectNode();
            okResp.set("ok", UnitStateExporter.toValueFieldResultJson(result));
            ObjectNode syntheticReq = MAPPER.createObjectNode();
            syntheticReq.put("instance_id", "r01");
            syntheticReq.put("field", "height");
            assertThat(UnitStateExpectation.verify(
                    UnitErrorCode.CAP_VALUE_FIELD,
                    syntheticReq,
                    okResp,
                    before,
                    after
            )).isEmpty();
        }
    }

    @Test
    void unitCompositeFieldEndToEndWithLocalHttpServerStubAndRealModelInvocationBackend() throws Exception {
        record CapturedHttpCall(String path, String authHeader, String model, String prompt) {
        }
        List<CapturedHttpCall> capturedHttpCalls = new ArrayList<>();
        Deque<String> stubReplies = new ArrayDeque<>();
        stubReplies.addLast("{\"found\":true,\"quote\":\"总部地址：杭州文三路。\"}");
        stubReplies.addLast("{\"conclusion\":\"是\",\"evidence_quotes\":[\"杭州文三路\"],\"reason\":\"出处明确为杭州总部办公地址\"}");
        stubReplies.addLast("{\"found\":true,\"value\":\"杭州\",\"quote\":\"杭州\"}");
        stubReplies.addLast("{\"found\":true,\"value\":\"文三路\",\"quote\":\"文三路\"}");

        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqJson = MAPPER.readTree(new String(reqBytes, StandardCharsets.UTF_8));
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String model = reqJson.path("model").asText();
            String prompt = reqJson.path("messages").path(0).path("content").asText();
            synchronized (capturedHttpCalls) {
                capturedHttpCalls.add(new CapturedHttpCall(
                        exchange.getRequestURI().getPath(),
                        auth,
                        model,
                        prompt
                ));
            }
            String replyContent;
            synchronized (stubReplies) {
                replyContent = stubReplies.pollFirst();
            }
            if (replyContent == null) {
                byte[] errBytes = "{\"error\":{\"message\":\"unexpected extra call\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(500, errBytes.length);
                exchange.getResponseBody().write(errBytes);
                exchange.close();
                return;
            }
            String respBody = MAPPER.writeValueAsString(Map.of(
                    "choices", List.of(Map.of(
                            "message", Map.of("role", "assistant", "content", replyContent)
                    ))
            ));
            byte[] respBytes = respBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });
        httpServer.start();

        String leafAddrV1 = """
                {
                  "identifier": "def/ai_demo/leaf_addr",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "办公地址",
                  "description": "办公地址详情",
                  "params": [
                    {
                      "identifier": "region_hint",
                      "name": "大区提示",
                      "quantity": "必填",
                      "type": "def/core/text"
                    }
                  ],
                  "sentence": "{city}市{street}。",
                  "fields": [
                    {
                      "identifier": "city",
                      "name": "城市",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "description": "所在城市",
                      "field_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "{city} 不等于 {$region_hint}"
                        }
                      ]
                    },
                    {
                      "identifier": "street",
                      "name": "街道",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "description": "所在街道"
                    }
                  ]
                }
                """;
        String compHostV1 = """
                {
                  "identifier": "def/ai_demo/comp_host",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "企业档案",
                  "sentence": "企业总部位于{hq_addr}。",
                  "fields": [
                    {
                      "identifier": "hq_addr",
                      "name": "总部地址",
                      "quantity": "必填",
                      "type": "def/ai_demo/leaf_addr@1",
                      "description": "企业正式总部地址",
                      "arguments": [
                        { "param": "region_hint", "value": "\\"华东\\"" }
                      ],
                      "field_checks": [
                        {
                          "scope": "本身",
                          "form": "自然语言",
                          "content": "出处片段 {hq_addr} 明确指向正式总部地址"
                        }
                      ]
                    }
                  ]
                }
                """;

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource dataSource = sandbox.dataSource();
            int port = httpServer.getAddress().getPort();
            JsonNode state = MAPPER.readTree("""
                    {
                      "finalized": [%s, %s],
                      "allocated_ids": ["r01"],
                      "executions": [
                        {
                          "execution_id": "r01",
                          "stage": "s1",
                          "entry_type": "def/ai_demo/comp_host@1",
                          "status": "执行中"
                        }
                      ],
                      "material_docs": [
                        {
                          "execution_id": "r01",
                          "doc": "src/d1",
                          "source": "原始数据",
                          "content": "档案摘要—总部地址：杭州文三路。"
                        }
                      ],
                      "instances": [
                        {
                          "instance_id": "r01",
                          "execution_id": "r01",
                          "type": "def/ai_demo/comp_host@1",
                          "status": "处理中",
                          "voided": false,
                          "materials": [{ "position": "src/d1", "source": "上层传下" }]
                        }
                      ],
                      "model_instances": [
                        {
                          "instance_key": "stub-openai-http",
                          "name": "本地HTTP桩OpenAI实例",
                          "provider_key": "prov-local-openai",
                          "provider_type": "openai",
                          "provider_enabled": true,
                          "model_id": "gpt-4o-stub",
                          "enabled": true,
                          "is_default": true
                        }
                      ]
                    }
                    """.formatted(leafAddrV1, compHostV1));
            UnitStateSeeder.seed(dataSource, state, true, UnitErrorCode.CAP_COMPOSITE_FIELD);

            // 为本地 HTTP 桩通道写入回环地址与加密密钥（不计入 UnitStateExporter 导出的确定性模型切片）
            ApiKeyCryptoService crypto = ApiKeyCryptoService.withRawKeyMaterial("baton-test-raw-key-5-2");
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE ai_provider_config SET base_url = ?, api_key = ? WHERE config_key = ?")) {
                ps.setString(1, "http://127.0.0.1:" + port + "/v1");
                ps.setString(2, crypto.encrypt("stub-local-http-key"));
                ps.setString(3, "prov-local-openai");
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            ObjectNode before = UnitStateExporter.read(dataSource);

            DeterministicStubCli unusedCli = new DeterministicStubCli();
            AiService aiService = buildAiService(dataSource, unusedCli);
            RealModelInvocationBackend backend = new RealModelInvocationBackend(aiService);
            UnitRuntimeService unitService = new UnitRuntimeService(dataSource);

            CompositeFieldResult result = unitService.compositeField(
                    "r01",
                    "hq_addr",
                    Map.of(),
                    true,
                    "stub-openai-http",
                    "v1",
                    backend
            );

            assertThat(result.instance().status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(result.instance().fields()).hasSize(1);
            assertThat(result.instance().fields().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(result.instance().fields().get(0).result().childInstanceId()).isEqualTo("r02");
            assertThat(result.instance().fields().get(0).result().source().materials())
                    .containsExactly("src/d1/6~16");

            assertThat(result.childInstance()).isNotNull();
            assertThat(result.childInstance().instanceId()).isEqualTo("r02");
            assertThat(result.childInstance().status()).isEqualTo(InstanceStatus.PROCESSING);
            assertThat(result.childInstance().fields()).hasSize(2);
            assertThat(result.childInstance().fields().get(0).result().literalValue()).isEqualTo("杭州");
            assertThat(result.childInstance().fields().get(1).result().literalValue()).isEqualTo("文三路");

            assertThat(result.childArgs()).hasSize(1);
            assertThat(result.childArgs().get(0).param()).isEqualTo("region_hint");
            assertThat(result.childArgs().get(0).passingMode()).isEqualTo("按值");
            assertThat(result.childArgs().get(0).value().path("value").asText()).isEqualTo("华东");
            assertThat(result.deferredChecks()).isEmpty();
            assertThat(result.problems()).isEmpty();

            // 核对本地 HttpServer 精确收到 4 次请求（定位出处 -> 前置自然语言字段校验 -> 子字段 city 抽取 -> 子字段 street 抽取）
            assertThat(unusedCli.calls()).isEmpty();
            assertThat(capturedHttpCalls).hasSize(4);
            for (CapturedHttpCall call : capturedHttpCalls) {
                assertThat(call.path()).isEqualTo("/v1/chat/completions");
                assertThat(call.authHeader()).isEqualTo("Bearer stub-local-http-key");
                assertThat(call.model()).isEqualTo("gpt-4o-stub");
                assertThat(call.prompt()).doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER);
            }
            assertThat(capturedHttpCalls.get(0).prompt()).contains("[baton-prompt/v1] 定位出处");
            assertThat(capturedHttpCalls.get(1).prompt())
                    .contains("“字段校验（自然语言）”调用模型（模板版本：v1）")
                    .contains("\"current\":{\"quote\":\"总部地址：杭州文三路。\"}");
            assertThat(capturedHttpCalls.get(2).prompt())
                    .contains("“抽取”调用模型（模板版本：v1）")
                    .contains("\"大区提示\"")
                    .contains("\"华东\"");
            assertThat(capturedHttpCalls.get(3).prompt())
                    .contains("“抽取”调用模型（模板版本：v1）")
                    .contains("\"prior_fields\":[{\"name\":\"城市\",\"value\":\"杭州\"}]");

            // 核对 ai_cache 精确 4 条、ai_call_log 精确 4 条框架日志（直调日志 0 条），且通过 UnitStateExpectation 全量不变量核验
            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_cache")).isEqualTo(4L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log")).isEqualTo(4L);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM ai_call_log WHERE call_kind IS NULL")).isZero();
            }

            ObjectNode after = UnitStateExporter.read(dataSource);
            ObjectNode okResp = MAPPER.createObjectNode();
            okResp.set("ok", UnitStateExporter.toCompositeFieldResultJson(result));
            ObjectNode syntheticReq = MAPPER.createObjectNode();
            syntheticReq.put("instance_id", "r01");
            syntheticReq.put("field", "hq_addr");
            assertThat(UnitStateExpectation.verify(
                    UnitErrorCode.CAP_COMPOSITE_FIELD,
                    syntheticReq,
                    okResp,
                    before,
                    after
            )).isEmpty();
        } finally {
            httpServer.stop(0);
        }
    }

    @FunctionalInterface
    private interface PostValidatorFactory {
        AiOutputPostValidator create(Connection conn, long executionRowId);
    }

    private static AiCallResult runCallOnLockedExecution(
            DataSource dataSource,
            AiRuntimeService aiRuntimeService,
            String executionId,
            String stage,
            AiCallSpec spec,
            RealModelInvocationBackend backend,
            PostValidatorFactory validatorFactory
    ) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long execRowId = lockExecutionRowForUpdate(conn, executionId);
                AiRuntimeService.ResolvedModelProvider resolvedProvider =
                        AiRuntimeService.checkModelEnabledOnConnection(conn, spec.modelInstance());
                AiOutputPostValidator postValidator = validatorFactory.create(conn, execRowId);
                AiCallResult result = aiRuntimeService.callOnConnection(
                        conn,
                        execRowId,
                        stage,
                        spec,
                        resolvedProvider,
                        backend,
                        postValidator
                );
                conn.commit();
                return result;
            } catch (me.mzj.baton.lang.ai.AiException aiEx) {
                if (aiEx.code() == AiErrorCode.AI_OUTPUT_INVALID
                        || aiEx.code() == AiErrorCode.AI_INVOCATION_FAILED
                        || aiEx.code() == AiErrorCode.FAKE_AI_NO_MATCH) {
                    conn.commit();
                } else {
                    conn.rollback();
                }
                throw aiEx;
            } catch (Throwable t) {
                conn.rollback();
                throw t;
            } finally {
                conn.setAutoCommit(origAuto);
            }
        }
    }

    private static void seedTwoExecutionsAndClaudeCliModel(DataSource dataSource) throws Exception {
        JsonNode state = MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01", "r02"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                    { "execution_id": "r02", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                  ],
                  "model_instances": [
                    {
                      "instance_key": "stub-claude-cli",
                      "name": "本地确定性桩Claude实例",
                      "provider_key": "prov-claude-cli",
                      "provider_type": "claude-cli",
                      "provider_enabled": true,
                      "model_id": "claude-sonnet-4-stub",
                      "enabled": true,
                      "is_default": true
                    }
                  ],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """.formatted(DEMO_ENTRY_V1));
        AiStateSeeder.seed(
                dataSource,
                state,
                true,
                AiCapabilities.CALL,
                AiCallContractRegistry.withDefaultContracts()
        );
    }

    private static AiService buildAiService(DataSource dataSource, CliExecutor stubCliExecutor) {
        JdbcClient jdbcClient = JdbcClient.create(dataSource);
        ApiKeyCryptoService cryptoService = ApiKeyCryptoService.withRawKeyMaterial("baton-test-raw-key-5-2");
        ProviderConfigRepository providerRepo = new ProviderConfigRepository(jdbcClient, cryptoService);
        ModelInstanceRepository instanceRepo = new ModelInstanceRepository(jdbcClient);
        AiCallLogRepository callLogRepo = new AiCallLogRepository(jdbcClient);
        AiConfigManagementService managementService =
                new AiConfigManagementService(providerRepo, instanceRepo, stubCliExecutor);
        HttpJsonSupport httpJsonSupport = new HttpJsonSupport(HttpClient.newHttpClient(), MAPPER);
        return new AiService(
                providerRepo,
                instanceRepo,
                callLogRepo,
                managementService,
                httpJsonSupport,
                stubCliExecutor,
                MAPPER
        );
    }

    private static void locateUniqueQuoteOrThrowInvalid(
            SrcRuntimeService srcService,
            Connection conn,
            long executionRowId,
            String executionId,
            List<String> scope,
            String quote
    ) {
        try {
            srcService.locateQuoteOnConnection(conn, executionRowId, executionId, scope, quote);
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.QUOTE_NOT_FOUND || ex.code() == SrcErrorCode.QUOTE_AMBIGUOUS) {
                throw new me.mzj.baton.lang.ai.AiException(
                        AiErrorCode.AI_OUTPUT_INVALID,
                        "引文唯一定位失败: " + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        } catch (SQLException sqlEx) {
            throw new IllegalStateException("测试定位引文 SQL 异常", sqlEx);
        }
    }

    private static long lockExecutionRowForUpdate(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE ident = ? FOR UPDATE")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
