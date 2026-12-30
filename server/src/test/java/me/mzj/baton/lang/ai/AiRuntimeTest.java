package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.ai.state.AiStateExpectation;
import me.mzj.baton.lang.ai.state.AiStateExporter;
import me.mzj.baton.lang.ai.state.AiStateSeeder;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.AiCapabilities;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.src.MaterialReadResult;
import me.mzj.baton.lang.src.QuoteLocationResult;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 4.5 AI 调用契约框架、假 AI 脚本、缓存复用与五分支留痕纯内核单元测试矩阵：
 * <ol>
 *   <li>通过 {@link CaseRunner#createDefault()} 执行 {@code /lang/TC-AI.json} 全量 80 条用例（含 {@link AiStateExpectation}
 *       后状态核对），并对全部 11 条 {@code ok} 正例（及全部 69 条 {@code error} 反例）用
 *       {@link CanonicalJsonPrinter#printJsonNode} 锁死每一层对象键序逐字节一致；</li>
 *   <li>顶层非对象输入守恒测试：对 {@code ai.validate_script}、{@code ai.call}、{@code ai.call_sequence}
 *       分别传入 {@code null}、{@code []}、{@code "str"}、{@code 123}、{@code true}，验证返回
 *       {@code FORMAT_STRUCTURE_INVALID} 且在预置了非空库表数据时前后数据库状态逐字节完全守恒；</li>
 *   <li>框架扩展性、提示词模板资源 {@code /baton/prompts/extract/v1.txt}、{@link AiModelRoutingConfig} 三级路由优先级、
 *       独立 {@link AiCallContractRegistry} 动态注册第二个测试契约与自定义 {@link AiInvocationBackend} 五分支闭环验证；</li>
 *   <li>{@link AiStateSeeder} 36 组单点违规反例矩阵（同时验证直调抛 {@link StateRejectedException}、经 {@link AiCapabilities}
 *       转抛 {@link CapabilityInputException}、单事务回滚后 {@link AiStateExporter#read} 精确等于 {@link AiStateExporter#emptyState()}
 *       且内置类型完好保留）及同 {@code provider_key} 两模型实例共享单行 {@code ai_provider_config} 正向核验；</li>
 *   <li>{@link AiStateExpectation} 16 组负向单点篡改反例矩阵（覆盖四大守恒切片篡改、前置报错残留、未命中成功漏写缓存/日志、
 *       命中缓存篡改 {@code cache_hit}、{@code AI_OUTPUT_INVALID} 漏记原始 {@code reply} 或误写缓存、{@code ok} 返回对象与缓存
 *       {@code output} 字段键序打乱、缺失状态附件）；</li>
 *   <li>多线程并发写验证（双端共享静态方法）：① 8 线程 {@link CyclicBarrier} 同指纹首次并发 {@code ai.call} 竞争；
 *       ② 12 线程多指纹混合成功与三类调用期失败并发只增不删留痕及缓存纯净性核对；</li>
 *   <li>纯内核独立编译守卫测试：仅挂载 Jackson 核心三 JAR 使用系统 {@link JavaCompiler} 全量独立编译
 *       {@code me.mzj.baton.lang.**}。</li>
 * </ol>
 */
public class AiRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String DEMO_ENTRY_V1 = """
            {
              "identifier": "def/ai_demo/entry",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "AI测试入口",
              "sentence": "标题为{title}。",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "文档标题" }
              ]
            }
            """;

    private static final String SAMPLE_EXTRACT_INPUT_JSON = """
            {
              "materials": ["对账耗时0.5小时"],
              "field": {
                "name": "对账耗时",
                "description": "月底对账耗时小时数",
                "type": { "base": "def/core/number" }
              },
              "params": [
                { "name": "所属位置", "value": "inst/s1[r01]/title" }
              ],
              "prior_fields": []
            }
            """;

    // =========================================================================
    // 1. 全量 80 条 TC-AI 用例执行与规范 JSON 键序逐字节比对
    // =========================================================================

    @Test
    void tcAiAll80CasesPassAndAll11OkCasesMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = AiRuntimeTest.class.getResourceAsStream("/lang/TC-AI.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-AI.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-AI");
        assertThat(group.cases()).hasSize(80);

        CaseRunner runner = CaseRunner.createDefault();
        int okCount = 0;
        int errorCount = 0;
        int validateCount = 0;
        int callCount = 0;
        int seqCount = 0;

        for (CaseGroupFile.CaseItem item : group.cases()) {
            switch (item.capability()) {
                case AiCapabilities.VALIDATE_SCRIPT -> validateCount++;
                case AiCapabilities.CALL -> callCount++;
                case AiCapabilities.CALL_SEQUENCE -> seqCount++;
                default -> throw new AssertionError("未知的 TC-AI 能力: " + item.capability());
            }

            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 执行失败: " + result.failureReason())
                    .isTrue();
            assertThat(result.actualResponse()).isNotNull();

            if (AiCapabilities.VALIDATE_SCRIPT.equals(item.capability())) {
                assertThat(AiStateExpectation.verifyValidateScriptResponse(result.actualResponse()))
                        .as("用例 " + item.id() + " ai.validate_script 响应结构与固定键序核对失败")
                        .isEmpty();
            }

            if (item.expect().has("ok")) {
                okCount++;
            } else {
                errorCount++;
            }

            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出 JSON 每一层对象键序必须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(validateCount).isEqualTo(22);
        assertThat(callCount).isEqualTo(38);
        assertThat(seqCount).isEqualTo(20);
        assertThat(okCount).isEqualTo(11);
        assertThat(errorCount).isEqualTo(69);
    }

    // =========================================================================
    // 2. 顶层非对象输入守恒测试（含预置非空库表数据时前后状态完全守恒）
    // =========================================================================

    @Test
    void topLevelNonObjectInputsReturnFormatStructureInvalidAndPreserveNonEmptyPreSeededDatabaseState()
            throws Exception {
        List<JsonNode> nonObjectJsonInputs = List.of(
                NullNode.getInstance(),
                MAPPER.readTree("[]"),
                MAPPER.readTree("\"str\""),
                MAPPER.readTree("123"),
                MAPPER.readTree("true")
        );
        assertThat(nonObjectJsonInputs).hasSize(5);

        List<String> allThreeCaps = List.of(
                AiCapabilities.VALIDATE_SCRIPT,
                AiCapabilities.CALL,
                AiCapabilities.CALL_SEQUENCE
        );
        JsonNode expectedErr = MAPPER.readTree("{\"error\": \"FORMAT_STRUCTURE_INVALID\"}");

        // 2.1 默认注册表 + CaseRunner（含 PostStateVerifier 核对）及直传 Java null 引用
        CaseRunner defaultRunner = CaseRunner.createDefault();
        for (String cap : allThreeCaps) {
            for (int i = 0; i < nonObjectJsonInputs.size(); i++) {
                CaseGroupFile.CaseItem synth = new CaseGroupFile.CaseItem(
                        "SYNTH-AI-NON-OBJ-" + cap + "-" + i,
                        cap,
                        List.of("SYNTH/non_obj"),
                        "顶层非对象输入核对 #" + i,
                        nonObjectJsonInputs.get(i),
                        expectedErr
                );
                CaseRunner.CaseRunResult res = defaultRunner.runCase(synth);
                assertThat(res.passed())
                        .as(cap + " 输入 #" + i + " 必须通过: " + res.failureReason())
                        .isTrue();
                assertThat(CanonicalJsonPrinter.printJsonNode(res.actualResponse()))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(expectedErr));
            }

            // 直传 Java null 引用
            CallContext nullCtx = DefaultCapabilities.registry().newCallContext();
            JsonNode nullRes = nullCtx.call(cap, null);
            assertThat(CanonicalJsonPrinter.printJsonNode(nullRes))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(expectedErr));
            if (!AiCapabilities.VALIDATE_SCRIPT.equals(cap)) {
                JsonNode attached = nullCtx.attachments().get(AiCapabilities.STATE_ATTACHMENT);
                assertThat(attached).isNotNull();
                assertThat(CanonicalJsonPrinter.printJsonNode(attached.get("before")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(AiStateExporter.emptyState()));
                assertThat(CanonicalJsonPrinter.printJsonNode(attached.get("after")))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(AiStateExporter.emptyState()));
            }
        }

        // 2.2 在已预置非空业务与 AI 四表数据的沙盒库上绑定不清空会话，验证有状态能力收到全部非对象输入后物理库表完全守恒
        try (H2SandboxDatabase preSeededSandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = preSeededSandbox.dataSource();
            ObjectNode seededBefore = AiStateSeeder.seed(
                    ds,
                    MAPPER.readTree(buildValidComplexBaseStateJson()),
                    true,
                    AiCapabilities.CALL
            );
            assertThat(seededBefore.path("executions")).isNotEmpty();
            assertThat(seededBefore.path("model_instances")).isNotEmpty();
            assertThat(seededBefore.path("ai_cache")).isNotEmpty();
            assertThat(seededBefore.path("ai_call_logs")).isNotEmpty();
            String expectedDbText = CanonicalJsonPrinter.printJsonNode(seededBefore);

            CapabilityRegistry.Builder customBuilder = CapabilityRegistry.builder();
            AiCapabilities.registerAll(customBuilder, seedBuiltins -> new DbCapabilities.SandboxSession() {
                @Override
                public DataSource dataSource() {
                    return ds;
                }

                @Override
                public void close() {
                    // 不销毁底层沙盒以核对调用后库表守恒
                }
            });
            CapabilityRegistry preSeededRegistry = customBuilder.build();
            CaseRunner preSeededRunner = new CaseRunner(preSeededRegistry);

            for (String statefulCap : List.of(AiCapabilities.CALL, AiCapabilities.CALL_SEQUENCE)) {
                for (int i = 0; i < nonObjectJsonInputs.size(); i++) {
                    CaseGroupFile.CaseItem synth = new CaseGroupFile.CaseItem(
                            "PRE-SEEDED-NON-OBJ-" + statefulCap + "-" + i,
                            statefulCap,
                            List.of("SYNTH/pre_seeded_non_obj"),
                            "预置非空库表顶层非对象守恒 #" + i,
                            nonObjectJsonInputs.get(i),
                            expectedErr
                    );
                    CaseRunner.CaseRunResult res = preSeededRunner.runCase(synth);
                    assertThat(res.passed())
                            .as(statefulCap + " 非空库表下非对象输入 #" + i + " 必须通过: " + res.failureReason())
                            .isTrue();
                    assertThat(CanonicalJsonPrinter.printJsonNode(AiStateExporter.read(ds)))
                            .as(statefulCap + " 非对象输入 #" + i + " 不得改动已预置的非空数据库状态")
                            .isEqualTo(expectedDbText);
                }

                CallContext rawNullCtx = preSeededRegistry.newCallContext();
                JsonNode rawNullRes = rawNullCtx.call(statefulCap, null);
                assertThat(rawNullRes).isEqualTo(expectedErr);
                assertThat(CanonicalJsonPrinter.printJsonNode(AiStateExporter.read(ds)))
                        .isEqualTo(expectedDbText);
            }
        }
    }

    // =========================================================================
    // 3. 框架扩展性、提示词模板资源、三级模型路由与自定义契约/调用后端闭环单测
    // =========================================================================

    @Test
    void promptTemplateLoaderModelRoutingAndCustomContractWithBackendReuseFullFrameworkPipeline() throws Exception {
        // 3.1 PromptTemplateLoader 读取 /baton/prompts/extract/v1.txt 与缺失版本报错
        String templateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.EXTRACT, "v1");
        assertThat(templateV1)
                .contains(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains("抽取")
                .contains("\"found\"")
                .contains("没有");

        JsonNode canonExtractIn = ExtractCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree(SAMPLE_EXTRACT_INPUT_JSON)
        );
        String renderedPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.EXTRACT, "v1", canonExtractIn);
        assertThat(renderedPrompt)
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonExtractIn));

        // 校验步骤 5.2 新增的 select/v1.txt 与 field_check_nl/v1.txt 类路径模板加载、唯一占位符与渲染
        String selectTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.SELECT, "v1");
        assertThat(countOccurrences(selectTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(selectTemplateV1)
                .contains("选择")
                .contains("\"selected\"")
                .contains("\"没有\"");
        JsonNode canonSelectIn = SelectCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["评审等级：甲"],
                  "field": { "name": "等级", "description": "评审等级" },
                  "options": ["甲", "乙", "丙"]
                }
                """));
        String renderedSelectPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.SELECT, "v1", canonSelectIn);
        assertThat(renderedSelectPrompt)
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonSelectIn));

        String fieldCheckNlTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.FIELD_CHECK_NL, "v1");
        assertThat(countOccurrences(fieldCheckNlTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(fieldCheckNlTemplateV1)
                .contains("字段校验（自然语言）")
                .contains("\"conclusion\"")
                .contains("\"evidence_quotes\"")
                .contains("\"reason\"");
        JsonNode canonNlIn = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "备注", "description": "核对备注" },
                  "scope": "本身",
                  "check_text": "{remark} 与 {$goal} 口径一致",
                  "current": { "value": "口径完全吻合", "quote": "口径完全吻合" },
                  "bindings": [
                    { "ref": "remark", "name": "备注", "value": "口径完全吻合" },
                    { "ref": "$goal", "name": "目标", "value": "口径一致" }
                  ]
                }
                """));
        String renderedNlPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.FIELD_CHECK_NL, "v1", canonNlIn);
        assertThat(renderedNlPrompt)
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonNlIn));

        // 校验步骤 5.3 新增的 locate_source/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String locateTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.LOCATE_SOURCE, "v1");
        assertThat(locateTemplateV1).startsWith("[baton-prompt/v1] 定位出处");
        assertThat(countOccurrences(locateTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(locateTemplateV1)
                .contains("\"found\"")
                .contains("\"quote\"")
                .contains("\"没有\"");
        JsonNode canonLocateIn = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["总部位于杭州文三路。"],
                  "field": { "name": "总部地址" },
                  "target_type": { "name": "地址", "sentence": "{city}市{street}。" }
                }
                """));
        String renderedLocatePrompt = PromptTemplateLoader.renderPrompt(AiCallKind.LOCATE_SOURCE, "v1", canonLocateIn);
        assertThat(renderedLocatePrompt)
                .startsWith("[baton-prompt/v1] 定位出处")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonLocateIn));

        // 校验步骤 5.4 新增的 list_items/v1.txt 与 verify_list_completeness/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String listItemsTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.LIST_ITEMS, "v1");
        assertThat(listItemsTemplateV1).startsWith("[baton-prompt/v1] 列项");
        assertThat(countOccurrences(listItemsTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(listItemsTemplateV1)
                .contains("\"items\"")
                .contains("\"quote\"");
        JsonNode canonListItemsIn = ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["标签：后端、网关。"],
                  "field": { "name": "模块标签" },
                  "element_type": { "name": "文本" }
                }
                """));
        String renderedListItemsPrompt =
                PromptTemplateLoader.renderPrompt(AiCallKind.LIST_ITEMS, "v1", canonListItemsIn);
        assertThat(renderedListItemsPrompt)
                .startsWith("[baton-prompt/v1] 列项")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonListItemsIn));

        String completenessTemplateV1 =
                PromptTemplateLoader.loadTemplate(AiCallKind.VERIFY_LIST_COMPLETENESS, "v1");
        assertThat(completenessTemplateV1).startsWith("[baton-prompt/v1] 列全核验");
        assertThat(countOccurrences(completenessTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(completenessTemplateV1)
                .contains("\"complete\"")
                .contains("\"has_duplicate\"")
                .contains("\"duplicate_groups\"")
                .contains("\"reason\"");
        JsonNode canonCompletenessIn =
                VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "materials": ["标签：后端、网关。"],
                          "field": { "name": "模块标签" },
                          "items": [
                            { "index": 1, "quote": "后端" },
                            { "index": 2, "quote": "网关" }
                          ]
                        }
                        """));
        String renderedCompletenessPrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.VERIFY_LIST_COMPLETENESS,
                "v1",
                canonCompletenessIn
        );
        assertThat(renderedCompletenessPrompt)
                .startsWith("[baton-prompt/v1] 列全核验")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonCompletenessIn));

        // 校验步骤 5.5 新增的 type_check_nl/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String typeCheckNlTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.TYPE_CHECK_NL, "v1");
        assertThat(typeCheckNlTemplateV1).startsWith("[baton-prompt/v1] 类型校验（自然语言）");
        assertThat(countOccurrences(typeCheckNlTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(typeCheckNlTemplateV1)
                .contains("\"conclusion\"")
                .contains("\"involved_fields\"")
                .contains("\"evidence_quotes\"")
                .contains("\"reason\"");
        JsonNode canonTypeCheckNlIn = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "sentence": "池{pool}含下界{low}[上界{high} | 无上界]主项{chosen}。",
                  "check_text": "{chosen} 与 {low} 档位匹配",
                  "bindings": [
                    { "ref": "chosen", "name": "主项", "value": "A档" },
                    { "ref": "low", "name": "下界", "value": "100" }
                  ]
                }
                """));
        String renderedTypeCheckNlPrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.TYPE_CHECK_NL,
                "v1",
                canonTypeCheckNlIn
        );
        assertThat(renderedTypeCheckNlPrompt)
                .startsWith("[baton-prompt/v1] 类型校验（自然语言）")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonTypeCheckNlIn));

        // 校验步骤 5.6 新增的 verify_reconstruction/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String verifyReconTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.VERIFY_RECONSTRUCTION, "v1");
        assertThat(verifyReconTemplateV1).startsWith("[baton-prompt/v1] 还原检查");
        assertThat(countOccurrences(verifyReconTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        assertThat(verifyReconTemplateV1)
                .contains("\"covered\"")
                .contains("\"omitted\"")
                .contains("\"unassigned\"");
        JsonNode canonVerifyReconIn =
                VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "rendered_sentence": "部门\\"研发部\\"配置人数2人。",
                          "materials": ["研发部配置人数2人，限额10人。"],
                          "fields": [
                            { "identifier": "dept", "name": "部门", "description": "所属部门" },
                            { "identifier": "cap", "name": "限额" }
                          ]
                        }
                        """));
        String renderedVerifyReconPrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.VERIFY_RECONSTRUCTION,
                "v1",
                canonVerifyReconIn
        );
        assertThat(renderedVerifyReconPrompt)
                .startsWith("[baton-prompt/v1] 还原检查")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonVerifyReconIn));

        // 校验步骤 6.1 新增的 infer/v1.txt、verify_inference/v1.txt 与 verify_lookback_attribution/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String inferTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.INFER, "v1");
        assertThat(inferTemplateV1)
                .startsWith("[baton-prompt/v1] 推断")
                .doesNotContain("\0")
                .contains("\"found\"")
                .contains("\"basis_fields\"")
                .contains("\"evidence_quotes\"")
                .contains("\"reasoning\"")
                .contains("\"没有\"");
        assertThat(countOccurrences(inferTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        JsonNode canonInferIn = InferCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["评审会定于2026-06-10当日闭会。"],
                  "field": {
                    "name": "结束",
                    "description": "结束时间",
                    "type": { "base": "def/core/time_point" }
                  },
                  "params": [],
                  "prior_fields": [{ "name": "开始", "value": "2026-06-10" }]
                }
                """));
        String renderedInferPrompt = PromptTemplateLoader.renderPrompt(AiCallKind.INFER, "v1", canonInferIn);
        assertThat(renderedInferPrompt)
                .startsWith("[baton-prompt/v1] 推断")
                .doesNotContain("\0")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonInferIn));

        String verifyInferTemplateV1 = PromptTemplateLoader.loadTemplate(AiCallKind.VERIFY_INFERENCE, "v1");
        assertThat(verifyInferTemplateV1)
                .startsWith("[baton-prompt/v1] 推断核验")
                .doesNotContain("\0")
                .contains("\"conclusion\"")
                .contains("\"reason\"");
        assertThat(countOccurrences(verifyInferTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        JsonNode canonVerifyInferIn = VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "结束", "description": "结束时间" },
                  "inferred_value": "2026-06-10",
                  "basis_fields": [{ "name": "开始", "value": "2026-06-10" }],
                  "evidence_quotes": ["当日闭会"],
                  "reasoning": "当日闭会即同一天结束"
                }
                """));
        String renderedVerifyInferPrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.VERIFY_INFERENCE,
                "v1",
                canonVerifyInferIn
        );
        assertThat(renderedVerifyInferPrompt)
                .startsWith("[baton-prompt/v1] 推断核验")
                .doesNotContain("\0")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonVerifyInferIn));

        String verifyLookbackTemplateV1 =
                PromptTemplateLoader.loadTemplate(AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION, "v1");
        assertThat(verifyLookbackTemplateV1)
                .startsWith("[baton-prompt/v1] 回查核验（归属）")
                .doesNotContain("\0")
                .contains("\"conclusion\"")
                .contains("\"reason\"");
        assertThat(countOccurrences(verifyLookbackTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        JsonNode canonVerifyLookbackIn =
                VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "filled_fields": [{ "name": "姓名", "value": "李四" }],
                          "candidate_quote": "李四是否会员：是",
                          "sibling_items": []
                        }
                        """));
        String renderedVerifyLookbackPrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION,
                "v1",
                canonVerifyLookbackIn
        );
        assertThat(renderedVerifyLookbackPrompt)
                .startsWith("[baton-prompt/v1] 回查核验（归属）")
                .doesNotContain("\0")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonVerifyLookbackIn));

        // 校验步骤 6.2 新增的 generate_guide_question/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String guideQuestionTemplateV1 =
                PromptTemplateLoader.loadTemplate(AiCallKind.GENERATE_GUIDE_QUESTION, "v1");
        assertThat(guideQuestionTemplateV1)
                .startsWith("[baton-prompt/v1] 生成引导问题")
                .doesNotContain("\0")
                .contains("\"question\"")
                .contains("\"options\"");
        assertThat(countOccurrences(guideQuestionTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        JsonNode canonGuideQuestionIn =
                GenerateGuideQuestionCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "problem": {
                            "kind": "缺失",
                            "position": "inst/s1[r01]/name",
                            "found_at": "抽取",
                            "reason": "素材中未提及姓名"
                          },
                          "field": {
                            "name": "姓名",
                            "description": "人的姓名",
                            "fill_mode": "抽取",
                            "type": { "base": "def/core/text" }
                          },
                          "asked_questions": []
                        }
                        """));
        String renderedGuideQuestionPrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.GENERATE_GUIDE_QUESTION,
                "v1",
                canonGuideQuestionIn
        );
        assertThat(renderedGuideQuestionPrompt)
                .startsWith("[baton-prompt/v1] 生成引导问题")
                .doesNotContain("\0")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonGuideQuestionIn));

        // 校验步骤 6.3 新增的 determine_impact_scope/v1.txt 类路径模板加载、头标、唯一占位符与渲染
        String impactScopeTemplateV1 =
                PromptTemplateLoader.loadTemplate(AiCallKind.DETERMINE_IMPACT_SCOPE, "v1");
        assertThat(impactScopeTemplateV1)
                .startsWith("[baton-prompt/v1] 影响范围判定")
                .doesNotContain("\0")
                .contains("\"propagate\"")
                .contains("\"target_position\"")
                .contains("\"evidence_quotes\"")
                .contains("\"reason\"");
        assertThat(countOccurrences(impactScopeTemplateV1, PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)).isEqualTo(1);
        JsonNode canonImpactScopeIn =
                DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "annotation_text": "杜甫不是会员。",
                          "question_text": "请问杜甫是会员吗？",
                          "instances": [
                            {
                              "position": "inst/s1[r01]/members[r02]",
                              "type_name": "人",
                              "type_description": "一个人的基本信息。",
                              "rendered_sentence": "杜甫，是否会员：（待补：是否会员）。"
                            },
                            {
                              "position": "inst/s1[r01]",
                              "type_name": "团队",
                              "rendered_sentence": "云帆团队，成员有杜甫。"
                            }
                          ]
                        }
                        """));
        String renderedImpactScopePrompt = PromptTemplateLoader.renderPrompt(
                AiCallKind.DETERMINE_IMPACT_SCOPE,
                "v1",
                canonImpactScopeIn
        );
        assertThat(renderedImpactScopePrompt)
                .startsWith("[baton-prompt/v1] 影响范围判定")
                .doesNotContain("\0")
                .doesNotContain(PromptTemplateLoader.INPUT_JSON_PLACEHOLDER)
                .contains(CanonicalJsonPrinter.printCompactJsonNode(canonImpactScopeIn));

        assertThatThrownBy(() -> PromptTemplateLoader.loadTemplate(AiCallKind.EXTRACT, "v999"))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        assertThatThrownBy(() -> PromptTemplateLoader.loadTemplate(AiCallKind.EXTRACT, "../v1"))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        assertThatThrownBy(() -> PromptTemplateLoader.loadTemplate("BAD-SLUG", "v1"))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));

        // 3.2 AiModelRoutingConfig 三级路由优先级：显式传参 > 按 AiCallKind 覆盖 > 默认实例
        AiModelRoutingConfig routing = AiModelRoutingConfig.of(
                "inst-global-default",
                Map.of(AiCallKind.DYNAMIC_DEFINE, "inst-dyndef-route")
        );
        assertThat(routing.defaultModelInstance()).isEqualTo("inst-global-default");
        assertThat(routing.resolveModelInstance(AiCallKind.DYNAMIC_DEFINE, "inst-explicit"))
                .isEqualTo("inst-explicit");
        assertThat(routing.resolveModelInstance(AiCallKind.EXTRACT, "inst-explicit"))
                .isEqualTo("inst-explicit");
        assertThat(routing.resolveModelInstance(AiCallKind.DYNAMIC_DEFINE, null))
                .isEqualTo("inst-dyndef-route");
        assertThat(routing.resolveModelInstance(AiCallKind.EXTRACT, null))
                .isEqualTo("inst-global-default");

        assertThatThrownBy(() -> AiModelRoutingConfig.ofDefault("bad key with spaces"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiModelRoutingConfig.of("ok-default", Map.of(AiCallKind.EXTRACT, "")))
                .isInstanceOf(IllegalArgumentException.class);

        // 3.3 向独立 AiCallContractRegistry 动态注册尚未默认注册的测试契约（阶段 7 "动态定义" 桩契约）并注入自定义 AiInvocationBackend
        AiCallContract stubDynamicDefineContract = new StubDynamicDefineContract();
        AiCallContractRegistry customRegistry = AiCallContractRegistry.createMutableWithDefaults()
                .register(stubDynamicDefineContract)
                .freeze();
        assertThat(customRegistry.isFrozen()).isTrue();
        assertThat(customRegistry.registeredKinds())
                .containsExactly(
                        AiCallKind.EXTRACT,
                        AiCallKind.SELECT,
                        AiCallKind.LOCATE_SOURCE,
                        AiCallKind.LIST_ITEMS,
                        AiCallKind.INFER,
                        AiCallKind.DYNAMIC_DEFINE,
                        AiCallKind.GENERATE_GUIDE_QUESTION,
                        AiCallKind.FIELD_CHECK_NL,
                        AiCallKind.TYPE_CHECK_NL,
                        AiCallKind.VERIFY_INFERENCE,
                        AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION,
                        AiCallKind.VERIFY_LIST_COMPLETENESS,
                        AiCallKind.VERIFY_RECONSTRUCTION,
                        AiCallKind.DETERMINE_IMPACT_SCOPE
                );
        assertThatThrownBy(() -> customRegistry.register(stubDynamicDefineContract))
                .isInstanceOf(IllegalStateException.class);

        // 确认全局默认注册表按枚举顺序精确注册 13 种调用契约，且尚未注册阶段 7 的 DYNAMIC_DEFINE
        assertThat(AiCallContractRegistry.withDefaultContracts().isFrozen()).isTrue();
        assertThat(AiCallContractRegistry.withDefaultContracts().registeredKinds())
                .containsExactly(
                        AiCallKind.EXTRACT,
                        AiCallKind.SELECT,
                        AiCallKind.LOCATE_SOURCE,
                        AiCallKind.LIST_ITEMS,
                        AiCallKind.INFER,
                        AiCallKind.GENERATE_GUIDE_QUESTION,
                        AiCallKind.FIELD_CHECK_NL,
                        AiCallKind.TYPE_CHECK_NL,
                        AiCallKind.VERIFY_INFERENCE,
                        AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION,
                        AiCallKind.VERIFY_LIST_COMPLETENESS,
                        AiCallKind.VERIFY_RECONSTRUCTION,
                        AiCallKind.DETERMINE_IMPACT_SCOPE
                );
        assertThat(AiCallContractRegistry.withDefaultContracts().isRegistered(AiCallKind.DYNAMIC_DEFINE)).isFalse();

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            AiStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                              ],
                              "model_instances": [
                                {
                                  "instance_key": "inst-global-default",
                                  "provider_key": "prov-ext",
                                  "provider_type": "openai",
                                  "model_id": "gpt-4o-mini"
                                },
                                {
                                  "instance_key": "inst-dyndef-route",
                                  "provider_key": "prov-ext",
                                  "provider_type": "openai",
                                  "model_id": "gpt-4.1"
                                }
                              ]
                            }
                            """.formatted(DEMO_ENTRY_V1)),
                    true,
                    AiCapabilities.CALL,
                    customRegistry
            );

            AiRuntimeService customService = new AiRuntimeService(ds, customRegistry, routing);
            AtomicInteger backendInvocations = new AtomicInteger();

            // (a) 新契约输入不合规 -> 抛 FORMAT_VALUE_INVALID，零缓存、零日志
            AiCallSpec badInputSpec = new AiCallSpec(
                    "动态定义", null, null, "r01", "inst/s1[r01]/title",
                    MAPPER.readTree("{\"clues\": []}")
            );
            assertThatThrownBy(() -> customService.call(badInputSpec, ctx -> {
                backendInvocations.incrementAndGet();
                return new BackendReply.ReplyText("{\"inferred\":\"A\"}");
            }))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
            assertThat(backendInvocations.get()).isZero();
            assertThat(AiStateExporter.read(ds).path("ai_cache")).isEmpty();
            assertThat(AiStateExporter.read(ds).path("ai_call_logs")).isEmpty();

            // (b) 分支 ①：首次合法调用 -> 按路由表自动选中 inst-dyndef-route，调用自定义后端、写缓存 + cache_hit=false SUCCESS 日志
            AiCallSpec firstValidSpec = new AiCallSpec(
                    "动态定义",
                    null,
                    null,
                    "r01",
                    "inst/s1[r01]/title",
                    MAPPER.readTree("{\"clues\": [\"甲\", \"乙\"], \"target_pos\": \"inst/s1[r01]/title\"}")
            );
            AiCallResult firstRes = customService.call(firstValidSpec, ctx -> {
                backendInvocations.incrementAndGet();
                assertThat(ctx.callKind()).isEqualTo(AiCallKind.DYNAMIC_DEFINE);
                assertThat(ctx.modelInstance()).isEqualTo("inst-dyndef-route");
                assertThat(ctx.modelId()).isEqualTo("gpt-4.1");
                return new BackendReply.ReplyText("{\"inferred\": \"甲\"}");
            });
            assertThat(backendInvocations.get()).isEqualTo(1);
            assertThat(firstRes.cacheHit()).isFalse();
            assertThat(firstRes.modelInstance()).isEqualTo("inst-dyndef-route");
            assertThat(firstRes.promptVersion()).isEqualTo("v1-dyn");
            assertThat(firstRes.output()).isEqualTo(MAPPER.readTree("{\"inferred\":\"甲\"}"));

            // (c) 分支 ②：仅位置中的实例标识由 [r01] 换成 [r88] -> 去标识指纹相同，直接命中缓存跳过自定义后端！
            AiCallSpec secondHitSpec = new AiCallSpec(
                    "动态定义",
                    null,
                    null,
                    "r01",
                    "inst/s1[r01]/title",
                    MAPPER.readTree("{\"clues\": [\"甲\", \"乙\"], \"target_pos\": \"inst/s1[r88]/title\"}")
            );
            AiCallResult secondRes = customService.call(secondHitSpec, ctx -> {
                backendInvocations.incrementAndGet();
                throw new AssertionError("命中缓存时绝不应调用后端");
            });
            assertThat(backendInvocations.get()).isEqualTo(1);
            assertThat(secondRes.cacheHit()).isTrue();
            assertThat(secondRes.fingerprint()).isEqualTo(firstRes.fingerprint());
            assertThat(secondRes.output()).isEqualTo(MAPPER.readTree("{\"inferred\":\"甲\"}"));

            // (d) 分支 ③：新输入，自定义后端返回带多余键的输出 -> AI_OUTPUT_INVALID，不写缓存，写 FAILED 日志且记录原始 reply
            AiCallSpec invalidOutSpec = new AiCallSpec(
                    "动态定义",
                    null,
                    null,
                    "r01",
                    "inst/s1[r01]/title",
                    MAPPER.readTree("{\"clues\": [\"丙\", \"丁\"], \"target_pos\": \"inst/s1[r01]/title\"}")
            );
            assertThatThrownBy(() -> customService.call(invalidOutSpec, ctx -> {
                backendInvocations.incrementAndGet();
                return new BackendReply.ReplyText("{\"inferred\":\"丙\",\"extra\":true}");
            }))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));

            // (e) 分支 ⑤：自定义后端返回 InvocationFailure -> AI_INVOCATION_FAILED，不写缓存，写 FAILED 日志
            assertThatThrownBy(() -> customService.call(invalidOutSpec, ctx -> {
                backendInvocations.incrementAndGet();
                return new BackendReply.InvocationFailure("自定义后端网关503");
            }))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_INVOCATION_FAILED));

            // (f) 分支 ④：自定义后端返回 NoMatch -> FAKE_AI_NO_MATCH，不写缓存，写 FAILED 日志
            assertThatThrownBy(() -> customService.call(invalidOutSpec, ctx -> {
                backendInvocations.incrementAndGet();
                return BackendReply.NoMatch.INSTANCE;
            }))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FAKE_AI_NO_MATCH));

            assertThat(backendInvocations.get()).isEqualTo(4);
            ObjectNode finalExported = AiStateExporter.read(ds);
            assertThat(finalExported.path("ai_cache")).hasSize(1);
            JsonNode logs = finalExported.path("ai_call_logs");
            assertThat(logs).hasSize(5);
            assertThat(logs.get(0).path("status").asText()).isEqualTo("SUCCESS");
            assertThat(logs.get(0).path("cache_hit").asBoolean()).isFalse();
            assertThat(logs.get(1).path("status").asText()).isEqualTo("SUCCESS");
            assertThat(logs.get(1).path("cache_hit").asBoolean()).isTrue();
            assertThat(logs.get(2).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(2).path("reply").asText()).isEqualTo("{\"inferred\":\"丙\",\"extra\":true}");
            assertThat(logs.get(2).path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");
            assertThat(logs.get(3).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(3).has("reply")).isFalse();
            assertThat(logs.get(3).path("error_message").asText()).isEqualTo("自定义后端网关503");
            assertThat(logs.get(4).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(4).has("reply")).isFalse();
            assertThat(logs.get(4).path("error_message").asText()).isEqualTo("FAKE_AI_NO_MATCH");
        }
    }

    // =========================================================================
    // 4. AiStateSeeder 正向共享通道核对与 36 组单点违规反例矩阵
    // =========================================================================

    @Test
    void aiStateSeederSharesSingleProviderConfigRowAndRejectsAll36SinglePointInvalidStatesWithAtomicRollback()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 4.1 正向核验：(a) "state": {} 空状态对象合法，空 body 报 FORMAT_KEY_MISSING（不报 FORMAT_STRUCTURE_INVALID）
        try (H2SandboxDatabase emptyStateSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode emptySeeded = AiStateSeeder.seed(
                    emptyStateSandbox.dataSource(),
                    MAPPER.createObjectNode(),
                    true,
                    AiCapabilities.CALL
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(emptySeeded))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(AiStateExporter.emptyState()));
        }
        assertThat(registry.newCallContext().call(AiCapabilities.CALL, MAPPER.readTree("{\"state\": {}}")))
                .isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_KEY_MISSING\"}"));
        assertThat(registry.newCallContext().call(AiCapabilities.CALL_SEQUENCE, MAPPER.readTree("{\"state\": {}}")))
                .isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_KEY_MISSING\"}"));
        assertThat(registry.newCallContext().call(AiCapabilities.CALL, MAPPER.readTree("{}")))
                .isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_STRUCTURE_INVALID\"}"));
        assertThat(registry.newCallContext().call(AiCapabilities.CALL_SEQUENCE, MAPPER.readTree("{}")))
                .isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_STRUCTURE_INVALID\"}"));

        // (b) !stateKeyPresent 脏数据源检测抛 IllegalStateException
        try (H2SandboxDatabase dirtySandbox = H2SandboxDatabase.open(true)) {
            try (Connection conn = dirtySandbox.dataSource().getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO ai_call_log (prompt, status) VALUES ('脏残留', 'SUCCESS')");
            }
            assertThatThrownBy(() -> AiStateSeeder.seed(
                    dirtySandbox.dataSource(), null, false, AiCapabilities.CALL
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未清理残留数据");
        }

        // (c) 正向验证基线复杂 state 合法可落库，且同 provider_key ("prov-shared") 的两模型实例在 ai_provider_config 中只生成 1 行记录
        String validBaseJson = buildValidComplexBaseStateJson();
        try (H2SandboxDatabase baseCheckSandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = baseCheckSandbox.dataSource();
            ObjectNode seeded = AiStateSeeder.seed(ds, MAPPER.readTree(validBaseJson), true, AiCapabilities.CALL);
            assertThat(seeded.path("model_instances")).hasSize(3);
            assertThat(seeded.path("ai_cache")).hasSize(1);
            assertThat(seeded.path("ai_call_logs")).hasSize(3);

            try (Connection conn = ds.getConnection()) {
                // inst-solo 独占 "prov-solo" 1 行，inst-shared-1 与 inst-shared-2 共享 "prov-shared" 1 行 -> 总计精确 2 行
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_model_instance")).isEqualTo(3L);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_provider_config")).isEqualTo(2L);
                assertThat(queryLong(
                        conn,
                        "SELECT COUNT(*) FROM ai_provider_config WHERE config_key = 'prov-shared' AND name = 'prov-shared'"
                )).isEqualTo(1L);
                assertThat(queryLong(
                        conn,
                        """
                        SELECT COUNT(*)
                        FROM ai_model_instance m
                        JOIN ai_provider_config p ON p.id = m.provider_config_id
                        WHERE p.config_key = 'prov-shared'
                        """
                )).isEqualTo(2L);
            }
        }

        // 另单独验证仅含两个同 provider_key 实例时，整张 ai_provider_config 表精确只有 1 行
        try (H2SandboxDatabase sharedOnlySandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sharedOnlySandbox.dataSource();
            AiStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "model_instances": [
                                {
                                  "instance_key": "m1",
                                  "provider_key": "prov-one",
                                  "provider_type": "anthropic",
                                  "provider_enabled": true,
                                  "model_id": "claude-3-7-sonnet"
                                },
                                {
                                  "instance_key": "m2",
                                  "provider_key": "prov-one",
                                  "provider_type": "anthropic",
                                  "provider_enabled": true,
                                  "model_id": "claude-3-5-haiku"
                                }
                              ]
                            }
                            """),
                    true,
                    AiCapabilities.CALL
            );
            try (Connection conn = ds.getConnection()) {
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_provider_config")).isEqualTo(1L);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_model_instance")).isEqualTo(2L);
            }
        }

        // 4.2 构造 36 组严格单点违规反例矩阵（每组仅相对合法基线改动一处）
        List<InvalidStateCase> cases = new ArrayList<>();

        // ---- 顶层 state (6 组) ----
        cases.add(new InvalidStateCase("01-state-null", "null"));
        cases.add(new InvalidStateCase("02-state-array", "[]"));
        cases.add(mutatedState("03-state-corrupted-finalized", validBaseJson,
                s -> s.putArray("corrupted_finalized")));
        cases.add(mutatedState("04-state-forbidden-instances", validBaseJson,
                s -> s.putArray("instances")));
        cases.add(mutatedState("05-state-forbidden-material-docs", validBaseJson,
                s -> s.putArray("material_docs")));
        cases.add(mutatedState("06-state-forbidden-problems", validBaseJson,
                s -> s.putArray("problems")));

        // ---- model_instances (13 组) ----
        cases.add(mutatedState("07-mi-not-array", validBaseJson,
                s -> s.putObject("model_instances")));
        cases.add(mutatedState("08-mi-element-null", validBaseJson,
                s -> ((ArrayNode) s.get("model_instances")).addNull()));
        cases.add(mutatedState("09-mi-attr-null", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).putNull("name")));
        cases.add(mutatedState("10-mi-unknown-key", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).put("extra_key", 1)));
        cases.add(mutatedState("11-mi-missing-model-id", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).remove("model_id")));
        cases.add(mutatedState("12-mi-reserved-fake-default", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).put("instance_key", "fake-default")));
        cases.add(mutatedState("13-mi-duplicate-instance-key", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(2)).put("instance_key", "inst-shared-1")));
        cases.add(mutatedState("14-mi-provider-type-gemini-cli", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).put("provider_type", "gemini-cli")));
        cases.add(mutatedState("15-mi-provider-type-custom", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).put("provider_type", "custom")));
        cases.add(mutatedState("16-mi-shared-provider-type-conflict", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(2)).put("provider_type", "openai")));
        cases.add(mutatedState("17-mi-shared-provider-enabled-conflict", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(2)).put("provider_enabled", false)));
        cases.add(mutatedState("18-mi-model-id-blank", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).put("model_id", "   ")));
        cases.add(mutatedState("19-mi-model-id-over-128", validBaseJson,
                s -> ((ObjectNode) s.path("model_instances").get(0)).put("model_id", "m".repeat(129))));

        // ---- ai_cache (6 组) ----
        cases.add(mutatedState("20-cache-unimplemented-call-kind", validBaseJson,
                s -> ((ObjectNode) s.path("ai_cache").get(0)).put("call_kind", "动态定义")));
        cases.add(mutatedState("21-cache-invalid-extract-input", validBaseJson,
                s -> ((ObjectNode) s.path("ai_cache").get(0).path("input")).putArray("materials")));
        cases.add(mutatedState("22-cache-output-unknown-key", validBaseJson,
                s -> ((ObjectNode) s.path("ai_cache").get(0).path("output")).put("confidence", 0.99)));
        cases.add(mutatedState("23-cache-output-invalid-not-found-result", validBaseJson, s -> {
            ObjectNode badOut = NF.objectNode();
            badOut.put("found", false);
            badOut.put("result", "未找到");
            ((ObjectNode) s.path("ai_cache").get(0)).set("output", badOut);
        }));
        cases.add(mutatedState("24-cache-explicit-fingerprint-mismatch", validBaseJson,
                s -> ((ObjectNode) s.path("ai_cache").get(0)).put("fingerprint", "f".repeat(64))));
        cases.add(mutatedState("25-cache-duplicate-after-stripping-instance-id", validBaseJson, s -> {
            ObjectNode dup = s.path("ai_cache").get(0).deepCopy();
            ((ObjectNode) dup.path("input").path("params").get(0)).put("value", "inst/s1[r99]/title");
            ((ArrayNode) s.get("ai_cache")).add(dup);
        }));

        // ---- ai_call_logs (11 组) ----
        cases.add(mutatedState("26-log-invalid-status", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(0)).put("status", "RUNNING")));
        cases.add(mutatedState("27-log-empty-prompt", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(0)).put("prompt", "")));
        cases.add(mutatedState("28-log-direct-cache-hit-true", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(0)).put("cache_hit", true)));
        cases.add(mutatedState("29-log-fw-missing-fingerprint", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(1)).remove("fingerprint")));
        cases.add(mutatedState("30-log-fw-fingerprint-uppercase", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(1)).put("fingerprint", "A" + "a".repeat(63))));
        cases.add(mutatedState("31-log-fw-fingerprint-non-64-len", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(1)).put("fingerprint", "a".repeat(63))));
        cases.add(mutatedState("32-log-fw-call-kind-not-in-17", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(1)).put("call_kind", "自由问答")));
        cases.add(mutatedState("33-log-fw-execution-not-found", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(1)).put("execution_id", "r99")));
        cases.add(mutatedState("34-log-fw-instance-pos-without-execution-id", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(2)).remove("execution_id")));
        cases.add(mutatedState("35-log-fw-instance-pos-stage-mismatch", validBaseJson,
                s -> ((ObjectNode) s.path("ai_call_logs").get(2)).put("instance_position", "inst/s2[r01]/title")));
        cases.add(mutatedState("36-design-name-over-128-triggers-full-tx-rollback", validBaseJson,
                s -> s.putArray("designs").addObject().put("name", "设".repeat(129))));

        assertThat(cases).hasSize(36);

        String emptyCanonicalText = CanonicalJsonPrinter.printJsonNode(AiStateExporter.emptyState());
        for (InvalidStateCase item : cases) {
            JsonNode badState = MAPPER.readTree(item.stateJson());

            // (1) 直调 AiStateSeeder.seed 抛 StateRejectedException，且单事务回滚后库表零残留、内置类型完好保留
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, badState, true, AiCapabilities.CALL))
                        .as("反例 [" + item.label() + "] 直调 AiStateSeeder.seed 必须抛 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);

                ObjectNode afterRollback = AiStateExporter.read(ds);
                assertThat(afterRollback)
                        .as("反例 [" + item.label() + "] 回滚后状态必须等于 emptyState()")
                        .isEqualTo(AiStateExporter.emptyState());
                assertThat(CanonicalJsonPrinter.printJsonNode(afterRollback))
                        .isEqualTo(emptyCanonicalText);

                try (Connection conn = ds.getConnection()) {
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM ai_provider_config"))
                            .as("反例 [" + item.label() + "] 回滚后 ai_provider_config 不得残留孤行")
                            .isZero();
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM type_version WHERE status = 'BUILTIN'"))
                            .as("反例 [" + item.label() + "] 回滚后预置 builtin.json 14 个内置类型必须完好保留")
                            .isEqualTo(14L);
                }
            }

            // (2) 经 AiCapabilities (ai.call 与 ai.call_sequence) 调用均统一转抛 CapabilityInputException
            ObjectNode callReq = NF.objectNode();
            callReq.set("state", badState.deepCopy());
            callReq.put("call_kind", "抽取");
            callReq.set("input", MAPPER.readTree(SAMPLE_EXTRACT_INPUT_JSON));
            callReq.set("fake_ai", MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}"));

            assertThatThrownBy(() -> registry.newCallContext().call(AiCapabilities.CALL, callReq))
                    .as("反例 [" + item.label() + "] 经 ai.call 必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class)
                    .hasCauseInstanceOf(StateRejectedException.class);

            ObjectNode seqReq = NF.objectNode();
            seqReq.set("state", badState.deepCopy());
            seqReq.set("fake_ai", MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}"));
            ArrayNode callsArr = seqReq.putArray("calls");
            ObjectNode oneCall = NF.objectNode();
            oneCall.put("call_kind", "抽取");
            oneCall.set("input", MAPPER.readTree(SAMPLE_EXTRACT_INPUT_JSON));
            callsArr.add(oneCall);

            assertThatThrownBy(() -> registry.newCallContext().call(AiCapabilities.CALL_SEQUENCE, seqReq))
                    .as("反例 [" + item.label() + "] 经 ai.call_sequence 必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class)
                    .hasCauseInstanceOf(StateRejectedException.class);
        }
    }

    // =========================================================================
    // 5. AiStateExpectation 16 组单点篡改反例矩阵
    // =========================================================================

    @Test
    void aiStateExpectationDetectsAll16SinglePointPostStateAndKeyOrderTamperings() throws Exception {
        // 先经真实能力运行捕获 4 组 100% 合法的 (input, response, before, after) 基线快照
        CapturedRun missOkRun = captureCapabilityRun(AiCapabilities.CALL, """
                {
                  "state": %s,
                  "call_kind": "抽取",
                  "model_instance": "inst-solo",
                  "execution_id": "r01",
                  "instance_position": "inst/s1[r01]/title",
                  "input": {
                    "materials": ["全新未缓存文本：预算100万"],
                    "field": {
                      "name": "预算",
                      "description": "预算金额",
                      "type": { "base": "def/core/text" }
                    },
                    "params": [],
                    "prior_fields": []
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "reply_json": { "found": true, "value": "100万", "quote": "预算100万" }
                      }
                    ]
                  }
                }
                """.formatted(buildValidComplexBaseStateJson()));
        assertThat(missOkRun.verifyBaseline()).isEmpty();
        assertThat(missOkRun.response().path("ok").path("cache_hit").asBoolean()).isFalse();

        CapturedRun hitOkRun = captureCapabilityRun(AiCapabilities.CALL, """
                {
                  "state": %s,
                  "call_kind": "抽取",
                  "input": %s,
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """.formatted(buildValidComplexBaseStateJson(), SAMPLE_EXTRACT_INPUT_JSON));
        assertThat(hitOkRun.verifyBaseline()).isEmpty();
        assertThat(hitOkRun.response().path("ok").path("cache_hit").asBoolean()).isTrue();

        CapturedRun precheckErrRun = captureCapabilityRun(AiCapabilities.CALL, """
                {
                  "state": %s,
                  "call_kind": "抽取",
                  "model_instance": "non-existent-model",
                  "input": %s,
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """.formatted(buildValidComplexBaseStateJson(), SAMPLE_EXTRACT_INPUT_JSON));
        assertThat(precheckErrRun.verifyBaseline()).isEmpty();
        assertThat(precheckErrRun.response()).isEqualTo(MAPPER.readTree("{\"error\":\"MODEL_INSTANCE_NOT_FOUND\"}"));

        CapturedRun outputInvalidRun = captureCapabilityRun(AiCapabilities.CALL, """
                {
                  "state": %s,
                  "call_kind": "抽取",
                  "input": {
                    "materials": ["输出格式不合格测试文本"],
                    "field": {
                      "name": "摘要",
                      "description": "摘要说明",
                      "type": { "base": "def/core/text" }
                    },
                    "params": [],
                    "prior_fields": []
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "抽取",
                        "reply_raw": "```json\\n{\\"found\\":true}\\n```"
                      }
                    ]
                  }
                }
                """.formatted(buildValidComplexBaseStateJson()));
        assertThat(outputInvalidRun.verifyBaseline()).isEmpty();
        assertThat(outputInvalidRun.response()).isEqualTo(MAPPER.readTree("{\"error\":\"AI_OUTPUT_INVALID\"}"));

        List<TamperCheck> tamperChecks = new ArrayList<>();

        // 1-4. 四大守恒切片单点篡改
        tamperChecks.add(new TamperCheck("01-tamper-library", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ((ArrayNode) after.path("library").path("designs"))
                    .addObject().put("name", "幽灵设计").put("status", "进行中");
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("02-tamper-allocated-ids", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ((ArrayNode) after.get("allocated_ids")).add("r99");
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("03-tamper-executions", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ((ObjectNode) after.path("executions").get(0)).put("status", "已结束");
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("04-tamper-model-instances", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ((ObjectNode) after.path("model_instances").get(0)).put("enabled", false);
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));

        // 5-6. 前置报错后残留日志或缓存
        tamperChecks.add(new TamperCheck("05-precheck-error-residual-log", () -> {
            ObjectNode after = precheckErrRun.after().deepCopy();
            ((ArrayNode) after.get("ai_call_logs")).add(AiStateExporter.buildExportedLogJson(
                    "fake-default", "fake-ai", "fake-script", "抽取", "v1", "b".repeat(64),
                    false, null, null, "FAILED", "p", null, "ERR"
            ));
            return AiStateExpectation.verify(AiCapabilities.CALL, precheckErrRun.input(), precheckErrRun.response(), precheckErrRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("06-precheck-error-residual-cache", () -> {
            ObjectNode after = precheckErrRun.after().deepCopy();
            ((ArrayNode) after.get("ai_cache")).add(missOkRun.after().path("ai_cache").get(1).deepCopy());
            return AiStateExpectation.verify(AiCapabilities.CALL, precheckErrRun.input(), precheckErrRun.response(), precheckErrRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));

        // 7-8. 未命中成功漏写缓存或漏写调用日志
        tamperChecks.add(new TamperCheck("07-miss-success-missing-new-cache", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ArrayNode caches = (ArrayNode) after.get("ai_cache");
            caches.remove(caches.size() - 1);
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("08-miss-success-missing-new-log", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ArrayNode logs = (ArrayNode) after.get("ai_call_logs");
            logs.remove(logs.size() - 1);
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));

        // 9-10. 命中缓存却篡改日志 cache_hit 或返回对象 cache_hit
        tamperChecks.add(new TamperCheck("09-hit-success-log-cache-hit-tampered-false", () -> {
            ObjectNode after = hitOkRun.after().deepCopy();
            ArrayNode logs = (ArrayNode) after.get("ai_call_logs");
            ((ObjectNode) logs.get(logs.size() - 1)).put("cache_hit", false);
            return AiStateExpectation.verify(AiCapabilities.CALL, hitOkRun.input(), hitOkRun.response(), hitOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("10-hit-success-response-cache-hit-tampered-false", () -> {
            ObjectNode resp = hitOkRun.response().deepCopy();
            ((ObjectNode) resp.get("ok")).put("cache_hit", false);
            return AiStateExpectation.verify(AiCapabilities.CALL, hitOkRun.input(), resp, hitOkRun.before(), hitOkRun.after())
                    .map(AiStateExpectation.Mismatch::summary);
        }));

        // 11-12. AI_OUTPUT_INVALID 漏记原始 reply 或误写入 ai_cache
        tamperChecks.add(new TamperCheck("11-output-invalid-missing-raw-reply-in-log", () -> {
            ObjectNode after = outputInvalidRun.after().deepCopy();
            ArrayNode logs = (ArrayNode) after.get("ai_call_logs");
            ((ObjectNode) logs.get(logs.size() - 1)).remove("reply");
            return AiStateExpectation.verify(AiCapabilities.CALL, outputInvalidRun.input(), outputInvalidRun.response(), outputInvalidRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("12-output-invalid-polluted-ai-cache", () -> {
            ObjectNode after = outputInvalidRun.after().deepCopy();
            ((ArrayNode) after.get("ai_cache")).add(missOkRun.after().path("ai_cache").get(1).deepCopy());
            return AiStateExpectation.verify(AiCapabilities.CALL, outputInvalidRun.input(), outputInvalidRun.response(), outputInvalidRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));

        // 13-15. 值严格相等但 JSON 对象字段键序被打乱（ok 顶层、ok.output、after.ai_cache[*].output）
        tamperChecks.add(new TamperCheck("13-ok-top-fields-key-order-scrambled", () -> {
            JsonNode origOk = missOkRun.response().get("ok");
            ObjectNode scrambledOk = NF.objectNode();
            scrambledOk.set("output", origOk.get("output").deepCopy());
            scrambledOk.put("call_kind", origOk.get("call_kind").asText());
            scrambledOk.put("model_instance", origOk.get("model_instance").asText());
            scrambledOk.put("prompt_version", origOk.get("prompt_version").asText());
            scrambledOk.put("fingerprint", origOk.get("fingerprint").asText());
            scrambledOk.put("cache_hit", origOk.get("cache_hit").asBoolean());
            ObjectNode scrambledResp = NF.objectNode();
            scrambledResp.set("ok", scrambledOk);
            assertThat(JsonResultComparator.equalsStrict(missOkRun.response(), scrambledResp)).isTrue();
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), scrambledResp, missOkRun.before(), missOkRun.after())
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("14-ok-nested-output-key-order-scrambled", () -> {
            ObjectNode scrambledResp = missOkRun.response().deepCopy();
            JsonNode origOut = scrambledResp.path("ok").path("output");
            ObjectNode badOrderOut = NF.objectNode();
            badOrderOut.put("quote", origOut.get("quote").asText());
            badOrderOut.put("value", origOut.get("value").asText());
            badOrderOut.put("found", origOut.get("found").asBoolean());
            ((ObjectNode) scrambledResp.get("ok")).set("output", badOrderOut);
            assertThat(JsonResultComparator.equalsStrict(missOkRun.response(), scrambledResp)).isTrue();
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), scrambledResp, missOkRun.before(), missOkRun.after())
                    .map(AiStateExpectation.Mismatch::summary);
        }));
        tamperChecks.add(new TamperCheck("15-after-cache-output-key-order-scrambled", () -> {
            ObjectNode after = missOkRun.after().deepCopy();
            ArrayNode caches = (ArrayNode) after.get("ai_cache");
            ObjectNode lastCache = (ObjectNode) caches.get(caches.size() - 1);
            JsonNode origOut = lastCache.get("output");
            ObjectNode badOrderOut = NF.objectNode();
            badOrderOut.put("value", origOut.get("value").asText());
            badOrderOut.put("quote", origOut.get("quote").asText());
            badOrderOut.put("found", origOut.get("found").asBoolean());
            lastCache.set("output", badOrderOut);
            assertThat(JsonResultComparator.equalsStrict(missOkRun.after(), after)).isTrue();
            return AiStateExpectation.verify(AiCapabilities.CALL, missOkRun.input(), missOkRun.response(), missOkRun.before(), after)
                    .map(AiStateExpectation.Mismatch::summary);
        }));

        // 16. 缺少 ai.state 附件时 PostStateVerifier.verify 精准拦截
        tamperChecks.add(new TamperCheck("16-missing-state-attachment", () ->
                AiStateExpectation.forCapability(AiCapabilities.CALL)
                        .verify(missOkRun.input(), missOkRun.response(), Map.of())
                        .map(PostStateVerifier.PostStateMismatch::summary)
        ));

        assertThat(tamperChecks).hasSize(16);
        for (TamperCheck check : tamperChecks) {
            Optional<String> mismatch = check.verifier().call();
            assertThat(mismatch)
                    .as("篡改反例 [" + check.label() + "] 必须被 AiStateExpectation 精准拦截")
                    .isPresent();
            assertThat(mismatch.orElseThrow())
                    .as("篡改反例 [" + check.label() + "] 错误说明不得为空")
                    .isNotBlank();
        }
    }

    // =========================================================================
    // 6. 多线程并发写验证（抽取静态共享方法供 H2 与 MySQL 共用）
    // =========================================================================

    @Test
    void concurrentSameFingerprintAndMixedOutcomeCallsMaintainUniqueCacheAndExactAppendOnlyLogsOnH2()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            String summary = verifyConcurrentAiCacheAndLogs(sandbox.dataSource(), "H2");
            assertThat(summary).contains("并发缓存竞争与混合成功失败留痕核对全部通过");
        }
    }

    /**
     * 双端（H2 与 MySQL InnoDB {@code REPEATABLE READ}）共享并发写验证：
     * <ol>
     *   <li>8 线程通过 {@link CyclicBarrier} 同时对同一 {@link DataSource} 发起相同指纹的首次 {@code ai.call}（共 4 轮：
     *       前 2 轮完全相同输入，后 2 轮带不同实例标识但去标识后同指纹），断言 8 线程全部返回 {@code ok}、零异常，
     *       最终 {@code ai_cache} 精确 1 行且 {@code ai_call_log} 精确 8 行 {@code SUCCESS}；</li>
     *   <li>预置历史直调与框架日志及 1 条历史缓存后，12 线程并发执行多指纹成功调用与 {@code AI_OUTPUT_INVALID}、
     *       {@code AI_INVOCATION_FAILED}、{@code FAKE_AI_NO_MATCH} 三类调用期失败，断言 {@code ai_call_log} 只增不删
     *       总行数精确为 {@code 2 + 12 = 14}、前序历史日志一字不改，且 {@code ai_cache} 仅含合格条目（精确 {@code 1 + 2 = 3} 行）。</li>
     * </ol>
     */
    public static String verifyConcurrentAiCacheAndLogs(DataSource dataSource, String engineLabel) throws Exception {
        // ---- 场景 ①：8 线程 CyclicBarrier 同指纹首次并发竞争（4 轮） ----
        final int sameFpThreads = 8;
        final int rounds = 4;
        for (int round = 1; round <= rounds; round++) {
            resetCleanAiTablesWithBuiltins(dataSource);
            AiStateSeeder.seed(
                    dataSource,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                              ],
                              "model_instances": [
                                {
                                  "instance_key": "conc-model",
                                  "provider_key": "prov-conc",
                                  "provider_type": "openai",
                                  "model_id": "gpt-4o"
                                }
                              ]
                            }
                            """.formatted(DEMO_ENTRY_V1)),
                    true,
                    AiCapabilities.CALL
            );

            final boolean varyInstanceIds = (round > 2);
            CyclicBarrier barrier = new CyclicBarrier(sameFpThreads);
            ExecutorService pool = Executors.newFixedThreadPool(sameFpThreads);
            try {
                List<Future<AiCallResult>> futures = new ArrayList<>(sameFpThreads);
                for (int t = 0; t < sameFpThreads; t++) {
                    final int tid = t;
                    futures.add(pool.submit(() -> {
                        String paramPos = varyInstanceIds
                                ? ("inst/s1[r" + (tid + 10) + "]/title")
                                : "inst/s1[r01]/title";
                        ObjectNode reqBody = (ObjectNode) MAPPER.readTree("""
                                {
                                  "call_kind": "抽取",
                                  "model_instance": "conc-model",
                                  "execution_id": "r01",
                                  "instance_position": "inst/s1[r01]/title",
                                  "input": {
                                    "materials": ["并发测试：目标达成率98.5%%"],
                                    "field": {
                                      "name": "达成率",
                                      "description": "目标达成百分比数值",
                                      "type": { "base": "def/core/number" }
                                    },
                                    "params": [
                                      { "name": "上下文位置", "value": "%s" }
                                    ],
                                    "prior_fields": []
                                  },
                                  "fake_ai": {
                                    "format": "baton-fake-ai/1",
                                    "steps": [
                                      {
                                        "call_kind": "抽取",
                                        "reply_json": { "found": true, "value": "98.5", "quote": "98.5%%" }
                                      }
                                    ]
                                  }
                                }
                                """.formatted(paramPos));

                        AiRuntimeService svc = new AiRuntimeService(dataSource);
                        barrier.await(15, TimeUnit.SECONDS);
                        return svc.callFromJson(reqBody, false);
                    }));
                }

                Set<String> fingerprints = new HashSet<>();
                for (int t = 0; t < sameFpThreads; t++) {
                    AiCallResult res = futures.get(t).get(30, TimeUnit.SECONDS);
                    assertThat(res.callKind()).isEqualTo("抽取");
                    assertThat(res.modelInstance()).isEqualTo("conc-model");
                    assertThat(res.output())
                            .isEqualTo(MAPPER.readTree("{\"found\":true,\"value\":\"98.5\",\"quote\":\"98.5%\"}"));
                    fingerprints.add(res.fingerprint());
                }
                assertThat(fingerprints)
                        .as(engineLabel + " round " + round + ": 8 个并发线程计算的去标识指纹必须完全一致")
                        .hasSize(1);
                String theFp = fingerprints.iterator().next();

                ObjectNode afterRound = AiStateExporter.read(dataSource);
                JsonNode caches = afterRound.path("ai_cache");
                JsonNode logs = afterRound.path("ai_call_logs");
                assertThat(caches)
                        .as(engineLabel + " round " + round + ": ai_cache 必须精确只有 1 行")
                        .hasSize(1);
                assertThat(caches.get(0).path("fingerprint").asText()).isEqualTo(theFp);

                assertThat(logs)
                        .as(engineLabel + " round " + round + ": ai_call_log 必须精确写入 8 行 SUCCESS")
                        .hasSize(sameFpThreads);
                for (int i = 0; i < sameFpThreads; i++) {
                    JsonNode lg = logs.get(i);
                    assertThat(lg.path("status").asText()).isEqualTo("SUCCESS");
                    assertThat(lg.path("fingerprint").asText()).isEqualTo(theFp);
                    assertThat(lg.path("reply").asText())
                            .isEqualTo("{\"found\":true,\"value\":\"98.5\",\"quote\":\"98.5%\"}");
                    assertThat(lg.has("error_message")).isFalse();
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }

        // ---- 场景 ②：12 线程多指纹混合成功与三类调用期失败并发只增不删留痕核对 ----
        resetCleanAiTablesWithBuiltins(dataSource);
        ObjectNode preSeeded = AiStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                          ],
                          "ai_cache": [
                            {
                              "call_kind": "抽取",
                              "input": {
                                "materials": ["历史已缓存原文"],
                                "field": { "name": "旧字段", "description": "旧描述", "type": { "base": "def/core/text" } },
                                "params": [],
                                "prior_fields": []
                              },
                              "output": { "found": false, "result": "没有" }
                            }
                          ],
                          "ai_call_logs": [
                            {
                              "instance_key": "legacy-direct",
                              "provider_type": "agy-cli",
                              "model_id": "gemini-4-carbon-high",
                              "status": "SUCCESS",
                              "prompt": "历史直调提示词",
                              "reply": "历史直调回复"
                            },
                            {
                              "instance_key": "fake-default",
                              "provider_type": "fake-ai",
                              "model_id": "fake-script",
                              "call_kind": "抽取",
                              "prompt_version": "v1",
                              "fingerprint": "%s",
                              "cache_hit": false,
                              "execution_id": "r01",
                              "instance_position": "inst/s1[r01]/title",
                              "status": "SUCCESS",
                              "prompt": "[baton-prompt/v1] 抽取\\n{}",
                              "reply": "{\\"found\\":false,\\"result\\":\\"没有\\"}"
                            }
                          ]
                        }
                        """.formatted(DEMO_ENTRY_V1, "c".repeat(64))),
                true,
                AiCapabilities.CALL
        );
        JsonNode histLog0 = preSeeded.path("ai_call_logs").get(0).deepCopy();
        JsonNode histLog1 = preSeeded.path("ai_call_logs").get(1).deepCopy();

        final int mixedThreads = 12;
        CyclicBarrier mixedBarrier = new CyclicBarrier(mixedThreads);
        ExecutorService mixedPool = Executors.newFixedThreadPool(mixedThreads);
        try {
            List<Future<String>> outcomes = new ArrayList<>(mixedThreads);
            for (int t = 0; t < mixedThreads; t++) {
                final int tid = t;
                outcomes.add(mixedPool.submit(() -> {
                    AiRuntimeService svc = new AiRuntimeService(dataSource);
                    ObjectNode body = buildMixedScenarioCallBody(tid);
                    mixedBarrier.await(15, TimeUnit.SECONDS);
                    try {
                        AiCallResult ok = svc.callFromJson(body, false);
                        return "OK:" + ok.output().path("value").asText("NONE");
                    } catch (AiException ex) {
                        return "ERR:" + ex.code().name();
                    }
                }));
            }

            List<String> actualOutcomes = new ArrayList<>(mixedThreads);
            for (Future<String> f : outcomes) {
                actualOutcomes.add(f.get(30, TimeUnit.SECONDS));
            }
            assertThat(actualOutcomes.stream().filter(s -> s.startsWith("OK:"))).hasSize(4);
            assertThat(actualOutcomes.stream().filter("ERR:AI_OUTPUT_INVALID"::equals)).hasSize(3);
            assertThat(actualOutcomes.stream().filter("ERR:AI_INVOCATION_FAILED"::equals)).hasSize(3);
            assertThat(actualOutcomes.stream().filter("ERR:FAKE_AI_NO_MATCH"::equals)).hasSize(2);

            ObjectNode afterMixed = AiStateExporter.read(dataSource);
            // ai_cache: 1 条预置 + 2 个合格新指纹 (tid 0,1 共享新指纹甲; tid 2,3 共享新指纹乙)，不合格与失败 0 污染
            JsonNode mixedCaches = afterMixed.path("ai_cache");
            assertThat(mixedCaches).hasSize(3);

            // ai_call_logs: 2 条预置原封不动保留在前 + 12 条并发新增日志 = 14 条（只增不删 R7）
            JsonNode mixedLogs = afterMixed.path("ai_call_logs");
            assertThat(mixedLogs).hasSize(14);
            assertThat(CanonicalJsonPrinter.printJsonNode(mixedLogs.get(0)))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(histLog0));
            assertThat(CanonicalJsonPrinter.printJsonNode(mixedLogs.get(1)))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(histLog1));

            int newSuccess = 0;
            int newOutInvalid = 0;
            int newInvFailed = 0;
            int newNoMatch = 0;
            for (int i = 2; i < mixedLogs.size(); i++) {
                JsonNode lg = mixedLogs.get(i);
                if ("SUCCESS".equals(lg.path("status").asText())) {
                    newSuccess++;
                } else {
                    assertThat(lg.path("status").asText()).isEqualTo("FAILED");
                    assertThat(lg.path("cache_hit").asBoolean()).isFalse();
                    String errMsg = lg.path("error_message").asText();
                    if ("AI_OUTPUT_INVALID".equals(errMsg)) {
                        assertThat(lg.path("reply").asText()).isEqualTo("{bad-output-json");
                        newOutInvalid++;
                    } else if ("模拟并发网关超时".equals(errMsg)) {
                        assertThat(lg.has("reply")).isFalse();
                        newInvFailed++;
                    } else if ("FAKE_AI_NO_MATCH".equals(errMsg)) {
                        assertThat(lg.has("reply")).isFalse();
                        newNoMatch++;
                    } else {
                        throw new AssertionError("未预期的失败日志 error_message: " + errMsg);
                    }
                }
            }
            assertThat(newSuccess).isEqualTo(4);
            assertThat(newOutInvalid).isEqualTo(3);
            assertThat(newInvFailed).isEqualTo(3);
            assertThat(newNoMatch).isEqualTo(2);
        } finally {
            shutdownAndAwait(mixedPool);
            resetCleanAiTablesWithBuiltins(dataSource);
        }

        return engineLabel + " 并发缓存竞争与混合成功失败留痕核对全部通过："
                + "8 线程×4 轮同指纹 Savepoint 唯一键回退零异常（ai_cache=1, ai_call_log=8），"
                + "12 线程混合结果只增不删（ai_cache=3, ai_call_log=14）";
    }

    // =========================================================================
    // 7. 纯内核独立编译守卫测试（仅挂载 Jackson 核心三 JAR）
    // =========================================================================

    @Test
    void langKernelWithAiPackageAndAiCapabilitiesCompilesCleanlyWithSystemJavaCompilerAndJacksonJarsOnly(
            @TempDir Path tempDir
    ) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("JDK 21 必须提供 ToolProvider.getSystemJavaCompiler()").isNotNull();

        Path jacksonCoreJar = Path.of(JsonParser.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path jacksonDatabindJar = Path.of(ObjectMapper.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path jacksonAnnotationsJar = Path.of(JsonProperty.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertThat(jacksonCoreJar.getFileName().toString()).startsWith("jackson-core-").endsWith(".jar");
        assertThat(jacksonDatabindJar.getFileName().toString()).startsWith("jackson-databind-").endsWith(".jar");
        assertThat(jacksonAnnotationsJar.getFileName().toString()).startsWith("jackson-annotations-").endsWith(".jar");

        String jacksonOnlyClasspath = String.join(
                File.pathSeparator,
                jacksonCoreJar.toString(),
                jacksonDatabindJar.toString(),
                jacksonAnnotationsJar.toString()
        );

        Path langSrcRoot = resolveLangSourceRoot();
        List<String> javaFiles;
        try (Stream<Path> walk = Files.walk(langSrcRoot)) {
            javaFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .map(Path::toString)
                    .toList();
        }
        assertThat(javaFiles).isNotEmpty();

        Path classesOutDir = Files.createDirectories(tempDir.resolve("classes"));
        Path emptySourcePath = Files.createDirectories(tempDir.resolve("empty-src"));

        List<String> args = new ArrayList<>(javaFiles.size() + 10);
        args.add("-encoding");
        args.add("UTF-8");
        args.add("-proc:none");
        args.add("-sourcepath");
        args.add(emptySourcePath.toString());
        args.add("-classpath");
        args.add(jacksonOnlyClasspath);
        args.add("-d");
        args.add(classesOutDir.toString());
        args.addAll(javaFiles);

        ByteArrayOutputStream errOut = new ByteArrayOutputStream();
        int exitCode = compiler.run(null, null, errOut, args.toArray(String[]::new));
        assertThat(exitCode)
                .as("me.mzj.baton.lang.* 仅挂载 Jackson 三 JAR 独立编译失败:\n"
                        + errOut.toString(StandardCharsets.UTF_8))
                .isEqualTo(0);

        for (String expectedClassRel : List.of(
                "me/mzj/baton/lang/ai/AiRuntimeService.class",
                "me/mzj/baton/lang/ai/AiOutputPostValidator.class",
                "me/mzj/baton/lang/ai/AiCallContractRegistry.class",
                "me/mzj/baton/lang/ai/ExtractCallContract.class",
                "me/mzj/baton/lang/ai/SelectCallContract.class",
                "me/mzj/baton/lang/ai/LocateSourceCallContract.class",
                "me/mzj/baton/lang/ai/ListItemsCallContract.class",
                "me/mzj/baton/lang/ai/InferCallContract.class",
                "me/mzj/baton/lang/ai/GenerateGuideQuestionCallContract.class",
                "me/mzj/baton/lang/ai/DetermineImpactScopeCallContract.class",
                "me/mzj/baton/lang/ai/FieldCheckNlCallContract.class",
                "me/mzj/baton/lang/ai/TypeCheckNlCallContract.class",
                "me/mzj/baton/lang/ai/VerifyInferenceCallContract.class",
                "me/mzj/baton/lang/ai/VerifyLookbackAttributionCallContract.class",
                "me/mzj/baton/lang/ai/VerifyListCompletenessCallContract.class",
                "me/mzj/baton/lang/ai/VerifyReconstructionCallContract.class",
                "me/mzj/baton/lang/ai/FakeAiScriptValidator.class",
                "me/mzj/baton/lang/ai/FakeAiScriptEngine.class",
                "me/mzj/baton/lang/ai/PromptTemplateLoader.class",
                "me/mzj/baton/lang/ai/AiCacheFingerprints.class",
                "me/mzj/baton/lang/ai/AiModelRoutingConfig.class",
                "me/mzj/baton/lang/ai/state/AiStateSeeder.class",
                "me/mzj/baton/lang/ai/state/AiStateExporter.class",
                "me/mzj/baton/lang/ai/state/AiStateExpectation.class",
                "me/mzj/baton/lang/cases/AiCapabilities.class",
                "me/mzj/baton/lang/run/InstanceRenderContext.class",
                "me/mzj/baton/lang/run/InstanceSentenceRenderer.class",
                "me/mzj/baton/lang/unit/UnitErrorCode.class",
                "me/mzj/baton/lang/unit/UnitException.class",
                "me/mzj/baton/lang/unit/DeferredCheckEntry.class",
                "me/mzj/baton/lang/unit/ValueFieldResult.class",
                "me/mzj/baton/lang/unit/CompositeFieldResult.class",
                "me/mzj/baton/lang/unit/RefFieldResult.class",
                "me/mzj/baton/lang/unit/ListFieldResult.class",
                "me/mzj/baton/lang/unit/TypeCheckResult.class",
                "me/mzj/baton/lang/unit/RegenerateResult.class",
                "me/mzj/baton/lang/unit/RenderResult.class",
                "me/mzj/baton/lang/unit/UnitValueCodec.class",
                "me/mzj/baton/lang/unit/UnitRuntimeService.class",
                "me/mzj/baton/lang/unit/state/UnitStateSeeder.class",
                "me/mzj/baton/lang/unit/state/UnitStateExporter.class",
                "me/mzj/baton/lang/unit/state/UnitStateExpectation.class",
                "me/mzj/baton/lang/cases/UnitCapabilities.class"
        )) {
            assertThat(Files.exists(classesOutDir.resolve(expectedClassRel)))
                    .as("编译产物必须存在: " + expectedClassRel)
                    .isTrue();
        }
    }

    // =========================================================================
    // 8. 步骤 5.2-1 新增："选择" 与 "字段校验（自然语言）" 契约、第 6 层闭环与单连接调用/引文定位单测
    // =========================================================================

    @Test
    void selectCallContractValidatesInputsCrossChecksSelectedAgainstOptionsAndStripsOnlyPreviousProblemIds()
            throws Exception {
        // 8.1 形态 A（纯字符串数组）与多行含换行/制表符/双引号素材、打乱输入键序规范重排
        ObjectNode canonFormA = SelectCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "options": ["甲", "乙", "丙"],
                  "previous_problem": {
                    "reason": "上次选择内容不合校验",
                    "found_at": "dyn/s1[r01]/ext#grade/字段校验1",
                    "position": "inst/s1[r01]/grade",
                    "kind": "不清楚"
                  },
                  "field": {
                    "description": "评审等级说明",
                    "name": "评审等级"
                  },
                  "materials": ["第一行素材：\\n\\t评审结论为\\"甲级\\"，确认无误🚀"]
                }
                """));
        assertThat(actualFieldNames(canonFormA))
                .containsExactly("materials", "field", "options", "previous_problem");
        assertThat(actualFieldNames(canonFormA.get("field")))
                .containsExactly("name", "description");
        assertThat(actualFieldNames(canonFormA.get("previous_problem")))
                .containsExactly("kind", "position", "found_at", "reason");

        // 8.2 形态 B（引用字段 {key, label} 对象数组，label 允许双引号与句末标点，且去标识指纹原样保留 label）
        ObjectNode canonFormB = SelectCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["负责人定为林晓峰。"],
                  "field": { "name": "负责人", "description": "项目主负责人" },
                  "options": [
                    { "label": "inst/s1[r01]/members[r02]", "key": "1" },
                    { "label": "姓名：\\"林晓峰\\"，角色：架构师。", "key": "2" }
                  ],
                  "previous_problem": {
                    "kind": "来源不成立",
                    "position": "inst/s1[r01]/leader",
                    "found_at": "推断核验",
                    "reason": "推断依据不足"
                  }
                }
                """));
        assertThat(actualFieldNames(canonFormB.path("options").get(0)))
                .containsExactly("key", "label");

        ObjectNode strippedFormB = SelectCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonFormB);
        assertThat(strippedFormB.path("previous_problem").path("position").asText())
                .isEqualTo("inst/s1[*]/leader");
        // options[*].label 严禁剥离实例标识，必须逐字原样保留
        assertThat(strippedFormB.path("options").get(0).path("label").asText())
                .isEqualTo("inst/s1[r01]/members[r02]");
        assertThat(strippedFormB.path("options").get(1).path("label").asText())
                .isEqualTo("姓名：\"林晓峰\"，角色：架构师。");

        ObjectNode strippedFormA = SelectCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonFormA);
        assertThat(strippedFormA.path("previous_problem").path("position").asText())
                .isEqualTo("inst/s1[*]/grade");
        assertThat(strippedFormA.path("previous_problem").path("found_at").asText())
                .isEqualTo("dyn/s1[*]/ext#grade/字段校验1");

        // 8.3 输入反例核对（均抛 FORMAT_VALUE_INVALID）
        for (String badIn : List.of(
                // 缺必填 description
                """
                {"materials":["正文"],"field":{"name":"等级"},"options":["甲","乙"]}
                """,
                // field.description 含英文双引号
                """
                {"materials":["正文"],"field":{"name":"等级","description":"含\\"双引号\\"说明"},"options":["甲"]}
                """,
                // field.name 含英文双引号
                """
                {"materials":["正文"],"field":{"name":"含\\"引号\\"","description":"说明"},"options":["甲"]}
                """,
                // materials 纯空白
                """
                {"materials":["   \\n\\t  "],"field":{"name":"等级","description":"说明"},"options":["甲"]}
                """,
                // options 空数组
                """
                {"materials":["正文"],"field":{"name":"等级","description":"说明"},"options":[]}
                """,
                // options 字符串与对象混排
                """
                {"materials":["正文"],"field":{"name":"等级","description":"说明"},"options":["甲",{"key":"2","label":"乙"}]}
                """,
                // options 形态 A 重复元素
                """
                {"materials":["正文"],"field":{"name":"等级","description":"说明"},"options":["甲","甲"]}
                """,
                // options 形态 B 重复 key
                """
                {"materials":["正文"],"field":{"name":"负责人","description":"说明"},"options":[{"key":"1","label":"甲"},{"key":"1","label":"乙"}]}
                """,
                // options 形态 B 缺 label
                """
                {"materials":["正文"],"field":{"name":"负责人","description":"说明"},"options":[{"key":"1"}]}
                """,
                // previous_problem 非法 kind
                """
                {"materials":["正文"],"field":{"name":"等级","description":"说明"},"options":["甲"],
                 "previous_problem":{"kind":"未知问题","position":"inst/s1[r01]/f","found_at":"核验","reason":"原因"}}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badIn);
            assertThatThrownBy(() -> SelectCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法选择输入必须抛 FORMAT_VALUE_INVALID: " + badIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 8.4 跨输入输出校验：found=true (selected 归属核验) 与 found=false
        ObjectNode outA = SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"quote\":\"\\\"甲级\\\"\",\"selected\":\"甲\",\"found\":true}",
                canonFormA
        );
        assertThat(actualFieldNames(outA)).containsExactly("found", "selected", "quote");
        assertThat(outA.path("selected").asText()).isEqualTo("甲");

        ObjectNode outB = SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"2\",\"quote\":\"林晓峰\"}",
                canonFormB
        );
        assertThat(actualFieldNames(outB)).containsExactly("found", "selected", "quote");
        assertThat(outB.path("selected").asText()).isEqualTo("2");

        ObjectNode outNotFound = SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"result\":\"没有\",\"found\":false}",
                canonFormA
        );
        assertThat(actualFieldNames(outNotFound)).containsExactly("found", "result");
        assertThat(outNotFound.path("result").asText()).isEqualTo("没有");

        // selected 越出形态 A 选项、形态 B 误返回 label 而非 key、空 quote、含 NUL 的 quote、result!="没有" 均报 AI_OUTPUT_INVALID
        assertThatThrownBy(() -> SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"丁\",\"quote\":\"甲\"}", canonFormA))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        assertThatThrownBy(() -> SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"姓名：\\\"林晓峰\\\"，角色：架构师。\",\"quote\":\"林晓峰\"}", canonFormB))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        assertThatThrownBy(() -> SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"甲\",\"quote\":\"\"}", canonFormA))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        assertThatThrownBy(() -> SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲\\u0000级\"}", canonFormA))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        assertThatThrownBy(() -> SelectCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":false,\"result\":\"不清楚\"}", canonFormA))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
    }

    @Test
    void fieldCheckNlCallContractValidatesAllThreeScopesBindingsRefFixedThreeKeyOutputAndFourTargetIdStripping()
            throws Exception {
        // 8.5 scope = "本身"（含可选 field.description、current.value、多段与 $参数 bindings、空数组绑定值）
        ObjectNode canonSelf = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "bindings": [
                    { "value": "inst/s1[r01]/leader", "name": "负责人", "ref": "team.leader_1" },
                    { "value": ["inst/s1[r01]/tags[r02]", "核心项"], "name": "标签组", "ref": "$allowed_tags" },
                    { "value": [], "name": "空列表参数", "ref": "$empty_items" }
                  ],
                  "current": { "quote": "口径与\\"预算\\"一致", "value": "inst/s1[r01]/remark" },
                  "check_text": "{team.leader_1} 与 {$allowed_tags} 符合\\"甲类\\"口径",
                  "scope": "本身",
                  "field": { "description": "备注说明", "name": "备注" }
                }
                """));
        assertThat(actualFieldNames(canonSelf))
                .containsExactly("field", "scope", "check_text", "current", "bindings");
        assertThat(actualFieldNames(canonSelf.get("field")))
                .containsExactly("name", "description");
        assertThat(actualFieldNames(canonSelf.get("current")))
                .containsExactly("value", "quote");
        assertThat(actualFieldNames(canonSelf.path("bindings").get(0)))
                .containsExactly("ref", "name", "value");

        // 8.6 scope = "每项"（复合字段进入子实例前可省略 field.description 与 current.value，bindings 可为 []）
        ObjectNode canonEach = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "子任务" },
                  "scope": "每项",
                  "check_text": "子任务描述清晰完整",
                  "current": { "quote": "第一阶段完成接口联调\\n第二阶段压测" },
                  "bindings": []
                }
                """));
        assertThat(actualFieldNames(canonEach.get("field"))).containsExactly("name");
        assertThat(actualFieldNames(canonEach.get("current"))).containsExactly("quote");

        // 8.7 scope = "整体"（支持 items: []，也支持全组统一带 value 的多项）
        ObjectNode canonWholeEmpty = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "成员列表" },
                  "scope": "整体",
                  "check_text": "允许无成员",
                  "current": { "items": [] },
                  "bindings": []
                }
                """));
        assertThat(canonWholeEmpty.path("current").path("items")).isEmpty();

        ObjectNode canonWholeWithValues = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "成员列表" },
                  "scope": "整体",
                  "check_text": "{members} 覆盖全部角色",
                  "current": {
                    "items": [
                      { "quote": "成员甲", "value": "inst/s1[r01]/members[r02]" },
                      { "quote": "成员乙", "value": "普通成员乙" }
                    ]
                  },
                  "bindings": [
                    { "ref": "members", "name": "成员列表", "value": ["inst/s1[r01]/members[r02]", "普通成员乙"] }
                  ]
                }
                """));
        assertThat(actualFieldNames(canonWholeWithValues.path("current").path("items").get(0)))
                .containsExactly("value", "quote");

        // 8.8 去实例标识指纹变换：同时覆盖 current.value、current.items[*].value、bindings[*].ref、bindings[*].value
        ObjectNode strippedSelf = FieldCheckNlCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonSelf);
        assertThat(strippedSelf.path("current").path("value").asText()).isEqualTo("inst/s1[*]/remark");
        assertThat(strippedSelf.path("current").path("quote").asText()).isEqualTo("口径与\"预算\"一致");
        assertThat(strippedSelf.path("bindings").get(0).path("ref").asText()).isEqualTo("team.leader_1");
        assertThat(strippedSelf.path("bindings").get(0).path("value").asText()).isEqualTo("inst/s1[*]/leader");
        assertThat(strippedSelf.path("bindings").get(1).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/tags[*]");
        assertThat(strippedSelf.path("bindings").get(1).path("value").get(1).asText())
                .isEqualTo("核心项");

        ObjectNode strippedWhole = FieldCheckNlCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonWholeWithValues);
        assertThat(strippedWhole.path("current").path("items").get(0).path("value").asText())
                .isEqualTo("inst/s1[*]/members[*]");
        assertThat(strippedWhole.path("current").path("items").get(1).path("value").asText())
                .isEqualTo("普通成员乙");
        assertThat(strippedWhole.path("bindings").get(0).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/members[*]");

        // 显式构造合成对象验证 bindings[*].ref 若含实例位置字符串同样走 stripIdsIfPositionString
        ObjectNode syntheticRefPos = canonEach.deepCopy();
        ((ArrayNode) syntheticRefPos.get("bindings")).addObject()
                .put("ref", "inst/s1[r01]/sub")
                .put("name", "子项")
                .put("value", "值");
        ObjectNode strippedSynthetic = FieldCheckNlCallContract.INSTANCE.stripInstanceIdsForFingerprint(syntheticRefPos);
        assertThat(strippedSynthetic.path("bindings").get(0).path("ref").asText()).isEqualTo("inst/s1[*]/sub");

        // 8.9 输入反例核对（ref 正则、重复 ref、field 双引号、scope 与 current 错配、items 有无 value 混装）
        assertThat(FieldCheckNlCallContract.isValidBindingRef("remark")).isTrue();
        assertThat(FieldCheckNlCallContract.isValidBindingRef("$param_1")).isTrue();
        assertThat(FieldCheckNlCallContract.isValidBindingRef("$ctx.sub_a.item_2")).isTrue();
        for (String badRef : List.of("", "$", "$$a", "1field", "Upper", "a..b", "a.$b", "a.1b", "abc\n")) {
            assertThat(FieldCheckNlCallContract.isValidBindingRef(badRef))
                    .as("非法 ref 必须被拒绝: " + badRef)
                    .isFalse();
        }
        for (String badNlIn : List.of(
                // field.description 含双引号
                """
                {"field":{"name":"备注","description":"含\\"双引号\\""},"scope":"本身","check_text":"要求",
                 "current":{"quote":"引文"},"bindings":[]}
                """,
                // scope="本身" 但 current 传 items
                """
                {"field":{"name":"备注"},"scope":"本身","check_text":"要求",
                 "current":{"items":[]},"bindings":[]}
                """,
                // scope="整体" 但 current 传单值 quote
                """
                {"field":{"name":"列表"},"scope":"整体","check_text":"要求",
                 "current":{"quote":"引文"},"bindings":[]}
                """,
                // scope="整体" 的 items 内有无 value 不统一
                """
                {"field":{"name":"列表"},"scope":"整体","check_text":"要求",
                 "current":{"items":[{"value":"甲","quote":"甲"},{"quote":"乙"}]},"bindings":[]}
                """,
                // bindings[*].ref 非法大写或重复
                """
                {"field":{"name":"备注"},"scope":"本身","check_text":"要求","current":{"quote":"引文"},
                 "bindings":[{"ref":"BadRef","name":"名称","value":"值"}]}
                """,
                """
                {"field":{"name":"备注"},"scope":"本身","check_text":"要求","current":{"quote":"引文"},
                 "bindings":[{"ref":"$p","name":"参数一","value":"甲"},{"ref":"$p","name":"参数二","value":"乙"}]}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badNlIn);
            assertThatThrownBy(() -> FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法自然语言字段校验输入必须抛 FORMAT_VALUE_INVALID: " + badNlIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 8.10 固定三键输出校验：无论 conclusion 为 "是" 还是 "否"，均精确为 ["conclusion", "evidence_quotes", "reason"]，允许空数组 []，reason 禁含双引号
        ObjectNode outYes = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"各项口径完全一致\",\"evidence_quotes\":[],\"conclusion\":\"是\"}",
                canonSelf
        );
        assertThat(actualFieldNames(outYes)).containsExactly("conclusion", "evidence_quotes", "reason");
        assertThat(outYes.path("conclusion").asText()).isEqualTo("是");
        assertThat(outYes.path("evidence_quotes")).isEmpty();

        ObjectNode outNo = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"conclusion\":\"否\",\"evidence_quotes\":[\"口径不符片段\"],\"reason\":\"备注与目标金额不一致\"}",
                canonSelf
        );
        assertThat(actualFieldNames(outNo)).containsExactly("conclusion", "evidence_quotes", "reason");
        assertThat(outNo.path("conclusion").asText()).isEqualTo("否");
        assertThat(outNo.path("evidence_quotes")).hasSize(1);

        for (String badNlOut : List.of(
                // 缺少必填键 evidence_quotes
                "{\"conclusion\":\"是\",\"reason\":\"一致\"}",
                // 缺少必填键 reason
                "{\"conclusion\":\"否\",\"evidence_quotes\":[\"片段\"]}",
                // conclusion 非 "是"/"否"
                "{\"conclusion\":\"不清楚\",\"evidence_quotes\":[],\"reason\":\"原因\"}",
                // evidence_quotes 含空串
                "{\"conclusion\":\"否\",\"evidence_quotes\":[\"\"],\"reason\":\"原因\"}",
                // reason 含英文双引号
                "{\"conclusion\":\"否\",\"evidence_quotes\":[],\"reason\":\"含\\\"英文双引号\\\"的理由\"}",
                // 含多余键
                "{\"conclusion\":\"是\",\"evidence_quotes\":[],\"reason\":\"一致\",\"extra\":1}"
        )) {
            assertThatThrownBy(() -> FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(badNlOut, canonSelf))
                    .as("非法自然语言字段校验输出必须抛 AI_OUTPUT_INVALID: " + badNlOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void selectAndFieldCheckNlContractsExecuteClosedLoopThroughLayer6CapabilitiesAndAiStateExpectation()
            throws Exception {
        CaseRunner runner = CaseRunner.createDefault();

        // 1. ai.call_sequence 串联 "选择"（首次未命中写缓存 -> 跨实例重试剥离 previous_problem 命中缓存）与 "字段校验（自然语言）"（"否" 带引文 + "是" 空引文 -> 跨实例剥离 bindings 命中缓存）
        JsonNode seqInput = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                      { "execution_id": "r02", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "选择",
                        "match": { "field_name": "等级", "is_retry": true },
                        "times": 1,
                        "reply_json": { "found": true, "selected": "甲", "quote": "甲级" }
                      },
                      {
                        "call_kind": "字段校验（自然语言）",
                        "times": 1,
                        "reply_json": { "conclusion": "是", "evidence_quotes": [], "reason": "备注与上下文目标完全一致" }
                      }
                    ]
                  },
                  "calls": [
                    {
                      "call_kind": "选择",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["复核结论：评定为甲级。"],
                        "field": { "name": "等级", "description": "项目评定等级" },
                        "options": ["甲", "乙", "丙"],
                        "previous_problem": {
                          "kind": "不清楚",
                          "position": "inst/s1[r01]/title",
                          "found_at": "类型检查",
                          "reason": "上次结果不合法"
                        }
                      }
                    },
                    {
                      "call_kind": "选择",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "materials": ["复核结论：评定为甲级。"],
                        "field": { "name": "等级", "description": "项目评定等级" },
                        "options": ["甲", "乙", "丙"],
                        "previous_problem": {
                          "kind": "不清楚",
                          "position": "inst/s1[r02]/title",
                          "found_at": "类型检查",
                          "reason": "上次结果不合法"
                        }
                      }
                    },
                    {
                      "call_kind": "字段校验（自然语言）",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "field": { "name": "标题", "description": "文档标题" },
                        "scope": "本身",
                        "check_text": "{title} 与 {$ctx} 口径一致",
                        "current": { "value": "架构评审报告", "quote": "架构评审报告" },
                        "bindings": [
                          { "ref": "title", "name": "标题", "value": "架构评审报告" },
                          { "ref": "$ctx", "name": "上下文", "value": "inst/s1[r01]/ctx" }
                        ]
                      }
                    },
                    {
                      "call_kind": "字段校验（自然语言）",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "field": { "name": "标题", "description": "文档标题" },
                        "scope": "本身",
                        "check_text": "{title} 与 {$ctx} 口径一致",
                        "current": { "value": "架构评审报告", "quote": "架构评审报告" },
                        "bindings": [
                          { "ref": "title", "name": "标题", "value": "架构评审报告" },
                          { "ref": "$ctx", "name": "上下文", "value": "inst/s1[r02]/ctx" }
                        ]
                      }
                    }
                  ]
                }
                """.formatted(DEMO_ENTRY_V1));

        CallContext seqCtx = DefaultCapabilities.registry().newCallContext();
        JsonNode seqActual = seqCtx.call(AiCapabilities.CALL_SEQUENCE, seqInput);
        assertThat(seqActual.has("ok")).isTrue();
        JsonNode seqResults = seqActual.path("ok").path("results");
        assertThat(seqResults).hasSize(4);
        assertThat(seqResults.get(0).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(1).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(1).path("fingerprint").asText())
                .isEqualTo(seqResults.get(0).path("fingerprint").asText());
        assertThat(seqResults.get(2).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(3).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(3).path("fingerprint").asText())
                .isEqualTo(seqResults.get(2).path("fingerprint").asText());
        assertThat(AiStateExpectation.forCapability(AiCapabilities.CALL_SEQUENCE)
                .verify(seqInput, seqActual, seqCtx.attachments()))
                .isEmpty();

        // 2. ai.call 跨输入校验拦截："选择" 返回不在 options 中的 selected -> 报 AI_OUTPUT_INVALID、记 FAILED 日志、零缓存污染，且过 AiStateExpectation
        CaseGroupFile.CaseItem outOfRangeSelectCase = new CaseGroupFile.CaseItem(
                "SYNTH-SELECT-OUT-OF-OPTIONS",
                AiCapabilities.CALL,
                List.of("SYNTH/select_out_of_options"),
                "选择输出 selected 不属于 options 时报 AI_OUTPUT_INVALID",
                MAPPER.readTree("""
                        {
                          "call_kind": "选择",
                          "input": {
                            "materials": ["等级为特级"],
                            "field": { "name": "等级", "description": "等级说明" },
                            "options": ["甲", "乙", "丙"]
                          },
                          "fake_ai": {
                            "format": "baton-fake-ai/1",
                            "steps": [
                              {
                                "call_kind": "选择",
                                "reply_json": { "found": true, "selected": "特级", "quote": "特级" }
                              }
                            ]
                          }
                        }
                        """),
                MAPPER.readTree("{\"error\": \"AI_OUTPUT_INVALID\"}")
        );
        CaseRunner.CaseRunResult outOfRangeRes = runner.runCase(outOfRangeSelectCase);
        assertThat(outOfRangeRes.passed())
                .as("选择越界反例必须通过含 AiStateExpectation 在内的 CaseRunner 校验: " + outOfRangeRes.failureReason())
                .isTrue();

        // 3. AiStateSeeder 跨输入校验：预置 state.ai_cache 中 "选择" 的 selected 越界，或 "字段校验（自然语言）" 的 scope 与 current 错配，均抛 StateRejectedException 并整单回滚
        for (String badCacheState : List.of(
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "选择",
                      "input": {
                        "materials": ["正文"],
                        "field": { "name": "等级", "description": "说明" },
                        "options": [{"key": "1", "label": "甲"}]
                      },
                      "output": { "found": true, "selected": "2", "quote": "正文" }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "字段校验（自然语言）",
                      "input": {
                        "field": { "name": "备注" },
                        "scope": "本身",
                        "check_text": "校验原文",
                        "current": { "items": [] },
                        "bindings": []
                      },
                      "output": { "conclusion": "是", "evidence_quotes": [], "reason": "通过" }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
            }
        }
    }

    @Test
    void singleConnectionCallAndQuoteLocationEnforceDualPathPostValidationSavepointAndRollbackOnH2()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            String summary = verifySingleConnectionCallAndQuoteLocation(sandbox.dataSource(), "H2");
            assertThat(summary).contains("单连接 AI 调用、双路径引文定位、Savepoint 并发保护与回滚核对全部通过");
        }
    }

    /**
     * 双端（H2 与 MySQL InnoDB）共享的单连接事务级调用与引文定位验证：
     * 覆盖 {@link AiStateSeeder#seedAiLedgersOnConnection}、{@link AiStateExporter#appendAiSlices}、
     * {@link AiRuntimeService#checkModelEnabledOnConnection}、{@link SrcRuntimeService#readDocOnConnection}、
     * {@link SrcRuntimeService#locateQuoteOnConnection} 以及 {@link AiRuntimeService#callOnConnection}
     * 在 {@code run_execution FOR UPDATE} 排他行锁下的 {@code cache_hit == false / true} 双路径引文核验、
     * 外层回滚原子性与 8 线程跨执行同指纹并发 {@link java.sql.Savepoint} 唯一键回退。
     */
    public static String verifySingleConnectionCallAndQuoteLocation(DataSource dataSource, String engineLabel)
            throws Exception {
        resetCleanAiTablesWithBuiltins(dataSource);
        AiStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r01", "r02"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                            { "execution_id": "r02", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                          ],
                          "model_instances": [
                            {
                              "instance_key": "m-enabled",
                              "provider_key": "p-on",
                              "provider_type": "openai",
                              "provider_enabled": true,
                              "model_id": "gpt-4o",
                              "enabled": true
                            },
                            {
                              "instance_key": "m-disabled",
                              "provider_key": "p-on",
                              "provider_type": "openai",
                              "provider_enabled": true,
                              "model_id": "gpt-4o-mini",
                              "enabled": false
                            },
                            {
                              "instance_key": "m-prov-off",
                              "provider_key": "p-off",
                              "provider_type": "anthropic",
                              "provider_enabled": false,
                              "model_id": "claude-3-7-sonnet",
                              "enabled": true
                            }
                          ]
                        }
                        """.formatted(DEMO_ENTRY_V1)),
                true,
                AiCapabilities.CALL
        );

        SrcRuntimeService srcService = new SrcRuntimeService(dataSource);
        AiRuntimeService aiService = new AiRuntimeService(dataSource);

        long r01RowId;
        long r02RowId;
        try (Connection conn = dataSource.getConnection()) {
            r01RowId = queryExecutionRowId(conn, "r01");
            r02RowId = queryExecutionRowId(conn, "r02");

            // 1. checkModelEnabledOnConnection 全部四分支核对
            AiRuntimeService.ResolvedModelProvider fakeProv =
                    AiRuntimeService.checkModelEnabledOnConnection(conn, "fake-default");
            assertThat(fakeProv.providerType()).isEqualTo("fake-ai");
            AiRuntimeService.ResolvedModelProvider okProv =
                    AiRuntimeService.checkModelEnabledOnConnection(conn, "m-enabled");
            assertThat(okProv.providerType()).isEqualTo("openai");
            assertThat(okProv.modelId()).isEqualTo("gpt-4o");
            assertThatThrownBy(() -> AiRuntimeService.checkModelEnabledOnConnection(conn, "m-not-exist"))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code())
                            .isEqualTo(AiErrorCode.MODEL_INSTANCE_NOT_FOUND));
            assertThatThrownBy(() -> AiRuntimeService.checkModelEnabledOnConnection(conn, "m-disabled"))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code())
                            .isEqualTo(AiErrorCode.MODEL_INSTANCE_DISABLED));
            assertThatThrownBy(() -> AiRuntimeService.checkModelEnabledOnConnection(conn, "m-prov-off"))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code())
                            .isEqualTo(AiErrorCode.MODEL_INSTANCE_DISABLED));
        }

        // 2. 同连接锁住 run_execution(r01) FOR UPDATE，登记素材并验证 readDocOnConnection / locateQuoteOnConnection
        //    以及 cache_hit=false 下引文找不到 (QUOTE_NOT_FOUND -> AI_OUTPUT_INVALID) 不写缓存只写 FAILED 日志
        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                lockExecutionRowForUpdate(conn, r01RowId);
                srcService.registerDocOnConnection(
                        conn, r01RowId, "r01", "原始数据", "评审结论🚀：等级定为甲级，备注口径完全吻合。", null
                );
                MaterialReadResult slice = srcService.readDocOnConnection(conn, r01RowId, "r01", "src/d1/5~6");
                assertThat(slice.text()).isEqualTo("🚀：");
                QuoteLocationResult loc = srcService.locateQuoteOnConnection(
                        conn, r01RowId, "r01", List.of("src/d1"), "甲级"
                );
                assertThat(loc.position()).isEqualTo("src/d1/11~12");

                AiRuntimeService.ResolvedModelProvider prov =
                        AiRuntimeService.checkModelEnabledOnConnection(conn, "m-enabled");
                AiCallSpec selectSpec = new AiCallSpec(
                        "选择",
                        "m-enabled",
                        "v1",
                        "r01",
                        "inst/s1[r01]/title",
                        MAPPER.readTree("""
                                {
                                  "materials": ["评审结论🚀：等级定为甲级，备注口径完全吻合。"],
                                  "field": { "name": "等级", "description": "等级说明" },
                                  "options": ["甲", "乙", "丙"]
                                }
                                """)
                );

                // (a) cache_hit == false 且 quote 在素材中找不到 -> AI_OUTPUT_INVALID，ai_cache=0，ai_call_log 写 1 条 FAILED
                assertThatThrownBy(() -> aiService.callOnConnection(
                        conn,
                        r01RowId,
                        "s1",
                        selectSpec,
                        prov,
                        ctx -> new BackendReply.ReplyText("{\"found\":true,\"selected\":\"甲\",\"quote\":\"幻觉引文\"}"),
                        canonOut -> locateQuoteAsPostValidator(
                                srcService, conn, r01RowId, "r01", List.of("src/d1"),
                                canonOut.get("quote").textValue()
                        )
                ))
                        .isInstanceOf(AiException.class)
                        .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));

                ObjectNode snapAfterMissFail = NF.objectNode();
                AiStateExporter.appendAiSlices(conn, snapAfterMissFail);
                assertThat(snapAfterMissFail.path("ai_cache")).isEmpty();
                assertThat(snapAfterMissFail.path("ai_call_logs")).hasSize(1);
                assertThat(snapAfterMissFail.path("ai_call_logs").get(0).path("status").asText()).isEqualTo("FAILED");
                assertThat(snapAfterMissFail.path("ai_call_logs").get(0).path("cache_hit").asBoolean()).isFalse();
                assertThat(snapAfterMissFail.path("ai_call_logs").get(0).path("reply").asText())
                        .contains("幻觉引文");

                // (b) cache_hit == false 且契约与引文唯一定位均通过 -> 写入 ai_cache + SUCCESS 日志
                List<String> locatedHolder = new ArrayList<>();
                AiCallResult okMiss = aiService.callOnConnection(
                        conn,
                        r01RowId,
                        "s1",
                        selectSpec,
                        prov,
                        ctx -> new BackendReply.ReplyText("{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲级\"}"),
                        canonOut -> locatedHolder.add(locateQuoteAsPostValidator(
                                srcService, conn, r01RowId, "r01", List.of("src/d1"),
                                canonOut.get("quote").textValue()
                        ))
                );
                assertThat(okMiss.cacheHit()).isFalse();
                assertThat(locatedHolder).containsExactly("src/d1/11~12");

                // (c) 同连接第二次调用命中缓存（cache_hit == true）且当前 scope 引文唯一 -> 不调后端，写 cache_hit=true SUCCESS 日志
                locatedHolder.clear();
                AiCallResult okHit = aiService.callOnConnection(
                        conn,
                        r01RowId,
                        "s1",
                        selectSpec,
                        prov,
                        ctx -> {
                            throw new AssertionError("命中缓存时不应调用后端");
                        },
                        canonOut -> locatedHolder.add(locateQuoteAsPostValidator(
                                srcService, conn, r01RowId, "r01", List.of("src/d1"),
                                canonOut.get("quote").textValue()
                        ))
                );
                assertThat(okHit.cacheHit()).isTrue();
                assertThat(locatedHolder).containsExactly("src/d1/11~12");

                conn.commit();
            } catch (Throwable t) {
                conn.rollback();
                throw t;
            } finally {
                conn.setAutoCommit(origAuto);
            }
        }

        // 3. 路径 B 负向核对：执行 r02 绑定两份均含 "甲级" 的素材文档，命中上述已入库的 ai_cache（cache_hit == true），
        //    但当前实例 scope=["src/d1", "src/d2"] 下 locateQuote 报 QUOTE_AMBIGUOUS ->
        //    保留原 ai_cache 不变，写 1 条 cache_hit=true, FAILED, reply=cachedJson, error_message=AI_OUTPUT_INVALID 日志
        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                lockExecutionRowForUpdate(conn, r02RowId);
                srcService.registerDocOnConnection(conn, r02RowId, "r02", "原始数据", "第一份：甲级", null);
                srcService.registerDocOnConnection(conn, r02RowId, "r02", "用户补充", "第二份：甲级", null);

                AiRuntimeService.ResolvedModelProvider prov =
                        AiRuntimeService.checkModelEnabledOnConnection(conn, "m-enabled");
                AiCallSpec r02SelectSpec = new AiCallSpec(
                        "选择",
                        "m-enabled",
                        "v1",
                        "r02",
                        "inst/s1[r02]/title",
                        MAPPER.readTree("""
                                {
                                  "materials": ["评审结论🚀：等级定为甲级，备注口径完全吻合。"],
                                  "field": { "name": "等级", "description": "等级说明" },
                                  "options": ["甲", "乙", "丙"]
                                }
                                """)
                );

                assertThatThrownBy(() -> aiService.callOnConnection(
                        conn,
                        r02RowId,
                        "s1",
                        r02SelectSpec,
                        prov,
                        ctx -> {
                            throw new AssertionError("命中缓存时不应调用后端");
                        },
                        canonOut -> locateQuoteAsPostValidator(
                                srcService, conn, r02RowId, "r02", List.of("src/d1", "src/d2"),
                                canonOut.get("quote").textValue()
                        )
                ))
                        .isInstanceOf(AiException.class)
                        .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));

                conn.commit();
            } catch (Throwable t) {
                conn.rollback();
                throw t;
            } finally {
                conn.setAutoCommit(origAuto);
            }
        }

        ObjectNode afterCacheHitAmbiguous = AiStateExporter.read(dataSource);
        assertThat(afterCacheHitAmbiguous.path("ai_cache")).hasSize(1);
        JsonNode logsAfterR02 = afterCacheHitAmbiguous.path("ai_call_logs");
        assertThat(logsAfterR02).hasSize(4);
        JsonNode lastLog = logsAfterR02.get(3);
        assertThat(lastLog.path("execution_id").asText()).isEqualTo("r02");
        assertThat(lastLog.path("cache_hit").asBoolean()).isTrue();
        assertThat(lastLog.path("status").asText()).isEqualTo("FAILED");
        assertThat(lastLog.path("reply").asText())
                .isEqualTo("{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲级\"}");
        assertThat(lastLog.path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");

        // 4. 单连接原子回滚验证：callOnConnection 成功写入 ai_cache 与 ai_call_log 后外层模拟 STORAGE_CONFLICT 执行 rollback，after == before
        String beforeRollbackText = CanonicalJsonPrinter.printJsonNode(afterCacheHitAmbiguous);
        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                lockExecutionRowForUpdate(conn, r01RowId);
                AiRuntimeService.ResolvedModelProvider prov =
                        AiRuntimeService.checkModelEnabledOnConnection(conn, "m-enabled");
                AiCallSpec nlSpec = new AiCallSpec(
                        "字段校验（自然语言）",
                        "m-enabled",
                        "v1",
                        "r01",
                        "inst/s1[r01]/title",
                        MAPPER.readTree("""
                                {
                                  "field": { "name": "备注", "description": "备注说明" },
                                  "scope": "本身",
                                  "check_text": "备注口径吻合",
                                  "current": { "value": "口径完全吻合", "quote": "口径完全吻合" },
                                  "bindings": []
                                }
                                """)
                );
                AiCallResult uncommittedRes = aiService.callOnConnection(
                        conn,
                        r01RowId,
                        "s1",
                        nlSpec,
                        prov,
                        ctx -> new BackendReply.ReplyText(
                                "{\"conclusion\":\"是\",\"evidence_quotes\":[\"口径完全吻合\"],\"reason\":\"原文明确写出吻合\"}"
                        ),
                        canonOut -> {
                            for (JsonNode q : canonOut.get("evidence_quotes")) {
                                locateQuoteAsPostValidator(
                                        srcService, conn, r01RowId, "r01", List.of("src/d1"), q.textValue()
                                );
                            }
                        }
                );
                assertThat(uncommittedRes.cacheHit()).isFalse();
                // 模拟后续字段落表超长触发整事务回滚
                conn.rollback();
            } finally {
                conn.setAutoCommit(origAuto);
            }
        }
        assertThat(CanonicalJsonPrinter.printJsonNode(AiStateExporter.read(dataSource)))
                .as(engineLabel + ": 单连接外层 rollback 必须将当次写入的 ai_cache 与 ai_call_log 完整回滚至 after == before")
                .isEqualTo(beforeRollbackText);

        // 5. 8 线程跨执行同去标识指纹并发执行 run_execution FOR UPDATE + callOnConnection（同时验证 seedAiLedgersOnConnection 同连接装入、零外键死锁与 Savepoint 唯一键回退）
        resetCleanAiTablesWithBuiltins(dataSource);
        final int concThreads = 8;
        ArrayNode allocArr = NF.arrayNode();
        ArrayNode execArr = NF.arrayNode();
        for (int i = 0; i < concThreads; i++) {
            String eid = "r" + (11 + i);
            allocArr.add(eid);
            execArr.addObject()
                    .put("execution_id", eid)
                    .put("stage", "s1")
                    .put("entry_type", "def/ai_demo/entry@1")
                    .put("status", "执行中");
        }
        ObjectNode baseLinkState = NF.objectNode();
        baseLinkState.putArray("finalized").add(MAPPER.readTree(DEMO_ENTRY_V1));
        baseLinkState.set("allocated_ids", allocArr);
        baseLinkState.set("executions", execArr);

        ObjectNode aiLedgerState = NF.objectNode();
        aiLedgerState.putArray("model_instances").addObject()
                .put("instance_key", "m-conc")
                .put("model_id", "gpt-4o");

        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                ObjectNode seededRoot = me.mzj.baton.lang.link.state.LinkStateSeeder.seedBaseInTransaction(
                        new JdbcTypeCatalog(dataSource),
                        conn,
                        baseLinkState,
                        true,
                        AiCapabilities.CALL
                );
                AiStateSeeder.seedAiLedgersOnConnection(
                        conn,
                        aiLedgerState,
                        AiCallContractRegistry.withDefaultContracts(),
                        seededRoot
                );
                conn.commit();
                assertThat(seededRoot.path("model_instances")).hasSize(1);
            } catch (Throwable t) {
                conn.rollback();
                throw t;
            } finally {
                conn.setAutoCommit(origAuto);
            }
        }

        long[] execRowIds = new long[concThreads];
        try (Connection conn = dataSource.getConnection()) {
            for (int i = 0; i < concThreads; i++) {
                String eid = "r" + (11 + i);
                execRowIds[i] = queryExecutionRowId(conn, eid);
                srcService.registerDoc(eid, "原始数据", "统一评审结论：甲级", null);
            }
        }

        CyclicBarrier barrier = new CyclicBarrier(concThreads);
        ExecutorService pool = Executors.newFixedThreadPool(concThreads);
        try {
            List<Future<AiCallResult>> futures = new ArrayList<>(concThreads);
            for (int i = 0; i < concThreads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    String eid = "r" + (11 + idx);
                    long rowId = execRowIds[idx];
                    try (Connection conn = dataSource.getConnection()) {
                        boolean origAuto = conn.getAutoCommit();
                        conn.setAutoCommit(false);
                        try {
                            lockExecutionRowForUpdate(conn, rowId);
                            AiRuntimeService.ResolvedModelProvider prov =
                                    AiRuntimeService.checkModelEnabledOnConnection(conn, "m-conc");
                            AiCallSpec spec = new AiCallSpec(
                                    "选择",
                                    "m-conc",
                                    "v1",
                                    eid,
                                    "inst/s1[" + eid + "]/title",
                                    MAPPER.readTree("""
                                            {
                                              "materials": ["统一评审结论：甲级"],
                                              "field": { "name": "等级", "description": "等级说明" },
                                              "options": ["甲", "乙", "丙"],
                                              "previous_problem": {
                                                "kind": "不清楚",
                                                "position": "inst/s1[%s]/title",
                                                "found_at": "类型检查",
                                                "reason": "重试核对"
                                              }
                                            }
                                            """.formatted(eid))
                            );
                            barrier.await(15, TimeUnit.SECONDS);
                            AiCallResult res = aiService.callOnConnection(
                                    conn,
                                    rowId,
                                    "s1",
                                    spec,
                                    prov,
                                    ctx -> new BackendReply.ReplyText(
                                            "{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲级\"}"
                                    ),
                                    canonOut -> locateQuoteAsPostValidator(
                                            srcService, conn, rowId, eid, List.of("src/d1"),
                                            canonOut.get("quote").textValue()
                                    )
                            );
                            conn.commit();
                            return res;
                        } catch (Throwable t) {
                            conn.rollback();
                            throw t;
                        } finally {
                            conn.setAutoCommit(origAuto);
                        }
                    }
                }));
            }

            Set<String> fps = new HashSet<>();
            for (Future<AiCallResult> f : futures) {
                AiCallResult r = f.get(30, TimeUnit.SECONDS);
                assertThat(r.output().path("selected").asText()).isEqualTo("甲");
                fps.add(r.fingerprint());
            }
            assertThat(fps).hasSize(1);
            ObjectNode exportedAfterConc = AiStateExporter.read(dataSource);
            assertThat(exportedAfterConc.path("ai_cache")).hasSize(1);
            assertThat(exportedAfterConc.path("ai_call_logs")).hasSize(concThreads);
        } finally {
            shutdownAndAwait(pool);
            resetCleanAiTablesWithBuiltins(dataSource);
        }

        return engineLabel + " 单连接 AI 调用、双路径引文定位、Savepoint 并发保护与回滚核对全部通过";
    }

    // =========================================================================
    // 9. 步骤 5.3-1 新增："定位出处" 契约、提示词模板渲染与第 6 层闭环单测
    // =========================================================================

    @Test
    void locateSourceCallContractValidatesInputsTemplateSlotsOutputsAndCrossInstanceFingerprint()
            throws Exception {
        assertThat(LocateSourceCallContract.INSTANCE.kind()).isEqualTo(AiCallKind.LOCATE_SOURCE);
        assertThat(LocateSourceCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 9.1 正例 A：携带 field.description、target_type.description、含可选片段的 sentence 与 previous_problem，打乱全部四层键序重排
        ObjectNode canonFullR01 = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "previous_problem": {
                    "reason": "前轮引文属于草稿",
                    "found_at": "dyn/s1[r01]/ext#hq_addr/字段校验1",
                    "position": "inst/s1[r01]/hq_addr",
                    "kind": "不清楚"
                  },
                  "target_type": {
                    "sentence": "{city}市{street}[，备注：{note} | ，无备注]。",
                    "description": "办公地址详情",
                    "name": "办公地址"
                  },
                  "field": {
                    "description": "总部办公地址",
                    "name": "总部地址"
                  },
                  "materials": ["草稿：北京。正式总部：杭州文三路。"]
                }
                """));
        assertThat(actualFieldNames(canonFullR01))
                .containsExactly("materials", "field", "target_type", "previous_problem");
        assertThat(actualFieldNames(canonFullR01.get("field")))
                .containsExactly("name", "description");
        assertThat(actualFieldNames(canonFullR01.get("target_type")))
                .containsExactly("name", "description", "sentence");
        assertThat(actualFieldNames(canonFullR01.get("previous_problem")))
                .containsExactly("kind", "position", "found_at", "reason");

        // 跨实例 r02 仅 previous_problem.{position, found_at} 实例标识不同：去标识指纹必须与 r01 及 reference_ai.py 逐位相等
        ObjectNode canonFullR02 = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["草稿：北京。正式总部：杭州文三路。"],
                  "field": { "name": "总部地址", "description": "总部办公地址" },
                  "target_type": {
                    "name": "办公地址",
                    "description": "办公地址详情",
                    "sentence": "{city}市{street}[，备注：{note} | ，无备注]。"
                  },
                  "previous_problem": {
                    "kind": "不清楚",
                    "position": "inst/s1[r02]/hq_addr",
                    "found_at": "dyn/s1[r02]/ext#hq_addr/字段校验1",
                    "reason": "前轮引文属于草稿"
                  }
                }
                """));
        ObjectNode strippedR01 = LocateSourceCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonFullR01);
        ObjectNode strippedR02 = LocateSourceCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonFullR02);
        assertThat(strippedR01.path("previous_problem").path("position").asText())
                .isEqualTo("inst/s1[*]/hq_addr");
        assertThat(strippedR01.path("previous_problem").path("found_at").asText())
                .isEqualTo("dyn/s1[*]/ext#hq_addr/字段校验1");
        assertThat(CanonicalJsonPrinter.printJsonNode(strippedR01))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(strippedR02));
        String fpR01 = AiCacheFingerprints.computeFingerprint(
                AiCallKind.LOCATE_SOURCE, "v1", "fake-default", strippedR01
        );
        String fpR02 = AiCacheFingerprints.computeFingerprint(
                AiCallKind.LOCATE_SOURCE, "v1", "fake-default", strippedR02
        );
        assertThat(fpR01)
                .isEqualTo(fpR02)
                .isEqualTo("4f2f4d3b7f87995610930308c45b27e771d5cad495594f8045301fead880bf2e");

        // 9.2 正例 B：按规范 S5 同时省略 field.description 与 target_type.description，且 target_type.sentence 为含双引号的零槽位固定句
        ObjectNode canonMinimalZeroSlot = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "target_type": {
                    "sentence": "固定归档标识为\\"甲级\\"。",
                    "name": "归档标识"
                  },
                  "materials": ["第一段\\n\\tinst/s1[r01]/hq_addr 归档🚀", "第二段补充正文"],
                  "field": { "name": "归档槽位" }
                }
                """));
        assertThat(actualFieldNames(canonMinimalZeroSlot))
                .containsExactly("materials", "field", "target_type");
        assertThat(actualFieldNames(canonMinimalZeroSlot.get("field")))
                .containsExactly("name");
        assertThat(actualFieldNames(canonMinimalZeroSlot.get("target_type")))
                .containsExactly("name", "sentence");

        // 单独省略其中一个 description 均合法，且 materials / description / reason 中的位置字样在去标识时原样保留
        ObjectNode canonOmitTargetDesc = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["杭州文三路"],
                  "field": { "name": "地址", "description": "inst/s1[r01]/hq_addr" },
                  "target_type": { "name": "地址类型", "sentence": "{city}市。" }
                }
                """));
        assertThat(actualFieldNames(canonOmitTargetDesc.get("field"))).containsExactly("name", "description");
        assertThat(actualFieldNames(canonOmitTargetDesc.get("target_type"))).containsExactly("name", "sentence");
        assertThat(LocateSourceCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonOmitTargetDesc)
                .path("field").path("description").asText())
                .isEqualTo("inst/s1[r01]/hq_addr");

        ObjectNode canonPreserveText = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["inst/s1[r01]/hq_addr"],
                  "field": { "name": "地址" },
                  "target_type": {
                    "name": "地址类型",
                    "description": "inst/s1[r01]/hq_addr",
                    "sentence": "{city}市。"
                  },
                  "previous_problem": {
                    "kind": "不清楚",
                    "position": "inst/s1[r01]/hq_addr",
                    "found_at": "def/comp/host@1#hq_addr/字段校验1",
                    "reason": "inst/s1[r01]/hq_addr"
                  }
                }
                """));
        ObjectNode strippedPreserve = LocateSourceCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonPreserveText);
        assertThat(strippedPreserve.path("materials").get(0).asText()).isEqualTo("inst/s1[r01]/hq_addr");
        assertThat(strippedPreserve.path("target_type").path("description").asText()).isEqualTo("inst/s1[r01]/hq_addr");
        assertThat(strippedPreserve.path("target_type").path("sentence").asText()).isEqualTo("{city}市。");
        assertThat(strippedPreserve.path("previous_problem").path("found_at").asText())
                .isEqualTo("def/comp/host@1#hq_addr/字段校验1");
        assertThat(strippedPreserve.path("previous_problem").path("reason").asText()).isEqualTo("inst/s1[r01]/hq_addr");
        assertThat(strippedPreserve.path("previous_problem").path("position").asText()).isEqualTo("inst/s1[*]/hq_addr");

        // 9.3 输入单点反例矩阵（均抛 AiErrorCode.FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badLocateIn : List.of(
                // 顶层非对象或空对象
                "[]",
                "{}",
                // 缺少必填键 materials / field / target_type
                """
                {"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"}}
                """,
                // 顶层含未知键或 null 属性
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},"extra":1}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},"previous_problem":null}
                """,
                // materials 空数组、纯空白、含 NUL 字符、非字符串
                """
                {"materials":[],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["   \\n\\t  "],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["含NUL\\u0000正文"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":[123],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                // field 缺 name、含未知键、description 为 null、name 或 description 含英文双引号
                """
                {"materials":["杭州"],"field":{"description":"仅说明"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址","type":"def/comp/a@1"},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址","description":null},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"含\\"双引号\\""},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址","description":"含\\"双引号\\""},"target_type":{"name":"地址","sentence":"{city}市。"}}
                """,
                // target_type 缺 name、缺 sentence、含未知键、name 或 description 含英文双引号
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。","extra":true}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"含\\"双引号\\"","sentence":"{city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","description":"含\\"双引号\\"","sentence":"{city}市。"}}
                """,
                // target_type.sentence 首尾空白、括号未闭合、非法可选片段、嵌套可选片段、非法槽位标识符、重复槽位
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":" {city}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"[，备注：{note} | 无备注"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"[，备注：{note}]"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"[[{a} | 空] | 无]"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"[纯文字无槽位 | 无]"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{BadSlot}市。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}与{city}。"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}与[子段{city} | 无子段]"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"[子段{a}与{a} | 无子段]"}}
                """,
                // previous_problem 缺键、含列项专属 candidate_sources、非法 kind、非法 position、空白 reason
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},
                 "previous_problem":{"kind":"不清楚","position":"inst/s1[r01]/f","found_at":"核验"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},
                 "previous_problem":{"kind":"不清楚","position":"inst/s1[r01]/f","candidate_sources":["src/d1"],"found_at":"核验","reason":"原因"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},
                 "previous_problem":{"kind":"未知问题","position":"inst/s1[r01]/f","found_at":"核验","reason":"原因"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},
                 "previous_problem":{"kind":"不清楚","position":"bad-pos","found_at":"核验","reason":"原因"}}
                """,
                """
                {"materials":["杭州"],"field":{"name":"地址"},"target_type":{"name":"地址","sentence":"{city}市。"},
                 "previous_problem":{"kind":"不清楚","position":"inst/s1[r01]/f","found_at":"核验","reason":"   "}}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badLocateIn);
            assertThatThrownBy(() -> LocateSourceCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法定位出处输入必须抛 FORMAT_VALUE_INVALID: " + badLocateIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 9.4 输出正例与规范键序重排（单参与双参一致）
        ObjectNode outFound = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"quote\":\"正式总部：杭州文三路。\",\"found\":true}"
        );
        assertThat(actualFieldNames(outFound)).containsExactly("found", "quote");
        assertThat(outFound.path("found").asBoolean()).isTrue();
        assertThat(outFound.path("quote").asText()).isEqualTo("正式总部：杭州文三路。");
        assertThat(LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"quote\":\"正式总部：杭州文三路。\",\"found\":true}", canonFullR01
        )).isEqualTo(outFound);

        ObjectNode outNotFound = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"result\":\"没有\",\"found\":false}"
        );
        assertThat(actualFieldNames(outNotFound)).containsExactly("found", "result");
        assertThat(outNotFound.path("found").asBoolean()).isFalse();
        assertThat(outNotFound.path("result").asText()).isEqualTo("没有");
        assertThat(LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"result\":\"没有\",\"found\":false}", canonFullR01
        )).isEqualTo(outNotFound);

        // 9.5 输出反例矩阵（均抛 AiErrorCode.AI_OUTPUT_INVALID）
        for (String badLocateOut : List.of(
                "",
                "   ",
                "{bad-json",
                "{\"found\":true,\"quote\":\"杭州\"} trailing",
                "[]",
                "{}",
                "{\"quote\":\"杭州\"}",
                "{\"found\":\"true\",\"quote\":\"杭州\"}",
                // 重复键 JSON
                "{\"found\":true,\"quote\":\"甲\",\"quote\":\"乙\"}",
                "{\"found\":false,\"result\":\"没有\",\"result\":\"没有\"}",
                // found=true 缺 quote、空 quote、含 NUL、混带多余键
                "{\"found\":true}",
                "{\"found\":true,\"quote\":\"\"}",
                "{\"found\":true,\"quote\":\"杭\\u0000州\"}",
                "{\"found\":true,\"quote\":123}",
                "{\"found\":true,\"quote\":\"杭州\",\"result\":\"没有\"}",
                "{\"found\":true,\"quote\":\"杭州\",\"value\":\"杭州\"}",
                // found=false 缺 result、result != "没有"、混带多余键
                "{\"found\":false}",
                "{\"found\":false,\"result\":\"不清楚\"}",
                "{\"found\":false,\"result\":\"未找到\"}",
                "{\"found\":false,\"result\":\"没有\",\"quote\":\"杭州\"}"
        )) {
            assertThatThrownBy(() -> LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(badLocateOut))
                    .as("非法定位出处输出必须抛 AI_OUTPUT_INVALID: " + badLocateOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void locateSourceContractAndTemplateExecuteClosedLoopThroughLayer6CapabilitiesAndAiStateExpectation()
            throws Exception {
        CaseRunner runner = CaseRunner.createDefault();

        // 1. AiStateSeeder 预置 r99 的 "定位出处" 重试缓存（省略 field.description 与 target_type.description），
        //    再经第 6 层 ai.call_sequence 走通：r01 首次未命中写缓存 -> r02 首次命中缓存 -> r01 重试去标识命中 r99 预置缓存 -> r02 未找到写 found:false 缓存
        JsonNode seqInput = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                      { "execution_id": "r02", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "定位出处",
                        "input": {
                          "materials": ["草稿：北京。正式总部：杭州文三路。"],
                          "field": { "name": "总部地址" },
                          "target_type": { "name": "地址", "sentence": "{city}市{street}。" },
                          "previous_problem": {
                            "kind": "不清楚",
                            "position": "inst/s1[r99]/title",
                            "found_at": "def/ai_demo/entry@1#title/字段校验1",
                            "reason": "草稿段落非正式总部"
                          }
                        },
                        "output": { "found": true, "quote": "正式总部：杭州文三路。" }
                      }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "定位出处",
                        "match": { "field_name": "总部地址", "is_retry": false },
                        "times": 1,
                        "reply_json": { "found": true, "quote": "草稿：北京。" }
                      },
                      {
                        "call_kind": "定位出处",
                        "match": { "field_name": "备用地址", "is_retry": false },
                        "times": 1,
                        "reply_json": { "found": false, "result": "没有" }
                      }
                    ]
                  },
                  "calls": [
                    {
                      "call_kind": "定位出处",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["草稿：北京。正式总部：杭州文三路。"],
                        "field": { "name": "总部地址" },
                        "target_type": { "name": "地址", "sentence": "{city}市{street}。" }
                      }
                    },
                    {
                      "call_kind": "定位出处",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "materials": ["草稿：北京。正式总部：杭州文三路。"],
                        "field": { "name": "总部地址" },
                        "target_type": { "name": "地址", "sentence": "{city}市{street}。" }
                      }
                    },
                    {
                      "call_kind": "定位出处",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["草稿：北京。正式总部：杭州文三路。"],
                        "field": { "name": "总部地址" },
                        "target_type": { "name": "地址", "sentence": "{city}市{street}。" },
                        "previous_problem": {
                          "kind": "不清楚",
                          "position": "inst/s1[r01]/title",
                          "found_at": "def/ai_demo/entry@1#title/字段校验1",
                          "reason": "草稿段落非正式总部"
                        }
                      }
                    },
                    {
                      "call_kind": "定位出处",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "materials": ["全文未提备用办公地点。"],
                        "field": { "name": "备用地址", "description": "可选备用办公点" },
                        "target_type": {
                          "name": "地址",
                          "description": "办公地址信息",
                          "sentence": "{city}市{street}。"
                        }
                      }
                    }
                  ]
                }
                """.formatted(DEMO_ENTRY_V1));

        CallContext seqCtx = DefaultCapabilities.registry().newCallContext();
        JsonNode seqActual = seqCtx.call(AiCapabilities.CALL_SEQUENCE, seqInput);
        assertThat(seqActual.has("ok")).isTrue();
        JsonNode seqResults = seqActual.path("ok").path("results");
        assertThat(seqResults).hasSize(4);
        assertThat(seqResults.get(0).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(0).path("output").path("quote").asText()).isEqualTo("草稿：北京。");
        assertThat(seqResults.get(1).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(1).path("fingerprint").asText())
                .isEqualTo(seqResults.get(0).path("fingerprint").asText());
        assertThat(seqResults.get(2).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(2).path("output").path("quote").asText()).isEqualTo("正式总部：杭州文三路。");
        assertThat(seqResults.get(3).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(3).path("output"))
                .isEqualTo(MAPPER.readTree("{\"found\":false,\"result\":\"没有\"}"));
        assertThat(AiStateExpectation.forCapability(AiCapabilities.CALL_SEQUENCE)
                .verify(seqInput, seqActual, seqCtx.attachments()))
                .isEmpty();

        // 2. 第 6 层 ai.call 输出不合格（quote 为空串 ""） -> 报 AI_OUTPUT_INVALID、记 FAILED 日志、零缓存污染，且过 AiStateExpectation
        CaseGroupFile.CaseItem badLocateOutCase = new CaseGroupFile.CaseItem(
                "SYNTH-LOCATE-EMPTY-QUOTE",
                AiCapabilities.CALL,
                List.of("SYNTH/locate_empty_quote"),
                "定位出处输出空 quote 时报 AI_OUTPUT_INVALID",
                MAPPER.readTree("""
                        {
                          "call_kind": "定位出处",
                          "input": {
                            "materials": ["正式总部：杭州文三路。"],
                            "field": { "name": "总部地址" },
                            "target_type": { "name": "地址", "sentence": "{city}市{street}。" }
                          },
                          "fake_ai": {
                            "format": "baton-fake-ai/1",
                            "steps": [
                              {
                                "call_kind": "定位出处",
                                "reply_json": { "found": true, "quote": "" }
                              }
                            ]
                          }
                        }
                        """),
                MAPPER.readTree("{\"error\": \"AI_OUTPUT_INVALID\"}")
        );
        CaseRunner.CaseRunResult badLocateRes = runner.runCase(badLocateOutCase);
        assertThat(badLocateRes.passed())
                .as("定位出处空 quote 反例必须通过含 AiStateExpectation 在内的 CaseRunner 校验: "
                        + badLocateRes.failureReason())
                .isTrue();

        // 3. AiStateSeeder 预置非法 "定位出处" ai_cache（target_type.sentence 重复槽位，或 output 混带多余键）均抛 StateRejectedException 并整单回滚
        for (String badCacheState : List.of(
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "定位出处",
                      "input": {
                        "materials": ["正文"],
                        "field": { "name": "地址" },
                        "target_type": { "name": "地址", "sentence": "{city}与[子段{city} | 无]" }
                      },
                      "output": { "found": true, "quote": "正文" }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "定位出处",
                      "input": {
                        "materials": ["正文"],
                        "field": { "name": "地址" },
                        "target_type": { "name": "地址", "sentence": "{city}市。" }
                      },
                      "output": { "found": true, "value": "杭州", "quote": "正文" }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
            }
        }
    }

    // =========================================================================
    // 10. 步骤 5.4-1 新增："列项" 与 "列全核验" 契约、单点正反例与第 6 层闭环单测
    // =========================================================================

    @Test
    void listItemsCallContractValidatesInputsCandidateSourcesTemplateSlotsOutputsAndFingerprint()
            throws Exception {
        assertThat(ListItemsCallContract.INSTANCE.kind()).isEqualTo(AiCallKind.LIST_ITEMS);
        assertThat(ListItemsCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 10.1 正例 A：复合元素（带可选片段与双引号字面量的 sentence）+ 带 candidate_sources 的 previous_problem，打乱全部四层键序重排
        ObjectNode canonCompR01 = ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "previous_problem": {
                    "reason": "第1项与第3项均指向同一成员林晓峰",
                    "found_at": "dyn/s1[r01]/ext#members/字段校验1",
                    "candidate_sources": ["src/d1/4~10", "src/d1/12~13", "src/d1/15~21"],
                    "position": "inst/s1[r01]/members",
                    "kind": "重复"
                  },
                  "element_type": {
                    "sentence": "{member_name}[（{role}） | ，角色待定]。",
                    "description": "团队成员信息",
                    "name": "成员"
                  },
                  "field": {
                    "description": "项目核心成员",
                    "name": "成员清单"
                  },
                  "materials": ["成员：林晓峰（组长）、陈宇、林晓峰（架构）。"]
                }
                """));
        assertThat(actualFieldNames(canonCompR01))
                .containsExactly("materials", "field", "element_type", "previous_problem");
        assertThat(actualFieldNames(canonCompR01.get("field")))
                .containsExactly("name", "description");
        assertThat(actualFieldNames(canonCompR01.get("element_type")))
                .containsExactly("name", "description", "sentence");
        assertThat(actualFieldNames(canonCompR01.get("previous_problem")))
                .containsExactly("kind", "position", "candidate_sources", "found_at", "reason");

        // 跨实例 r99 仅 previous_problem.{position, found_at} 实例标识不同：去标识指纹与 r01 及 reference_ai.py 完全一致，且 candidate_sources 原样保留
        ObjectNode canonCompR99 = ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["成员：林晓峰（组长）、陈宇、林晓峰（架构）。"],
                  "field": { "name": "成员清单", "description": "项目核心成员" },
                  "element_type": {
                    "name": "成员",
                    "description": "团队成员信息",
                    "sentence": "{member_name}[（{role}） | ，角色待定]。"
                  },
                  "previous_problem": {
                    "kind": "重复",
                    "position": "inst/s1[r99]/members",
                    "candidate_sources": ["src/d1/4~10", "src/d1/12~13", "src/d1/15~21"],
                    "found_at": "dyn/s1[r99]/ext#members/字段校验1",
                    "reason": "第1项与第3项均指向同一成员林晓峰"
                  }
                }
                """));
        ObjectNode strippedR01 = ListItemsCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonCompR01);
        ObjectNode strippedR99 = ListItemsCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonCompR99);
        assertThat(strippedR01.path("previous_problem").path("position").asText())
                .isEqualTo("inst/s1[*]/members");
        assertThat(strippedR01.path("previous_problem").path("found_at").asText())
                .isEqualTo("dyn/s1[*]/ext#members/字段校验1");
        assertThat(strippedR01.path("previous_problem").path("candidate_sources"))
                .isEqualTo(MAPPER.readTree("[\"src/d1/4~10\",\"src/d1/12~13\",\"src/d1/15~21\"]"));
        assertThat(CanonicalJsonPrinter.printJsonNode(strippedR01))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(strippedR99));
        String fpR01 = AiCacheFingerprints.computeFingerprint(
                AiCallKind.LIST_ITEMS, "v1", "fake-default", strippedR01
        );
        String fpR99 = AiCacheFingerprints.computeFingerprint(
                AiCallKind.LIST_ITEMS, "v1", "fake-default", strippedR99
        );
        assertThat(fpR01)
                .isEqualTo(fpR99)
                .isEqualTo("654877cce79e6c3b8aaba5760eb62b52407bd8dad5b0b0e36e519cc59fe4e66d");

        // 10.2 正例 B：内置值元素省略 sentence 与 description，以及零槽位含双引号 sentence + 整份素材位置 candidate_sources
        ObjectNode canonValueBuiltin = ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "element_type": { "name": "文本" },
                  "field": { "name": "外号列表" },
                  "materials": ["外号：阿林、小林。"]
                }
                """));
        assertThat(actualFieldNames(canonValueBuiltin))
                .containsExactly("materials", "field", "element_type");
        assertThat(actualFieldNames(canonValueBuiltin.get("field")))
                .containsExactly("name");
        assertThat(actualFieldNames(canonValueBuiltin.get("element_type")))
                .containsExactly("name");

        ObjectNode canonZeroSlot = ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["inst/s1[r01]/tags 归档说明🚀"],
                  "field": { "name": "标签", "description": "inst/s1[r01]/tags" },
                  "element_type": {
                    "sentence": "固定归档标识为\\"核心\\"。",
                    "name": "归档标签",
                    "description": "inst/s1[r01]/tags"
                  },
                  "previous_problem": {
                    "reason": "inst/s1[r01]/tags 少于最少1项",
                    "found_at": "列表项数检查",
                    "position": "inst/s1[r01]/tags",
                    "kind": "缺失",
                    "candidate_sources": ["src/d1"]
                  }
                }
                """));
        assertThat(actualFieldNames(canonZeroSlot.get("element_type")))
                .containsExactly("name", "description", "sentence");
        assertThat(actualFieldNames(canonZeroSlot.get("previous_problem")))
                .containsExactly("kind", "position", "candidate_sources", "found_at", "reason");
        ObjectNode strippedPreserve =
                ListItemsCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonZeroSlot);
        assertThat(strippedPreserve.path("materials").get(0).asText()).isEqualTo("inst/s1[r01]/tags 归档说明🚀");
        assertThat(strippedPreserve.path("field").path("description").asText()).isEqualTo("inst/s1[r01]/tags");
        assertThat(strippedPreserve.path("element_type").path("description").asText()).isEqualTo("inst/s1[r01]/tags");
        assertThat(strippedPreserve.path("previous_problem").path("reason").asText())
                .isEqualTo("inst/s1[r01]/tags 少于最少1项");
        assertThat(strippedPreserve.path("previous_problem").path("position").asText())
                .isEqualTo("inst/s1[*]/tags");

        // 0 项列项失败重试时允许省略 previous_problem.candidate_sources
        ObjectNode canonRetryNoCand = ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["外号：阿林。"],
                  "field": { "name": "外号列表" },
                  "element_type": { "name": "文本" },
                  "previous_problem": {
                    "reason": "未提取出阿林",
                    "found_at": "列全核验",
                    "position": "inst/s1[r01]/nicknames",
                    "kind": "未列全"
                  }
                }
                """));
        assertThat(actualFieldNames(canonRetryNoCand.get("previous_problem")))
                .containsExactly("kind", "position", "found_at", "reason");

        // 确认单参 ExtractCallContract.validateAndCanonicalizePreviousProblem（"抽取" / "选择" / "定位出处" 共用）依然拒绝 candidate_sources
        JsonNode ppWithCandidates = MAPPER.readTree("""
                {
                  "kind": "重复",
                  "position": "inst/s1[r01]/tags",
                  "candidate_sources": ["src/d1/1~3"],
                  "found_at": "列全核验",
                  "reason": "存在重复"
                }
                """);
        assertThatThrownBy(() -> ExtractCallContract.validateAndCanonicalizePreviousProblem(ppWithCandidates))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));

        // 10.3 单点输入反例矩阵（每个反例相对合法基线仅改动一处，均精确抛 AiErrorCode.FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badListIn : List.of(
                // 顶层非对象或空对象
                "[]",
                "{}",
                // 缺少必填键 materials / field / element_type
                """
                {"field":{"name":"标签"},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["标签：甲"],"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"}}
                """,
                // 含未知顶层键或顶层 null 属性
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},"extra":1}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},"previous_problem":null}
                """,
                // materials 为空数组、纯空白、含 NUL、非字符串
                """
                {"materials":[],"field":{"name":"标签"},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["   \\n\\t  "],"field":{"name":"标签"},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["标签\\u0000甲"],"field":{"name":"标签"},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":[123],"field":{"name":"标签"},"element_type":{"name":"文本"}}
                """,
                // field 缺 name、含未知键、name 含英文双引号、description 含英文双引号
                """
                {"materials":["标签：甲"],"field":{"description":"仅说明"},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签","extra":1},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"含\\"双引号\\""},"element_type":{"name":"文本"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签","description":"含\\"双引号\\""},"element_type":{"name":"文本"}}
                """,
                // element_type 缺 name、含未知键、name 含英文双引号、description 含英文双引号、sentence 为空串
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"description":"说明"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本","extra":1}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"含\\"双引号\\""}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本","description":"含\\"双引号\\""}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"成员","sentence":"   "}}
                """,
                // element_type.sentence 花括号未闭合、首尾空白、含重复槽位（平铺或跨可选片段）
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"成员","sentence":"{a成员。"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"成员","sentence":" {a}成员。"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"成员","sentence":"{a}与{a}。"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"成员","sentence":"{a}[（{a}） | 无]。"}}
                """,
                // previous_problem.candidate_sources 为空数组 []、非字符串、含实例位置而非素材位置、区间倒置、前导零
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},
                 "previous_problem":{"kind":"重复","position":"inst/s1[r01]/tags","candidate_sources":[],"found_at":"列全核验","reason":"重复"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},
                 "previous_problem":{"kind":"重复","position":"inst/s1[r01]/tags","candidate_sources":[1],"found_at":"列全核验","reason":"重复"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},
                 "previous_problem":{"kind":"重复","position":"inst/s1[r01]/tags","candidate_sources":["inst/p[r01]/f"],"found_at":"列全核验","reason":"重复"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},
                 "previous_problem":{"kind":"重复","position":"inst/s1[r01]/tags","candidate_sources":["src/d1/9~3"],"found_at":"列全核验","reason":"重复"}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"element_type":{"name":"文本"},
                 "previous_problem":{"kind":"重复","position":"inst/s1[r01]/tags","candidate_sources":["src/d01/1~3"],"found_at":"列全核验","reason":"重复"}}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badListIn);
            assertThatThrownBy(() -> ListItemsCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法列项输入必须抛 FORMAT_VALUE_INVALID: " + badListIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 10.4 输出正例：支持空数组 {"items": []} 与多条 {"items": [{"quote": ...}]}
        ObjectNode outEmpty = ListItemsCallContract.INSTANCE.validateAndCanonicalizeOutput("{\"items\": []}");
        assertThat(actualFieldNames(outEmpty)).containsExactly("items");
        assertThat(outEmpty.path("items")).isEmpty();
        assertThat(ListItemsCallContract.INSTANCE.validateAndCanonicalizeOutput("{\"items\": []}", canonCompR01))
                .isEqualTo(outEmpty);

        ObjectNode outMulti = ListItemsCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"items\":[{\"quote\":\"林晓峰（组长）\"},{\"quote\":\"陈宇\"}]}"
        );
        assertThat(actualFieldNames(outMulti)).containsExactly("items");
        assertThat(outMulti.path("items")).hasSize(2);
        assertThat(actualFieldNames(outMulti.path("items").get(0))).containsExactly("quote");
        assertThat(outMulti.path("items").get(0).path("quote").asText()).isEqualTo("林晓峰（组长）");
        assertThat(outMulti.path("items").get(1).path("quote").asText()).isEqualTo("陈宇");

        // 10.5 单点输出反例矩阵（均抛 AiErrorCode.AI_OUTPUT_INVALID）
        for (String badListOut : List.of(
                "",
                "   ",
                "{bad-json",
                "{\"items\":[]} trailing",
                "{\"items\":[],\"items\":[]}",
                "{\"items\":[{\"quote\":\"甲\",\"quote\":\"乙\"}]}",
                "[]",
                "{}",
                "{\"quotes\":[]}",
                "{\"items\":[],\"extra\":1}",
                "{\"items\":null}",
                "{\"items\":{}}",
                "{\"items\":[\"甲\"]}",
                "{\"items\":[{}]}",
                "{\"items\":[{\"quote\":\"甲\",\"index\":1}]}",
                "{\"items\":[{\"quote\":123}]}",
                "{\"items\":[{\"quote\":\"\"}]}",
                "{\"items\":[{\"quote\":\"甲\\u0000乙\"}]}"
        )) {
            assertThatThrownBy(() -> ListItemsCallContract.INSTANCE.validateAndCanonicalizeOutput(badListOut))
                    .as("非法列项输出必须抛 AI_OUTPUT_INVALID: " + badListOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void verifyListCompletenessCallContractValidatesInputsOutputsCrossChecksIndicesAndPreservesFingerprint()
            throws Exception {
        assertThat(VerifyListCompletenessCallContract.INSTANCE.kind())
                .isEqualTo(AiCallKind.VERIFY_LIST_COMPLETENESS);
        assertThat(VerifyListCompletenessCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 10.6 输入正例：0 项 items: [] 与 1..3 连续编号输入规范重排，且去标识指纹深拷贝原样保留并与 reference_ai.py 一致
        ObjectNode canonZeroItems =
                VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "items": [],
                          "field": { "name": "模块标签" },
                          "materials": ["暂无任何模块标签。"]
                        }
                        """));
        assertThat(actualFieldNames(canonZeroItems)).containsExactly("materials", "field", "items");
        assertThat(actualFieldNames(canonZeroItems.get("field"))).containsExactly("name");
        assertThat(canonZeroItems.get("items")).isEmpty();

        ObjectNode canonThreeItems =
                VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "items": [
                            { "quote": "后端", "index": 1 },
                            { "quote": "网关", "index": 2 },
                            { "quote": "后端", "index": 3 }
                          ],
                          "field": {
                            "description": "关联技术模块",
                            "name": "模块标签"
                          },
                          "materials": ["标签：后端、网关、后端等其他模块。"]
                        }
                        """));
        assertThat(actualFieldNames(canonThreeItems)).containsExactly("materials", "field", "items");
        assertThat(actualFieldNames(canonThreeItems.get("field"))).containsExactly("name", "description");
        assertThat(canonThreeItems.get("items")).hasSize(3);
        for (int i = 0; i < 3; i++) {
            assertThat(actualFieldNames(canonThreeItems.get("items").get(i)))
                    .containsExactly("index", "quote");
            assertThat(canonThreeItems.get("items").get(i).get("index").intValue()).isEqualTo(i + 1);
        }

        ObjectNode strippedThreeItems =
                VerifyListCompletenessCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonThreeItems);
        assertThat(strippedThreeItems).isNotSameAs(canonThreeItems).isEqualTo(canonThreeItems);
        String fpThree = AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_LIST_COMPLETENESS, "v1", "fake-default", strippedThreeItems
        );
        assertThat(fpThree).isEqualTo("1a2749e93c9ca15ed1b1d7ab49be6d5960d8159614a1eb63db89671d51adcee1");

        // 即使素材或 quote 中出现形如 inst/s1[r01]/tags 的普通字样，stripInstanceIdsForFingerprint 亦逐字保留不改写
        ObjectNode canonWithPosLikeText =
                VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "materials": ["位置原文：inst/s1[r01]/tags"],
                          "field": { "name": "标签", "description": "inst/s1[r01]/tags" },
                          "items": [{ "index": 1, "quote": "inst/s1[r01]/tags" }]
                        }
                        """));
        assertThat(CanonicalJsonPrinter.printJsonNode(
                VerifyListCompletenessCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonWithPosLikeText)
        )).isEqualTo(CanonicalJsonPrinter.printJsonNode(canonWithPosLikeText));

        // 10.7 输出正例：覆盖全部合法分支与固定 6 键顺序 ["complete", "missing_items"?, "explicit_more_quote"?, "has_duplicate", "duplicate_groups"?, "reason"]
        ObjectNode outAllPass = VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"已全部列全且无重复\",\"has_duplicate\":false,\"complete\":true}",
                canonZeroItems
        );
        assertThat(actualFieldNames(outAllPass)).containsExactly("complete", "has_duplicate", "reason");

        ObjectNode outMissingOnly = VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                """
                {
                  "reason": "遗漏了前端模块",
                  "has_duplicate": false,
                  "missing_items": [{ "quote": "前端", "description": "前端展示模块" }],
                  "complete": false
                }
                """,
                canonThreeItems
        );
        assertThat(actualFieldNames(outMissingOnly))
                .containsExactly("complete", "missing_items", "has_duplicate", "reason");
        assertThat(actualFieldNames(outMissingOnly.path("missing_items").get(0)))
                .containsExactly("description", "quote");

        ObjectNode outExplicitMoreOnly = VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                """
                {
                  "explicit_more_quote": "等其他模块",
                  "reason": "原文明示还有其他模块",
                  "complete": false,
                  "has_duplicate": false
                }
                """,
                canonThreeItems
        );
        assertThat(actualFieldNames(outExplicitMoreOnly))
                .containsExactly("complete", "explicit_more_quote", "has_duplicate", "reason");

        ObjectNode canonFourItems =
                VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "materials": ["甲、乙、甲别名、乙别名等其他项。"],
                          "field": { "name": "清单" },
                          "items": [
                            { "index": 1, "quote": "甲" },
                            { "index": 2, "quote": "乙" },
                            { "index": 3, "quote": "甲别名" },
                            { "index": 4, "quote": "乙别名" }
                          ]
                        }
                        """));
        ObjectNode outBothIncompleteAndMultiDup =
                VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                        """
                        {
                          "reason": "既存在两组同指重复又遗漏项且明示等其他项",
                          "duplicate_groups": [[1, 3], [2, 4]],
                          "has_duplicate": true,
                          "explicit_more_quote": "等其他项",
                          "missing_items": [{ "description": "遗漏的丙项", "quote": "其他项" }],
                          "complete": false
                        }
                        """,
                        canonFourItems
                );
        assertThat(actualFieldNames(outBothIncompleteAndMultiDup))
                .containsExactly(
                        "complete",
                        "missing_items",
                        "explicit_more_quote",
                        "has_duplicate",
                        "duplicate_groups",
                        "reason"
                );

        // 单参无 canonicalInput 时不限制 maxIdx 上界，双参传入 3 项输入时 [[1, 4]] 精确被跨输入校验拦截
        assertThat(VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1,4]],\"reason\":\"同指重复\"}"
        ).path("duplicate_groups")).hasSize(1);

        // 10.8 单点输入反例矩阵（均抛 AiErrorCode.FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badCompIn : List.of(
                "[]",
                "{}",
                // 缺必填键 materials / field / items
                """
                {"field":{"name":"标签"},"items":[]}
                """,
                """
                {"materials":["标签：甲"],"items":[]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"}}
                """,
                // 含未知键 previous_problem
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[],
                 "previous_problem":{"kind":"重复","position":"inst/s1[r01]/tags","found_at":"列全核验","reason":"重复"}}
                """,
                // materials 为空数组或纯空白
                """
                {"materials":[],"field":{"name":"标签"},"items":[]}
                """,
                """
                {"materials":["   "],"field":{"name":"标签"},"items":[]}
                """,
                // field.name 或 field.description 含英文双引号
                """
                {"materials":["标签：甲"],"field":{"name":"含\\"双引号\\""},"items":[]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签","description":"含\\"双引号\\""},"items":[]}
                """,
                // items 非数组，或元素非对象 / 缺键 / 多键
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":{}}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":["甲"]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":1}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"quote":"甲"}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":1,"quote":"甲","extra":1}]}
                """,
                // items[*].index 从 0 开始、跳号 [1, 3]、重复 [1, 1]、布尔值 true、浮点数 1.0、字符串 "1"、超大整数
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":0,"quote":"甲"}]}
                """,
                """
                {"materials":["标签：甲、乙"],"field":{"name":"标签"},
                 "items":[{"index":1,"quote":"甲"},{"index":3,"quote":"乙"}]}
                """,
                """
                {"materials":["标签：甲、乙"],"field":{"name":"标签"},
                 "items":[{"index":1,"quote":"甲"},{"index":1,"quote":"乙"}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":true,"quote":"甲"}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":1.0,"quote":"甲"}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":"1","quote":"甲"}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":999999999999,"quote":"甲"}]}
                """,
                // items[*].quote 为空串、含 NUL、非字符串
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":1,"quote":""}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":1,"quote":"甲\\u0000乙"}]}
                """,
                """
                {"materials":["标签：甲"],"field":{"name":"标签"},"items":[{"index":1,"quote":123}]}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badCompIn);
            assertThatThrownBy(() -> VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法列全核验输入必须抛 FORMAT_VALUE_INVALID: " + badCompIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 10.9 单点输出与跨输入反例矩阵（均抛 AiErrorCode.AI_OUTPUT_INVALID）
        for (String badCompOutOnThreeItems : List.of(
                "",
                "{bad-json",
                "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"通过\"} trailing",
                "{\"complete\":true,\"complete\":true,\"has_duplicate\":false,\"reason\":\"通过\"}",
                "[]",
                "{}",
                // 缺必填键或含未知键
                "{\"has_duplicate\":false,\"reason\":\"通过\"}",
                "{\"complete\":true,\"reason\":\"通过\"}",
                "{\"complete\":true,\"has_duplicate\":false}",
                "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"通过\",\"extra\":1}",
                // 类型错误或 reason 含英文双引号 / 纯空白
                "{\"complete\":\"true\",\"has_duplicate\":false,\"reason\":\"通过\"}",
                "{\"complete\":true,\"has_duplicate\":0,\"reason\":\"通过\"}",
                "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"   \"}",
                "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"含\\\"双引号\\\"理由\"}",
                // complete: true 却携带 missing_items 或 explicit_more_quote
                "{\"complete\":true,\"missing_items\":[{\"description\":\"漏项\",\"quote\":\"网关\"}],\"has_duplicate\":false,\"reason\":\"冲突\"}",
                "{\"complete\":true,\"explicit_more_quote\":\"等其他模块\",\"has_duplicate\":false,\"reason\":\"冲突\"}",
                // complete: false 同时缺少 missing_items 与 explicit_more_quote，或 missing_items 为空数组 []
                "{\"complete\":false,\"has_duplicate\":false,\"reason\":\"未列全\"}",
                "{\"complete\":false,\"missing_items\":[],\"has_duplicate\":false,\"reason\":\"未列全\"}",
                // missing_items[0] 缺键、多键、description 含双引号、quote 为空串或含 NUL
                "{\"complete\":false,\"missing_items\":[{\"description\":\"漏项\"}],\"has_duplicate\":false,\"reason\":\"未列全\"}",
                "{\"complete\":false,\"missing_items\":[{\"description\":\"漏项\",\"quote\":\"网关\",\"extra\":1}],\"has_duplicate\":false,\"reason\":\"未列全\"}",
                "{\"complete\":false,\"missing_items\":[{\"description\":\"含\\\"双引号\\\"\",\"quote\":\"网关\"}],\"has_duplicate\":false,\"reason\":\"未列全\"}",
                "{\"complete\":false,\"missing_items\":[{\"description\":\"漏项\",\"quote\":\"\"}],\"has_duplicate\":false,\"reason\":\"未列全\"}",
                "{\"complete\":false,\"missing_items\":[{\"description\":\"漏项\",\"quote\":\"网\\u0000关\"}],\"has_duplicate\":false,\"reason\":\"未列全\"}",
                // explicit_more_quote 为空串或含 NUL
                "{\"complete\":false,\"explicit_more_quote\":\"\",\"has_duplicate\":false,\"reason\":\"未列全\"}",
                "{\"complete\":false,\"explicit_more_quote\":\"等\\u0000其他\",\"has_duplicate\":false,\"reason\":\"未列全\"}",
                // has_duplicate: false 却携带 duplicate_groups
                "{\"complete\":true,\"has_duplicate\":false,\"duplicate_groups\":[[1,3]],\"reason\":\"冲突\"}",
                // has_duplicate: true 缺 duplicate_groups 或为空数组 []
                "{\"complete\":true,\"has_duplicate\":true,\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[],\"reason\":\"重复\"}",
                // duplicate_groups 含单元素组 [1]、空组 []、非数组元素
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[1],\"reason\":\"重复\"}",
                // 组内非严格升序 [2, 1] 或相等 [1, 1]，或含 0 [0, 1]
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[2,1]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1,1]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[0,1]],\"reason\":\"重复\"}",
                // 跨组重复序号 [[1, 2], [2, 3]]
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1,2],[2,3]],\"reason\":\"重复\"}",
                // 组内含布尔值 [true, 2]、浮点数 [1.0, 2]、字符串 ["1", 2]、超大整数
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[true,2]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1.0,2]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[\"1\",2]],\"reason\":\"重复\"}",
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1,999999999999]],\"reason\":\"重复\"}",
                // 跨输入越界 index > items.size() (4 > 3)
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1,4]],\"reason\":\"重复\"}"
        )) {
            assertThatThrownBy(() -> VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                    badCompOutOnThreeItems,
                    canonThreeItems
            ))
                    .as("非法列全核验输出必须抛 AI_OUTPUT_INVALID: " + badCompOutOnThreeItems)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }

        // 输入 items 为 []（0 项，maxIdx == 0）时返回 has_duplicate: true 必须直接抛 AI_OUTPUT_INVALID
        assertThatThrownBy(() -> VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"complete\":true,\"has_duplicate\":true,\"duplicate_groups\":[[1,2]],\"reason\":\"空列表伪造重复\"}",
                canonZeroItems
        ))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
    }

    @Test
    void listItemsAndVerifyListCompletenessContractsExecuteClosedLoopThroughLayer6CapabilitiesAndAiStateExpectation()
            throws Exception {
        CaseRunner runner = CaseRunner.createDefault();

        // 1. AiStateSeeder 预置 r99 的带 candidate_sources "列项" 重试缓存，经第 6 层 ai.call_sequence 走通：
        //    ① r01 首次 "列项" 未命中写缓存 -> ② r01 "列全核验" 未命中写缓存 -> ③ r02 "列全核验" 命中缓存 ->
        //    ④ r01 重试 "列项" 去标识命中 r99 预置缓存 -> ⑤ r02 0 项 "列项" 与 0 项 "列全核验" 写缓存闭环
        JsonNode seqInput = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                      { "execution_id": "r02", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "列项",
                        "input": {
                          "materials": ["标签：后端、网关、后端。"],
                          "field": { "name": "模块标签", "description": "关联技术模块" },
                          "element_type": { "name": "文本" },
                          "previous_problem": {
                            "kind": "重复",
                            "position": "inst/s1[r99]/title",
                            "candidate_sources": ["src/d1/4~5", "src/d1/7~8", "src/d1/10~11"],
                            "found_at": "列全核验",
                            "reason": "第1项与第3项重复"
                          }
                        },
                        "output": {
                          "items": [
                            { "quote": "后端" },
                            { "quote": "网关" }
                          ]
                        }
                      }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "列项",
                        "match": { "field_name": "模块标签", "is_retry": false },
                        "times": 1,
                        "reply_json": {
                          "items": [
                            { "quote": "后端" },
                            { "quote": "网关" },
                            { "quote": "后端" }
                          ]
                        }
                      },
                      {
                        "call_kind": "列全核验",
                        "match": { "field_name": "模块标签" },
                        "times": 1,
                        "reply_json": {
                          "complete": true,
                          "has_duplicate": true,
                          "duplicate_groups": [[1, 3]],
                          "reason": "第1项与第3项重复"
                        }
                      },
                      {
                        "call_kind": "列项",
                        "match": { "field_name": "空标签", "is_retry": false },
                        "times": 1,
                        "reply_json": { "items": [] }
                      },
                      {
                        "call_kind": "列全核验",
                        "match": { "field_name": "空标签" },
                        "times": 1,
                        "reply_json": {
                          "complete": true,
                          "has_duplicate": false,
                          "reason": "原文确实未列出任何标签"
                        }
                      }
                    ]
                  },
                  "calls": [
                    {
                      "call_kind": "列项",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["标签：后端、网关、后端。"],
                        "field": { "name": "模块标签", "description": "关联技术模块" },
                        "element_type": { "name": "文本" }
                      }
                    },
                    {
                      "call_kind": "列全核验",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["标签：后端、网关、后端。"],
                        "field": { "name": "模块标签", "description": "关联技术模块" },
                        "items": [
                          { "index": 1, "quote": "后端" },
                          { "index": 2, "quote": "网关" },
                          { "index": 3, "quote": "后端" }
                        ]
                      }
                    },
                    {
                      "call_kind": "列全核验",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "materials": ["标签：后端、网关、后端。"],
                        "field": { "name": "模块标签", "description": "关联技术模块" },
                        "items": [
                          { "index": 1, "quote": "后端" },
                          { "index": 2, "quote": "网关" },
                          { "index": 3, "quote": "后端" }
                        ]
                      }
                    },
                    {
                      "call_kind": "列项",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["标签：后端、网关、后端。"],
                        "field": { "name": "模块标签", "description": "关联技术模块" },
                        "element_type": { "name": "文本" },
                        "previous_problem": {
                          "kind": "重复",
                          "position": "inst/s1[r01]/title",
                          "candidate_sources": ["src/d1/4~5", "src/d1/7~8", "src/d1/10~11"],
                          "found_at": "列全核验",
                          "reason": "第1项与第3项重复"
                        }
                      }
                    },
                    {
                      "call_kind": "列项",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "materials": ["全文无标签。"],
                        "field": { "name": "空标签" },
                        "element_type": { "name": "文本" }
                      }
                    },
                    {
                      "call_kind": "列全核验",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]/title",
                      "input": {
                        "materials": ["全文无标签。"],
                        "field": { "name": "空标签" },
                        "items": []
                      }
                    }
                  ]
                }
                """.formatted(DEMO_ENTRY_V1));

        CallContext seqCtx = DefaultCapabilities.registry().newCallContext();
        JsonNode seqActual = seqCtx.call(AiCapabilities.CALL_SEQUENCE, seqInput);
        assertThat(seqActual.has("ok")).isTrue();
        JsonNode seqResults = seqActual.path("ok").path("results");
        assertThat(seqResults).hasSize(6);
        assertThat(seqResults.get(0).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(0).path("output").path("items")).hasSize(3);
        assertThat(seqResults.get(1).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(1).path("output").path("has_duplicate").asBoolean()).isTrue();
        assertThat(seqResults.get(2).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(2).path("fingerprint").asText())
                .isEqualTo(seqResults.get(1).path("fingerprint").asText());
        assertThat(seqResults.get(3).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(3).path("output").path("items")).hasSize(2);
        assertThat(seqResults.get(4).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(4).path("output").path("items")).isEmpty();
        assertThat(seqResults.get(5).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(5).path("output").path("complete").asBoolean()).isTrue();
        assertThat(AiStateExpectation.forCapability(AiCapabilities.CALL_SEQUENCE)
                .verify(seqInput, seqActual, seqCtx.attachments()))
                .isEmpty();

        // 2. 第 6 层 ai.call 跨输入校验拦截："列全核验" duplicate_groups 序号越界（或 0 项输入返回 has_duplicate: true）
        //    -> 报 AI_OUTPUT_INVALID、记 FAILED 日志、ai_cache 零新增，且通过 CaseRunner (含 AiStateExpectation)
        for (String outOfBoundsBody : List.of(
                """
                {
                  "call_kind": "列全核验",
                  "input": {
                    "materials": ["标签：后端、网关。"],
                    "field": { "name": "标签" },
                    "items": [
                      { "index": 1, "quote": "后端" },
                      { "index": 2, "quote": "网关" }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "列全核验",
                        "reply_json": {
                          "complete": true,
                          "has_duplicate": true,
                          "duplicate_groups": [[1, 3]],
                          "reason": "越界序号3"
                        }
                      }
                    ]
                  }
                }
                """,
                """
                {
                  "call_kind": "列全核验",
                  "input": {
                    "materials": ["无标签。"],
                    "field": { "name": "标签" },
                    "items": []
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "列全核验",
                        "reply_json": {
                          "complete": true,
                          "has_duplicate": true,
                          "duplicate_groups": [[1, 2]],
                          "reason": "0项却返回重复"
                        }
                      }
                    ]
                  }
                }
                """
        )) {
            CaseGroupFile.CaseItem badCompCase = new CaseGroupFile.CaseItem(
                    "SYNTH-COMPLETENESS-DUP-OOB",
                    AiCapabilities.CALL,
                    List.of("SYNTH/completeness_dup_oob"),
                    "列全核验输出 duplicate_groups 跨输入越界时报 AI_OUTPUT_INVALID",
                    MAPPER.readTree(outOfBoundsBody),
                    MAPPER.readTree("{\"error\": \"AI_OUTPUT_INVALID\"}")
            );
            CaseRunner.CaseRunResult badCompRes = runner.runCase(badCompCase);
            assertThat(badCompRes.passed())
                    .as("列全核验跨输入越界反例必须通过含 AiStateExpectation 在内的 CaseRunner 校验: "
                            + badCompRes.failureReason())
                    .isTrue();
        }

        // 3. AiStateSeeder 预置非法 "列项" / "列全核验" ai_cache 均抛 StateRejectedException 并整单回滚
        for (String badCacheState : List.of(
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "列项",
                      "input": {
                        "materials": ["正文"],
                        "field": { "name": "标签" },
                        "element_type": { "name": "文本" },
                        "previous_problem": {
                          "kind": "重复",
                          "position": "inst/s1[r01]/tags",
                          "candidate_sources": [],
                          "found_at": "列全核验",
                          "reason": "空候选出处"
                        }
                      },
                      "output": { "items": [] }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "列全核验",
                      "input": {
                        "materials": ["正文"],
                        "field": { "name": "标签" },
                        "items": [{ "index": 1, "quote": "正文" }]
                      },
                      "output": {
                        "complete": true,
                        "has_duplicate": true,
                        "duplicate_groups": [[1, 2]],
                        "reason": "跨输入序号越界"
                      }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
            }
        }
    }

    // =========================================================================
    // 11. 步骤 5.5-1 新增："类型校验（自然语言）" 契约、跨输入槽位核对、去标识指纹与第 6 层闭环单测
    // =========================================================================

    @Test
    void typeCheckNlCallContractValidatesInputsCrossChecksInvolvedFieldsAgainstSentenceSlotsAndStripsBindingIds()
            throws Exception {
        assertThat(TypeCheckNlCallContract.INSTANCE.kind()).isEqualTo(AiCallKind.TYPE_CHECK_NL);
        assertThat(TypeCheckNlCallContract.INSTANCE.kind().label()).isEqualTo("类型校验（自然语言）");
        assertThat(TypeCheckNlCallContract.INSTANCE.kind().slug()).isEqualTo("type_check_nl");
        assertThat(TypeCheckNlCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 11.1 输入乱序规范化重排（含带双引号与片段嵌套槽位的 sentence、带双引号的 check_text、空数组 value:[] 与位置字符串数组）
        ObjectNode canonIn1 = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "bindings": [
                    {
                      "value": "inst/s1[r01]/pool[r02]",
                      "name": "主项",
                      "ref": "chosen"
                    },
                    {
                      "name": "下界",
                      "ref": "low",
                      "value": "500"
                    },
                    {
                      "value": [],
                      "ref": "notes",
                      "name": "标签列表"
                    },
                    {
                      "ref": "$boxes",
                      "value": ["inst/s1[r01]/boxes[r03]", "dyn/s1[r01]/ext", "条目\\"甲\\"值100[r01]"],
                      "name": "候选盒"
                    },
                    {
                      "value": "\\"核心盒\\"",
                      "ref": "$primary_box.label",
                      "name": "主盒.标签"
                    }
                  ],
                  "check_text": "\\"{chosen}\\" 与 {low} 及 {$boxes} 档位匹配",
                  "sentence": "池{pool}含\\"下界\\"{low}[上界{high} | 无上界]主项{chosen}[标签{notes} | 无标签]。"
                }
                """));
        assertThat(actualFieldNames(canonIn1))
                .containsExactly("sentence", "check_text", "bindings");
        JsonNode canonBindings1 = canonIn1.get("bindings");
        assertThat(canonBindings1).hasSize(5);
        for (JsonNode b : canonBindings1) {
            assertThat(actualFieldNames(b)).containsExactly("ref", "name", "value");
        }
        assertThat(canonBindings1.get(2).get("value").isArray()).isTrue();
        assertThat(canonBindings1.get(2).get("value")).isEmpty();

        // 11.2 去实例标识缓存指纹跨实例一致性（仅剥离合法 inst/ 与 dyn/ 位置中的 [id]，保留普通业务文本与句子原字）
        ObjectNode canonIn2 = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "sentence": "池{pool}含\\"下界\\"{low}[上界{high} | 无上界]主项{chosen}[标签{notes} | 无标签]。",
                  "check_text": "\\"{chosen}\\" 与 {low} 及 {$boxes} 档位匹配",
                  "bindings": [
                    { "ref": "chosen", "name": "主项", "value": "inst/s1[r88]/pool[r99]" },
                    { "ref": "low", "name": "下界", "value": "500" },
                    { "ref": "notes", "name": "标签列表", "value": [] },
                    {
                      "ref": "$boxes",
                      "name": "候选盒",
                      "value": ["inst/s1[r88]/boxes[r77]", "dyn/s1[r88]/ext", "条目\\"甲\\"值100[r01]"]
                    },
                    { "ref": "$primary_box.label", "name": "主盒.标签", "value": "\\"核心盒\\"" }
                  ]
                }
                """));
        ObjectNode stripped1 = TypeCheckNlCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonIn1);
        ObjectNode stripped2 = TypeCheckNlCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonIn2);
        assertThat(stripped1.path("bindings").get(0).path("value").asText())
                .isEqualTo("inst/s1[*]/pool[*]");
        assertThat(stripped1.path("bindings").get(3).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/boxes[*]");
        assertThat(stripped1.path("bindings").get(3).path("value").get(1).asText())
                .isEqualTo("dyn/s1[*]/ext");
        // 普通业务文本即使含有 [r01] 子串但整串不是合法位置，必须原字保留
        assertThat(stripped1.path("bindings").get(3).path("value").get(2).asText())
                .isEqualTo("条目\"甲\"值100[r01]");
        assertThat(CanonicalJsonPrinter.printJsonNode(stripped1))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(stripped2));
        String fp1 = AiCacheFingerprints.computeFingerprint(AiCallKind.TYPE_CHECK_NL, "v1", "fake-default", stripped1);
        String fp2 = AiCacheFingerprints.computeFingerprint(AiCallKind.TYPE_CHECK_NL, "v1", "fake-default", stripped2);
        assertThat(fp1).hasSize(64).isEqualTo(fp2);

        // 确认 stripInstanceIdsForFingerprint 不修改原输入对象
        assertThat(canonIn1.path("bindings").get(0).path("value").asText())
                .isEqualTo("inst/s1[r01]/pool[r02]");

        // 11.3 单点输入反例矩阵（均抛 AiErrorCode.FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badIn : List.of(
                "[]",
                "{}",
                "\"text\"",
                // 缺必填键或含多余键
                """
                {"check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理"}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}],"extra":1}
                """,
                // 外层属性为 null、{} 或空 bindings: []
                """
                {"sentence":null,"check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[]}
                """,
                // sentence 非字符串、空串、纯空白、含控制字符、句法错误、重复槽位、无槽位纯文本定义句
                """
                {"sentence":123,"check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"   \\u3000 ","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}\\n换行。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low未闭合。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}与重复{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}[重复{low} | 无]。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"没有任何字段槽位的纯文本定义句。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                // check_text 非字符串、空串、纯空白、含控制字符
                """
                {"sentence":"下界{low}。","check_text":true,"bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"   ","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"含控制字符\\u0007","bindings":[{"ref":"low","name":"下界","value":"100"}]}
                """,
                // bindings 非数组，或元素结构/键集合/null/{}/非法空数组错误
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":"not-array"}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[123]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100","extra":1}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":null}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":{}}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":[],"name":"下界","value":"100"}]}
                """,
                // bindings[*].ref 词法非法或数组内重复
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"1bad","name":"下界","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"$$cap","name":"上限","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"box..label","name":"标签","value":"甲"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界一","value":"100"},{"ref":"low","name":"下界二","value":"200"}]}
                """,
                // bindings[*].name 含英文双引号或纯空白，value 非法
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"含\\"双引号\\"","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"   ","value":"100"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"   "}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":"100\\n200"}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"low","name":"下界","value":100}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"notes","name":"列表","value":["100","   "]}]}
                """,
                """
                {"sentence":"下界{low}。","check_text":"合理","bindings":[{"ref":"notes","name":"列表","value":["100",200]}]}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badIn);
            assertThatThrownBy(() -> TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法类型校验（自然语言）输入必须抛 FORMAT_VALUE_INVALID: " + badIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 11.4 输出两分支规范化（乱序重排，且契约层原序保留 involved_fields，识别顶层与片段内全部槽位）
        ObjectNode canonYes = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"预算与主项档位完全匹配\",\"conclusion\":\"是\"}",
                canonIn1
        );
        assertThat(actualFieldNames(canonYes)).containsExactly("conclusion", "reason");
        assertThat(canonYes.get("conclusion").asText()).isEqualTo("是");
        assertThat(canonYes.get("reason").asText()).isEqualTo("预算与主项档位完全匹配");

        // conclusion == "否" 省略 evidence_quotes 分支（involved_fields 顺序 ["chosen", "high", "low"] 原样保留）
        ObjectNode canonNoWithoutQuotes = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"主项档位与下界冲突\",\"involved_fields\":[\"chosen\",\"high\",\"low\"],\"conclusion\":\"否\"}",
                canonIn1
        );
        assertThat(actualFieldNames(canonNoWithoutQuotes))
                .containsExactly("conclusion", "involved_fields", "reason");
        assertThat(canonNoWithoutQuotes.get("involved_fields"))
                .isEqualTo(MAPPER.readTree("[\"chosen\",\"high\",\"low\"]"));

        // conclusion == "否" 携带非空 evidence_quotes 分支
        ObjectNode canonNoWithQuotes = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"evidence_quotes\":[\"A档\",\"下界500\"],\"reason\":\"A档要求下界不超过300\",\"involved_fields\":[\"chosen\",\"low\"],\"conclusion\":\"否\"}",
                canonIn1
        );
        assertThat(actualFieldNames(canonNoWithQuotes))
                .containsExactly("conclusion", "involved_fields", "evidence_quotes", "reason");
        assertThat(canonNoWithQuotes.get("evidence_quotes"))
                .isEqualTo(MAPPER.readTree("[\"A档\",\"下界500\"]"));

        // 单参重载（canonicalInput == null）仅校验 involved_fields 标识符词法与去重
        ObjectNode canonNoSingleArg = TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"conclusion\":\"否\",\"involved_fields\":[\"any_valid_slot\"],\"reason\":\"单参校验通过\"}"
        );
        assertThat(actualFieldNames(canonNoSingleArg))
                .containsExactly("conclusion", "involved_fields", "reason");

        // 11.5 单点输出与跨输入槽位反例矩阵（均抛 AiErrorCode.AI_OUTPUT_INVALID）
        assertThatThrownBy(() -> TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(null, canonIn1))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        for (String badOut : List.of(
                "",
                "   ",
                "{bad-json",
                "```json\n{\"conclusion\":\"是\",\"reason\":\"带围栏\"}\n```",
                "{\"conclusion\":\"是\",\"reason\":\"尾随字符\"} trailing",
                "{\"conclusion\":\"是\",\"conclusion\":\"是\",\"reason\":\"重复键\"}",
                "[]",
                "{}",
                // conclusion 缺失、非字符串或取值不在 {"是", "否"}
                "{\"reason\":\"缺结论\"}",
                "{\"conclusion\":true,\"reason\":\"布尔结论\"}",
                "{\"conclusion\":\"成立\",\"reason\":\"错误枚举\"}",
                // conclusion == "是" 分支：缺 reason、带 involved_fields、带 evidence_quotes、带多余键、reason 含双引号或空白
                "{\"conclusion\":\"是\"}",
                "{\"conclusion\":\"是\",\"involved_fields\":[\"low\"],\"reason\":\"禁带涉及字段\"}",
                "{\"conclusion\":\"是\",\"evidence_quotes\":[\"原文\"],\"reason\":\"禁带引文\"}",
                "{\"conclusion\":\"是\",\"reason\":\"含多余键\",\"extra\":1}",
                "{\"conclusion\":\"是\",\"reason\":\"   \"}",
                "{\"conclusion\":\"是\",\"reason\":\"含\\\"双引号\\\"理由\"}",
                "{\"conclusion\":\"是\",\"reason\":\"含换行\\n理由\"}",
                // conclusion == "否" 分支：缺 involved_fields、缺 reason、带多余键
                "{\"conclusion\":\"否\",\"reason\":\"缺涉及字段\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"]}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"reason\":\"多余键\",\"extra\":1}",
                // involved_fields 为空数组 []、非数组、元素非标识符（含 $参数 或 a.b 路径）、重复元素、跨输入越出 sentence 槽位
                "{\"conclusion\":\"否\",\"involved_fields\":[],\"reason\":\"空涉及字段\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":\"low\",\"reason\":\"非数组\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[1],\"reason\":\"非字符串元素\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"1bad\"],\"reason\":\"非法标识符\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"$boxes\"],\"reason\":\"参数不能作为本实例涉及字段\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"box.amount\"],\"reason\":\"路径不能作为本实例涉及字段\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\",\"low\"],\"reason\":\"重复字段\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\",\"not_in_sentence\"],\"reason\":\"越出定义句槽位\"}",
                // evidence_quotes 为空数组 []、为 null、非数组、含空串或含 NUL
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"evidence_quotes\":[],\"reason\":\"空引文数组非法\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"evidence_quotes\":null,\"reason\":\"null引文非法\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"evidence_quotes\":\"原文\",\"reason\":\"非数组引文\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"evidence_quotes\":[\"\"],\"reason\":\"空串引文\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"evidence_quotes\":[\"原\\u0000文\"],\"reason\":\"含NUL引文\"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"evidence_quotes\":[123],\"reason\":\"非字符串引文\"}",
                // conclusion == "否" 分支 reason 含双引号或空白
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"reason\":\"   \"}",
                "{\"conclusion\":\"否\",\"involved_fields\":[\"low\"],\"reason\":\"含\\\"双引号\\\"理由\"}"
        )) {
            assertThatThrownBy(() -> TypeCheckNlCallContract.INSTANCE.validateAndCanonicalizeOutput(badOut, canonIn1))
                    .as("非法类型校验（自然语言）输出必须抛 AI_OUTPUT_INVALID: " + badOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void typeCheckNlCallContractExecutesClosedLoopThroughLayer6CapabilitiesAndAiStateExpectation()
            throws Exception {
        CaseRunner runner = CaseRunner.createDefault();

        // 1. AiStateSeeder 预置 r99 的 "类型校验（自然语言）" 缓存（bindings 含实例位置），经第 6 层 ai.call_sequence 走通：
        //    ① r01 首次判定 "是" 未命中写缓存 -> ② r02 同输入命中缓存 ->
        //    ③ r01 去实例标识命中 r99 预置的带引文 "否" 缓存 -> ④ r02 判定无引文 "否" 写 3 键输出缓存
        JsonNode seqInput = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                      { "execution_id": "r02", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                    ],
                    "ai_cache": [
                      {
                        "call_kind": "类型校验（自然语言）",
                        "input": {
                          "sentence": "池{pool}含下界{low}主项{chosen}。",
                          "check_text": "{chosen} 与 {low} 档位匹配",
                          "bindings": [
                            { "ref": "chosen", "name": "主项", "value": "inst/s1[r99]/pool[r98]" },
                            { "ref": "low", "name": "下界", "value": "500" }
                          ]
                        },
                        "output": {
                          "conclusion": "否",
                          "involved_fields": ["chosen", "low"],
                          "evidence_quotes": ["500"],
                          "reason": "主项档位与下界500冲突"
                        }
                      }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "类型校验（自然语言）",
                        "match": { "input_contains": "\\"value\\":\\"100\\"" },
                        "times": 1,
                        "reply_json": {
                          "reason": "档位与下界100完全匹配",
                          "conclusion": "是"
                        }
                      },
                      {
                        "call_kind": "类型校验（自然语言）",
                        "match": { "input_contains": "\\"value\\":\\"900\\"" },
                        "times": 1,
                        "reply_json": {
                          "reason": "下界900超出档位惯例",
                          "involved_fields": ["low"],
                          "conclusion": "否"
                        }
                      }
                    ]
                  },
                  "calls": [
                    {
                      "call_kind": "类型校验（自然语言）",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]",
                      "input": {
                        "sentence": "池{pool}含下界{low}主项{chosen}。",
                        "check_text": "{chosen} 与 {low} 档位匹配",
                        "bindings": [
                          { "ref": "chosen", "name": "主项", "value": "A档" },
                          { "ref": "low", "name": "下界", "value": "100" }
                        ]
                      }
                    },
                    {
                      "call_kind": "类型校验（自然语言）",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]",
                      "input": {
                        "bindings": [
                          { "value": "A档", "name": "主项", "ref": "chosen" },
                          { "value": "100", "name": "下界", "ref": "low" }
                        ],
                        "check_text": "{chosen} 与 {low} 档位匹配",
                        "sentence": "池{pool}含下界{low}主项{chosen}。"
                      }
                    },
                    {
                      "call_kind": "类型校验（自然语言）",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]",
                      "input": {
                        "sentence": "池{pool}含下界{low}主项{chosen}。",
                        "check_text": "{chosen} 与 {low} 档位匹配",
                        "bindings": [
                          { "ref": "chosen", "name": "主项", "value": "inst/s1[r01]/pool[r03]" },
                          { "ref": "low", "name": "下界", "value": "500" }
                        ]
                      }
                    },
                    {
                      "call_kind": "类型校验（自然语言）",
                      "execution_id": "r02",
                      "instance_position": "inst/s1[r02]",
                      "input": {
                        "sentence": "池{pool}含下界{low}主项{chosen}。",
                        "check_text": "{chosen} 与 {low} 档位匹配",
                        "bindings": [
                          { "ref": "chosen", "name": "主项", "value": "A档" },
                          { "ref": "low", "name": "下界", "value": "900" }
                        ]
                      }
                    }
                  ]
                }
                """.formatted(DEMO_ENTRY_V1));

        CallContext seqCtx = DefaultCapabilities.registry().newCallContext();
        JsonNode seqActual = seqCtx.call(AiCapabilities.CALL_SEQUENCE, seqInput);
        assertThat(seqActual.has("ok")).isTrue();
        JsonNode seqResults = seqActual.path("ok").path("results");
        assertThat(seqResults).hasSize(4);
        assertThat(seqResults.get(0).path("cache_hit").asBoolean()).isFalse();
        assertThat(actualFieldNames(seqResults.get(0).path("output")))
                .containsExactly("conclusion", "reason");
        assertThat(seqResults.get(1).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(1).path("fingerprint").asText())
                .isEqualTo(seqResults.get(0).path("fingerprint").asText());
        assertThat(seqResults.get(2).path("cache_hit").asBoolean()).isTrue();
        assertThat(actualFieldNames(seqResults.get(2).path("output")))
                .containsExactly("conclusion", "involved_fields", "evidence_quotes", "reason");
        assertThat(seqResults.get(3).path("cache_hit").asBoolean()).isFalse();
        assertThat(actualFieldNames(seqResults.get(3).path("output")))
                .containsExactly("conclusion", "involved_fields", "reason");
        assertThat(AiStateExpectation.forCapability(AiCapabilities.CALL_SEQUENCE)
                .verify(seqInput, seqActual, seqCtx.attachments()))
                .isEmpty();

        // 2. 第 6 层 ai.call 拦截：involved_fields 跨输入越出 sentence 槽位集合，或 evidence_quotes 为空数组 []
        //    -> 报 AI_OUTPUT_INVALID、记 FAILED 日志保留原始 reply、ai_cache 零新增，并通过 CaseRunner + AiStateExpectation
        for (String badOutputCallBody : List.of(
                """
                {
                  "call_kind": "类型校验（自然语言）",
                  "input": {
                    "sentence": "池{pool}含下界{low}。",
                    "check_text": "预算配置合理",
                    "bindings": [
                      { "ref": "low", "name": "下界", "value": "500" }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "类型校验（自然语言）",
                        "reply_json": {
                          "conclusion": "否",
                          "involved_fields": ["undeclared_slot"],
                          "reason": "引用了不在定义句中的字段"
                        }
                      }
                    ]
                  }
                }
                """,
                """
                {
                  "call_kind": "类型校验（自然语言）",
                  "input": {
                    "sentence": "池{pool}含下界{low}。",
                    "check_text": "预算配置合理",
                    "bindings": [
                      { "ref": "low", "name": "下界", "value": "500" }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "类型校验（自然语言）",
                        "reply_json": {
                          "conclusion": "否",
                          "involved_fields": ["low"],
                          "evidence_quotes": [],
                          "reason": "空引文数组非法"
                        }
                      }
                    ]
                  }
                }
                """
        )) {
            CaseGroupFile.CaseItem badCase = new CaseGroupFile.CaseItem(
                    "SYNTH-TYPE-CHECK-NL-BAD-OUT",
                    AiCapabilities.CALL,
                    List.of("SYNTH/type_check_nl_bad_out"),
                    "类型校验（自然语言）输出跨输入越界或空引文数组时报 AI_OUTPUT_INVALID",
                    MAPPER.readTree(badOutputCallBody),
                    MAPPER.readTree("{\"error\": \"AI_OUTPUT_INVALID\"}")
            );
            CaseRunner.CaseRunResult badRes = runner.runCase(badCase);
            assertThat(badRes.passed())
                    .as("类型校验（自然语言）输出违规反例必须通过含 AiStateExpectation 在内的 CaseRunner 校验: "
                            + badRes.failureReason())
                    .isTrue();
        }

        // 3. AiStateSeeder 预置非法 "类型校验（自然语言）" ai_cache（无槽位 sentence、空 bindings:[]、越界 involved_fields、空 evidence_quotes:[]）
        //    均抛 StateRejectedException 并整单原子回滚
        for (String badCacheState : List.of(
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "类型校验（自然语言）",
                      "input": {
                        "sentence": "无任何槽位纯文本句子。",
                        "check_text": "合理",
                        "bindings": [{ "ref": "low", "name": "下界", "value": "100" }]
                      },
                      "output": { "conclusion": "是", "reason": "通过" }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "类型校验（自然语言）",
                      "input": {
                        "sentence": "下界{low}。",
                        "check_text": "合理",
                        "bindings": []
                      },
                      "output": { "conclusion": "是", "reason": "通过" }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "类型校验（自然语言）",
                      "input": {
                        "sentence": "下界{low}。",
                        "check_text": "合理",
                        "bindings": [{ "ref": "low", "name": "下界", "value": "100" }]
                      },
                      "output": {
                        "conclusion": "否",
                        "involved_fields": ["other_field"],
                        "reason": "跨输入槽位越界"
                      }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "类型校验（自然语言）",
                      "input": {
                        "sentence": "下界{low}。",
                        "check_text": "合理",
                        "bindings": [{ "ref": "low", "name": "下界", "value": "100" }]
                      },
                      "output": {
                        "conclusion": "否",
                        "involved_fields": ["low"],
                        "evidence_quotes": [],
                        "reason": "空引文数组"
                      }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
            }
        }
    }

    // =========================================================================
    // 12. 步骤 5.6 新增："还原检查" 契约校验、跨输入字段成员核对与第 6 层闭环单测
    // =========================================================================

    @Test
    void verifyReconstructionCallContractValidatesInputsOutputsCrossChecksFieldIdentifiersAndPreservesFingerprint()
            throws Exception {
        assertThat(VerifyReconstructionCallContract.INSTANCE.kind())
                .isEqualTo(AiCallKind.VERIFY_RECONSTRUCTION);
        assertThat(VerifyReconstructionCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 12.1 输入正例：rendered_sentence 允许英文双引号，fields 允许空数组 []，非空时重排为 ["identifier", "name", "description"?]
        ObjectNode canonZeroFields =
                VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "fields": [],
                          "materials": ["固定口号：\\"天枢启航\\"。"],
                          "rendered_sentence": "固定口号：\\"天枢启航\\"。"
                        }
                        """));
        assertThat(actualFieldNames(canonZeroFields))
                .containsExactly("rendered_sentence", "materials", "fields");
        assertThat(canonZeroFields.get("fields")).isEmpty();

        ObjectNode canonTwoFields =
                VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                        {
                          "fields": [
                            { "description": "所属部门名称", "name": "部门", "identifier": "dept" },
                            { "name": "限额", "identifier": "cap" }
                          ],
                          "materials": ["研发部（代号\\"天枢\\"）配置人数2人，限额10人，另有大楼物业备注inst/s1[r01]/dept。"],
                          "rendered_sentence": "部门\\"研发部\\"配置人数2人。"
                        }
                        """));
        assertThat(actualFieldNames(canonTwoFields))
                .containsExactly("rendered_sentence", "materials", "fields");
        assertThat(actualFieldNames(canonTwoFields.path("fields").get(0)))
                .containsExactly("identifier", "name", "description");
        assertThat(actualFieldNames(canonTwoFields.path("fields").get(1)))
                .containsExactly("identifier", "name");

        // 去标识指纹深拷贝原样保留（即使素材或句子中含 inst/s1[r01]/dept 亦不做剥离）
        ObjectNode strippedTwoFields =
                VerifyReconstructionCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonTwoFields);
        assertThat(strippedTwoFields).isNotSameAs(canonTwoFields).isEqualTo(canonTwoFields);
        assertThat(CanonicalJsonPrinter.printJsonNode(strippedTwoFields))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(canonTwoFields));

        // 12.2 输出正例：顶层固定 ["covered", "omitted", "unassigned"]，三者均允许 []，子对象规范键序重排
        ObjectNode outAllEmpty = VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"unassigned\":[],\"omitted\":[],\"covered\":[]}",
                canonZeroFields
        );
        assertThat(actualFieldNames(outAllEmpty)).containsExactly("covered", "omitted", "unassigned");

        ObjectNode outRich = VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                """
                {
                  "unassigned": [
                    { "reason": "大楼物业备注不属于任何已声明字段", "quote": "另有大楼物业备注" }
                  ],
                  "omitted": [
                    { "reason": "限额10人未体现在生成句子中", "quote": "限额10人", "field": "cap" }
                  ],
                  "covered": [
                    { "quote": "研发部", "field": "dept" },
                    { "field": "dept" }
                  ]
                }
                """,
                canonTwoFields
        );
        assertThat(actualFieldNames(outRich)).containsExactly("covered", "omitted", "unassigned");
        assertThat(actualFieldNames(outRich.path("covered").get(0))).containsExactly("field", "quote");
        assertThat(actualFieldNames(outRich.path("covered").get(1))).containsExactly("field");
        assertThat(actualFieldNames(outRich.path("omitted").get(0))).containsExactly("field", "quote", "reason");
        assertThat(actualFieldNames(outRich.path("unassigned").get(0))).containsExactly("quote", "reason");

        // 单参无 canonicalInput 时仅校验字段标识符词法，双参传入时拦截越出 fields[*].identifier 的字段
        assertThat(VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"covered\":[{\"field\":\"other_fid\"}],\"omitted\":[],\"unassigned\":[]}"
        ).path("covered")).hasSize(1);

        // 12.3 输入反例矩阵（均抛 AiErrorCode.FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badIn : List.of(
                "[]",
                "{}",
                // 缺必填键
                "{\"materials\":[\"正文\"],\"fields\":[]}",
                "{\"rendered_sentence\":\"句子。\",\"fields\":[]}",
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"正文\"]}",
                // 多余未知键
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"正文\"],\"fields\":[],\"extra\":1}",
                // rendered_sentence 纯空白或含换行控制字符
                "{\"rendered_sentence\":\"   \",\"materials\":[\"正文\"],\"fields\":[]}",
                "{\"rendered_sentence\":\"第一行\\n第二行\",\"materials\":[\"正文\"],\"fields\":[]}",
                // materials 为空数组或含纯空白元素
                "{\"rendered_sentence\":\"句子。\",\"materials\":[],\"fields\":[]}",
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"   \"],\"fields\":[]}",
                // fields 含非法 identifier、重复 identifier 或含英文双引号的 name / description
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"正文\"],\"fields\":[{\"identifier\":\"BadId\",\"name\":\"字段\"}]}",
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"正文\"],\"fields\":[{\"identifier\":\"dept\",\"name\":\"部门一\"},{\"identifier\":\"dept\",\"name\":\"部门二\"}]}",
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"正文\"],\"fields\":[{\"identifier\":\"dept\",\"name\":\"含\\\"双引号\\\"\"}]}",
                "{\"rendered_sentence\":\"句子。\",\"materials\":[\"正文\"],\"fields\":[{\"identifier\":\"dept\",\"name\":\"部门\",\"description\":\"含\\\"双引号\\\"\"}]}"
        )) {
            JsonNode parsedBad = MAPPER.readTree(badIn);
            assertThatThrownBy(() -> VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法还原检查输入必须抛 FORMAT_VALUE_INVALID: " + badIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 12.4 输出反例矩阵（均抛 AiErrorCode.AI_OUTPUT_INVALID）
        for (String badOut : List.of(
                "{bad-json",
                "[]",
                "{}",
                // 缺必填键或含多余键
                "{\"covered\":[],\"omitted\":[]}",
                "{\"covered\":[],\"omitted\":[],\"unassigned\":[],\"extra\":1}",
                // covered[*].field 或 omitted[*].field 不属于输入 fields[*].identifier
                "{\"covered\":[{\"field\":\"ghost\"}],\"omitted\":[],\"unassigned\":[]}",
                "{\"covered\":[],\"omitted\":[{\"field\":\"ghost\",\"quote\":\"片段\",\"reason\":\"遗漏\"}],\"unassigned\":[]}",
                // quote 为空字符串或含 NUL
                "{\"covered\":[{\"field\":\"dept\",\"quote\":\"\"}],\"omitted\":[],\"unassigned\":[]}",
                "{\"covered\":[],\"omitted\":[{\"field\":\"cap\",\"quote\":\"甲\\u0000乙\",\"reason\":\"遗漏\"}],\"unassigned\":[]}",
                // reason 含英文双引号或空白
                "{\"covered\":[],\"omitted\":[{\"field\":\"cap\",\"quote\":\"限额\",\"reason\":\"含\\\"引号\\\"\"}],\"unassigned\":[]}",
                "{\"covered\":[],\"omitted\":[],\"unassigned\":[{\"quote\":\"备注\",\"reason\":\"含\\\"引号\\\"\"}]}"
        )) {
            assertThatThrownBy(() -> VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                    badOut,
                    canonTwoFields
            ))
                    .as("非法还原检查输出必须抛 AI_OUTPUT_INVALID: " + badOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
        // 当输入 fields 为 [] 时，covered 非空必因跨输入成员校验失败报 AI_OUTPUT_INVALID
        assertThatThrownBy(() -> VerifyReconstructionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"covered\":[{\"field\":\"dept\"}],\"omitted\":[],\"unassigned\":[]}",
                canonZeroFields
        ))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
    }

    @Test
    void verifyReconstructionContractExecutesClosedLoopThroughLayer6CapabilitiesAndAiStateSeederExpectation()
            throws Exception {
        CaseRunner runner = CaseRunner.createDefault();

        // 1. ai.call_sequence：首次未命中写缓存 -> 第二次跨实例同输入命中缓存
        JsonNode seqInput = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                    ]
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "还原检查",
                        "times": 1,
                        "reply_json": {
                          "covered": [{ "field": "title", "quote": "架构评审" }],
                          "omitted": [],
                          "unassigned": []
                        }
                      }
                    ]
                  },
                  "calls": [
                    {
                      "call_kind": "还原检查",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]",
                      "input": {
                        "rendered_sentence": "标题架构评审。",
                        "materials": ["标题：架构评审。"],
                        "fields": [{ "identifier": "title", "name": "标题" }]
                      }
                    },
                    {
                      "call_kind": "还原检查",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r02]",
                      "input": {
                        "rendered_sentence": "标题架构评审。",
                        "materials": ["标题：架构评审。"],
                        "fields": [{ "identifier": "title", "name": "标题" }]
                      }
                    }
                  ]
                }
                """.formatted(DEMO_ENTRY_V1));
        CallContext seqCtx = DefaultCapabilities.registry().newCallContext();
        JsonNode seqActual = seqCtx.call(AiCapabilities.CALL_SEQUENCE, seqInput);
        assertThat(seqActual.has("ok")).isTrue();
        JsonNode seqResults = seqActual.path("ok").path("results");
        assertThat(seqResults).hasSize(2);
        assertThat(seqResults.get(0).path("cache_hit").asBoolean()).isFalse();
        assertThat(seqResults.get(1).path("cache_hit").asBoolean()).isTrue();
        assertThat(seqResults.get(1).path("fingerprint").asText())
                .isEqualTo(seqResults.get(0).path("fingerprint").asText());
        assertThat(AiStateExpectation.forCapability(AiCapabilities.CALL_SEQUENCE)
                .verify(seqInput, seqActual, seqCtx.attachments()))
                .isEmpty();

        // 2. ai.call 拦截 omitted[*].field 跨输入越出 fields[*].identifier -> AI_OUTPUT_INVALID
        CaseGroupFile.CaseItem badOutCase = new CaseGroupFile.CaseItem(
                "SYNTH-VERIFY-RECON-BAD-OUT",
                AiCapabilities.CALL,
                List.of("SYNTH/verify_recon_bad_out"),
                "还原检查输出 omitted 字段不在输入 fields 中时报 AI_OUTPUT_INVALID",
                MAPPER.readTree("""
                        {
                          "call_kind": "还原检查",
                          "input": {
                            "rendered_sentence": "标题架构评审。",
                            "materials": ["标题：架构评审，备注：加急。"],
                            "fields": [{ "identifier": "title", "name": "标题" }]
                          },
                          "fake_ai": {
                            "format": "baton-fake-ai/1",
                            "steps": [
                              {
                                "call_kind": "还原检查",
                                "reply_json": {
                                  "covered": [{ "field": "title" }],
                                  "omitted": [{ "field": "undeclared", "quote": "加急", "reason": "遗漏未声明字段" }],
                                  "unassigned": []
                                }
                              }
                            ]
                          }
                        }
                        """),
                MAPPER.readTree("{\"error\": \"AI_OUTPUT_INVALID\"}")
        );
        CaseRunner.CaseRunResult badRes = runner.runCase(badOutCase);
        assertThat(badRes.passed())
                .as("还原检查跨输入越界反例必须通过含 AiStateExpectation 在内的 CaseRunner 校验: " + badRes.failureReason())
                .isTrue();

        // 3. AiStateSeeder 预置非法 "还原检查" ai_cache（重复 identifier 或跨输入越界 omitted.field）抛 StateRejectedException 并回滚
        for (String badCacheState : List.of(
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "还原检查",
                      "input": {
                        "rendered_sentence": "句子。",
                        "materials": ["素材。"],
                        "fields": [
                          { "identifier": "dept", "name": "部门一" },
                          { "identifier": "dept", "name": "部门二" }
                        ]
                      },
                      "output": { "covered": [], "omitted": [], "unassigned": [] }
                    }
                  ]
                }
                """,
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "还原检查",
                      "input": {
                        "rendered_sentence": "句子。",
                        "materials": ["素材。"],
                        "fields": [{ "identifier": "dept", "name": "部门" }]
                      },
                      "output": {
                        "covered": [],
                        "omitted": [{ "field": "cap", "quote": "素材", "reason": "越出输入字段集合" }],
                        "unassigned": []
                      }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
            }
        }
    }

    // =========================================================================
    // 13. 步骤 6.1a 新增："回查核验（归属）"、"推断" 与 "推断核验" 契约、指纹剥离与第 6 层闭环单测
    // =========================================================================

    @Test
    void verifyLookbackAttributionCallContractValidatesInputsOutputsAndStripsFieldValuePositionIds()
            throws Exception {
        assertThat(VerifyLookbackAttributionCallContract.INSTANCE.kind())
                .isEqualTo(AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION);
        assertThat(VerifyLookbackAttributionCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 13.1 正例：空 filled_fields 与空 sibling_items 合法，打乱键序重排为 ["filled_fields", "candidate_quote", "sibling_items"]
        ObjectNode canonEmpty = VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "sibling_items": [],
                          "candidate_quote": "是否会员：是",
                          "filled_fields": []
                        }
                        """)
        );
        assertThat(actualFieldNames(canonEmpty))
                .containsExactly("filled_fields", "candidate_quote", "sibling_items");

        // 正例：不同兄弟项之间允许同名字段，兄弟项允许空 fields: []，value 支持字符串与字符串数组（含 []）
        ObjectNode canonInstA = VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "candidate_quote": "计划2026-09-15完成",
                          "filled_fields": [
                            { "value": "inst/s1[r01]/projects[r02]/team[r03]/members[r04]", "name": "执行人" },
                            { "value": [], "name": "标签" }
                          ],
                          "sibling_items": [
                            {
                              "fields": [
                                { "name": "姓名", "value": "张三" },
                                { "name": "协助人", "value": ["inst/s1[r01]/projects[r02]/team[r03]/members[r04]"] }
                              ]
                            },
                            {
                              "fields": [
                                { "name": "姓名", "value": "李四" }
                              ]
                            },
                            {
                              "fields": []
                            }
                          ]
                        }
                        """)
        );
        ObjectNode canonInstB = VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "filled_fields": [
                            { "name": "执行人", "value": "inst/s1[r81]/projects[r82]/team[r83]/members[r84]" },
                            { "name": "标签", "value": [] }
                          ],
                          "candidate_quote": "计划2026-09-15完成",
                          "sibling_items": [
                            {
                              "fields": [
                                { "name": "姓名", "value": "张三" },
                                { "name": "协助人", "value": ["inst/s1[r81]/projects[r82]/team[r83]/members[r84]"] }
                              ]
                            },
                            {
                              "fields": [
                                { "name": "姓名", "value": "李四" }
                              ]
                            },
                            {
                              "fields": []
                            }
                          ]
                        }
                        """)
        );
        assertThat(actualFieldNames(canonInstA))
                .containsExactly("filled_fields", "candidate_quote", "sibling_items");
        assertThat(actualFieldNames(canonInstA.path("filled_fields").get(0)))
                .containsExactly("name", "value");

        // 去标识指纹跨实例一致
        ObjectNode strippedA = VerifyLookbackAttributionCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonInstA);
        ObjectNode strippedB = VerifyLookbackAttributionCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonInstB);
        assertThat(strippedA.path("filled_fields").get(0).path("value").asText())
                .isEqualTo("inst/s1[*]/projects[*]/team[*]/members[*]");
        assertThat(strippedA.path("sibling_items").get(0).path("fields").get(1).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/projects[*]/team[*]/members[*]");
        assertThat(AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION, "v1", "fake-default", strippedA
        )).isEqualTo(AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_LOOKBACK_ATTRIBUTION, "v1", "fake-default", strippedB
        ));

        // 13.2 输入反例矩阵（均抛 FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badIn : List.of(
                "[]",
                "{}",
                "{\"candidate_quote\":\"片段\",\"sibling_items\":[]}",
                "{\"filled_fields\":[],\"sibling_items\":[]}",
                "{\"filled_fields\":[],\"candidate_quote\":\"片段\"}",
                "{\"filled_fields\":[],\"candidate_quote\":\"片段\",\"sibling_items\":[],\"extra\":1}",
                "{\"filled_fields\":null,\"candidate_quote\":\"片段\",\"sibling_items\":[]}",
                "{\"filled_fields\":[],\"candidate_quote\":\"\",\"sibling_items\":[]}",
                "{\"filled_fields\":[],\"candidate_quote\":\"含\\u0000片段\",\"sibling_items\":[]}",
                // filled_fields 同数组内重名
                "{\"filled_fields\":[{\"name\":\"姓名\",\"value\":\"甲\"},{\"name\":\"姓名\",\"value\":\"乙\"}],\"candidate_quote\":\"片段\",\"sibling_items\":[]}",
                // 同一兄弟项 fields 内重名
                "{\"filled_fields\":[],\"candidate_quote\":\"片段\",\"sibling_items\":[{\"fields\":[{\"name\":\"姓名\",\"value\":\"甲\"},{\"name\":\"姓名\",\"value\":\"乙\"}]}]}",
                // name 含英文双引号或空白，value 为空串或含换行，sibling_items 项含多余键或空对象
                "{\"filled_fields\":[{\"name\":\"含\\\"引号\\\"\",\"value\":\"甲\"}],\"candidate_quote\":\"片段\",\"sibling_items\":[]}",
                "{\"filled_fields\":[{\"name\":\"姓名\",\"value\":\"   \"}],\"candidate_quote\":\"片段\",\"sibling_items\":[]}",
                "{\"filled_fields\":[{\"name\":\"姓名\",\"value\":[\"合法\",\"\\n\"]}],\"candidate_quote\":\"片段\",\"sibling_items\":[]}",
                "{\"filled_fields\":[],\"candidate_quote\":\"片段\",\"sibling_items\":[{}]}",
                "{\"filled_fields\":[],\"candidate_quote\":\"片段\",\"sibling_items\":[{\"fields\":[],\"extra\":1}]}"
        )) {
            JsonNode parsedBad = MAPPER.readTree(badIn);
            assertThatThrownBy(() ->
                    VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad)
            )
                    .as("非法回查归属核验输入必须抛 FORMAT_VALUE_INVALID: " + badIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 13.3 输出正反例矩阵：不论 conclusion 为 "是" 或 "否"，均精确为 ["conclusion", "reason"]，reason 禁含英文双引号
        ObjectNode outYes = VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"片段确属本项\",\"conclusion\":\"是\"}",
                canonInstA
        );
        assertThat(actualFieldNames(outYes)).containsExactly("conclusion", "reason");
        assertThat(outYes.get("conclusion").asText()).isEqualTo("是");

        ObjectNode outNo = VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"conclusion\":\"否\",\"reason\":\"片段归属兄弟项\"}"
        );
        assertThat(actualFieldNames(outNo)).containsExactly("conclusion", "reason");
        assertThat(outNo.get("conclusion").asText()).isEqualTo("否");

        for (String badOut : List.of(
                "{bad-json",
                "[]",
                "{}",
                "{\"conclusion\":\"是\"}",
                "{\"conclusion\":\"否\"}",
                "{\"conclusion\":\"不确定\",\"reason\":\"无法判断\"}",
                "{\"conclusion\":true,\"reason\":\"类型错误\"}",
                "{\"conclusion\":\"是\",\"reason\":\"含\\\"英文双引号\\\"的理由\"}",
                "{\"conclusion\":\"是\",\"reason\":\"   \"}",
                "{\"conclusion\":\"是\",\"reason\":\"第一行\\n第二行\"}",
                "{\"conclusion\":\"是\",\"reason\":\"合法理由\",\"extra\":1}"
        )) {
            assertThatThrownBy(() ->
                    VerifyLookbackAttributionCallContract.INSTANCE.validateAndCanonicalizeOutput(badOut, canonInstA)
            )
                    .as("非法回查归属核验输出必须抛 AI_OUTPUT_INVALID: " + badOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void inferCallContractValidatesDualFormInputsCrossChecksOutputsAndStripsOptionAndFieldIds() throws Exception {
        assertThat(InferCallContract.INSTANCE.kind()).isEqualTo(AiCallKind.INFER);
        assertThat(InferCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 13.4 抽取式输入正例（含值类型约束 options/min_value/max_value，打乱键序重排）
        ObjectNode canonExtractInfer = InferCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "prior_fields": [
                    { "value": "2026-06-10", "name": "开始" }
                  ],
                  "params": [
                    { "value": "inst/s1[r01]/owner", "name": "上游单据" }
                  ],
                  "field": {
                    "type": {
                      "max_value": "2027-12-31",
                      "min_value": "2026-01-01",
                      "base": "def/core/time_point"
                    },
                    "description": "结束时间",
                    "name": "结束"
                  },
                  "materials": ["架构评审会定于2026-06-10举行，议程半天，当日闭会。"]
                }
                """));
        assertThat(actualFieldNames(canonExtractInfer))
                .containsExactly("materials", "field", "params", "prior_fields");
        assertThat(actualFieldNames(canonExtractInfer.get("field")))
                .containsExactly("name", "description", "type");
        assertThat(actualFieldNames(canonExtractInfer.path("field").path("type")))
                .containsExactly("base", "min_value", "max_value");

        ObjectNode canonExtractWithEnum = InferCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["评审等级按甲乙丙评定。"],
                  "field": {
                    "name": "等级",
                    "description": "评审等级",
                    "type": {
                      "base": "def/core/text",
                      "options": ["甲", "乙", "丙"],
                      "options_ordered": true
                    }
                  },
                  "params": [],
                  "prior_fields": []
                }
                """));
        assertThat(actualFieldNames(canonExtractWithEnum.path("field").path("type")))
                .containsExactly("base", "options", "options_ordered");

        // 13.5 选择式输入正例（值枚举字符串数组与引用 {key,label} 对象数组）及去标识指纹跨实例一致
        ObjectNode canonSelectStrOpts = InferCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "options": ["不可商量", "可商量"],
                  "prior_fields": [{ "name": "内容", "value": "严禁触碰正式库数据" }],
                  "params": [],
                  "field": { "description": "限制能否商量", "name": "性质" },
                  "materials": ["此为安全生产红线，绝无通融余地。"]
                }
                """));
        assertThat(actualFieldNames(canonSelectStrOpts))
                .containsExactly("materials", "field", "options", "params", "prior_fields");

        ObjectNode canonSelectRefA = InferCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["天枢组仅有一名资深架构师沈括，全组研发事务均由其统筹拍板。"],
                  "field": { "name": "负责人", "description": "团队负责人" },
                  "options": [
                    { "label": "inst/s1[r05]/members[r06]", "key": "1" }
                  ],
                  "params": [{ "name": "候选池", "value": ["inst/s1[r05]/members[r06]"] }],
                  "prior_fields": [{ "name": "成员", "value": ["inst/s1[r05]/members[r06]"] }]
                }
                """));
        ObjectNode canonSelectRefB = InferCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "materials": ["天枢组仅有一名资深架构师沈括，全组研发事务均由其统筹拍板。"],
                  "field": { "name": "负责人", "description": "团队负责人" },
                  "options": [
                    { "key": "1", "label": "inst/s1[r90]/members[r91]" }
                  ],
                  "params": [{ "name": "候选池", "value": ["inst/s1[r90]/members[r91]"] }],
                  "prior_fields": [{ "name": "成员", "value": ["inst/s1[r90]/members[r91]"] }]
                }
                """));
        ObjectNode strippedRefA = InferCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonSelectRefA);
        ObjectNode strippedRefB = InferCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonSelectRefB);
        assertThat(strippedRefA.path("options").get(0).path("label").asText())
                .isEqualTo("inst/s1[*]/members[*]");
        assertThat(strippedRefA.path("params").get(0).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/members[*]");
        assertThat(strippedRefA.path("prior_fields").get(0).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/members[*]");
        assertThat(AiCacheFingerprints.computeFingerprint(AiCallKind.INFER, "v1", "fake-default", strippedRefA))
                .isEqualTo(AiCacheFingerprints.computeFingerprint(AiCallKind.INFER, "v1", "fake-default", strippedRefB));

        // 13.6 输入反例矩阵（含 materials 纯空白字符串 ["   "] / ["\n\t"] 及 params 与 prior_fields 跨数组重名）
        assertThatThrownBy(() -> InferCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badIn : List.of(
                "[]",
                "{}",
                // materials 为空数组、空串、纯空白字符串或含 NUL
                "{\"materials\":[],\"field\":{\"name\":\"结束\",\"description\":\"结束时间\",\"type\":{\"base\":\"def/core/time_point\"}},\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"\"],\"field\":{\"name\":\"结束\",\"description\":\"结束时间\",\"type\":{\"base\":\"def/core/time_point\"}},\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"   \"],\"field\":{\"name\":\"结束\",\"description\":\"结束时间\",\"type\":{\"base\":\"def/core/time_point\"}},\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"\\n\\t\"],\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"options\":[\"是\",\"否\"],\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"含\\u0000正文\"],\"field\":{\"name\":\"结束\",\"description\":\"结束时间\",\"type\":{\"base\":\"def/core/time_point\"}},\"params\":[],\"prior_fields\":[]}",
                // params 与 prior_fields 各自内部重名或跨数组同名（抽取式与选择式均禁止）
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"计划完成\",\"description\":\"计划完成的日期\",\"type\":{\"base\":\"def/core/time_point\"}},\"params\":[{\"name\":\"截止时间\",\"value\":\"2026-10-31\"}],\"prior_fields\":[{\"name\":\"截止时间\",\"value\":\"2026-10-20\"}]}",
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\"},\"options\":[\"甲\",\"乙\"],\"params\":[{\"name\":\"重名项\",\"value\":\"1\"}],\"prior_fields\":[{\"name\":\"重名项\",\"value\":\"2\"}]}",
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\"},\"options\":[\"甲\",\"乙\"],\"params\":[{\"name\":\"参数甲\",\"value\":\"1\"},{\"name\":\"参数甲\",\"value\":\"2\"}],\"prior_fields\":[]}",
                // 选择式 field 误带 type 或 options 为空/重复，抽取式 field 缺 type，或携带不允许的 previous_problem
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\",\"type\":{\"base\":\"def/core/text\"}},\"options\":[\"甲\",\"乙\"],\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\"},\"options\":[],\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\"},\"options\":[\"甲\",\"甲\"],\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\"},\"params\":[],\"prior_fields\":[]}",
                "{\"materials\":[\"正文\"],\"field\":{\"name\":\"性质\",\"description\":\"描述\",\"type\":{\"base\":\"def/core/text\"}},\"params\":[],\"prior_fields\":[],\"previous_problem\":{\"kind\":\"缺失\",\"position\":\"inst/s1[r01]/f\",\"found_at\":\"抽取查找\",\"reason\":\"未找到\"}}"
        )) {
            JsonNode parsedBad = MAPPER.readTree(badIn);
            assertThatThrownBy(() -> InferCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法推断输入必须抛 FORMAT_VALUE_INVALID: " + badIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 13.7 输出正例：found=false、抽取式 found=true（含英文双引号 reasoning 与空 basis_fields: []）、选择式 found=true
        ObjectNode outNotFound = InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"result\":\"没有\",\"found\":false}",
                canonExtractInfer
        );
        assertThat(actualFieldNames(outNotFound)).containsExactly("found", "result");

        ObjectNode outExtractFound = InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                """
                {
                  "reasoning": "原文明确记载\\"当日闭会\\"，结合开始时间可推出结束时间",
                  "evidence_quotes": ["定于2026-06-10举行", "当日闭会"],
                  "basis_fields": ["开始", "上游单据"],
                  "value": "2026-06-10",
                  "found": true
                }
                """,
                canonExtractInfer
        );
        assertThat(actualFieldNames(outExtractFound))
                .containsExactly("found", "value", "basis_fields", "evidence_quotes", "reasoning");

        ObjectNode outSelectFound = InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                """
                {
                  "found": true,
                  "selected": "1",
                  "basis_fields": [],
                  "evidence_quotes": ["全组研发事务均由其统筹拍板"],
                  "reasoning": "唯一成员统筹全组事务"
                }
                """,
                canonSelectRefA
        );
        assertThat(actualFieldNames(outSelectFound))
                .containsExactly("found", "selected", "basis_fields", "evidence_quotes", "reasoning");

        // 无 canonicalInput 单参调用自动按 selected / value 分流
        assertThat(actualFieldNames(InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"甲\",\"basis_fields\":[\"任一字段\"],\"evidence_quotes\":[\"引文\"],\"reasoning\":\"理由\"}"
        ))).containsExactly("found", "selected", "basis_fields", "evidence_quotes", "reasoning");

        // 13.8 输出反例矩阵（均抛 AI_OUTPUT_INVALID）
        for (String badExtractOut : List.of(
                "{bad-json",
                "[]",
                "{}",
                "{\"found\":\"yes\"}",
                "{\"found\":false,\"result\":\"未找到\"}",
                "{\"found\":false,\"result\":\"没有\",\"reasoning\":\"多余键\"}",
                // 抽取式误用 selected
                "{\"found\":true,\"selected\":\"2026-06-10\",\"basis_fields\":[],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                // basis_fields 越出 params ∪ prior_fields、重复或含双引号
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"未声明字段\"],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"开始\",\"开始\"],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"含\\\"引号\\\"\"],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                // evidence_quotes 为空数组 [] 或元素为空串
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"开始\"],\"evidence_quotes\":[],\"reasoning\":\"理由\"}",
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"开始\"],\"evidence_quotes\":[\"\"],\"reasoning\":\"理由\"}",
                // reasoning 为空白或含换行控制字符
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"开始\"],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"   \"}",
                "{\"found\":true,\"value\":\"2026-06-10\",\"basis_fields\":[\"开始\"],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"第一行\\n第二行\"}"
        )) {
            assertThatThrownBy(() ->
                    InferCallContract.INSTANCE.validateAndCanonicalizeOutput(badExtractOut, canonExtractInfer)
            )
                    .as("非法推断（抽取式）输出必须抛 AI_OUTPUT_INVALID: " + badExtractOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }

        // 选择式 selected 越出 options（字符串数组与对象 key 数组）或误用 value 均报 AI_OUTPUT_INVALID
        assertThatThrownBy(() -> InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"视情况商量\",\"basis_fields\":[\"内容\"],\"evidence_quotes\":[\"绝无通融余地\"],\"reasoning\":\"理由\"}",
                canonSelectStrOpts
        ))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        assertThatThrownBy(() -> InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"selected\":\"2\",\"basis_fields\":[],\"evidence_quotes\":[\"统筹拍板\"],\"reasoning\":\"理由\"}",
                canonSelectRefA
        ))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        assertThatThrownBy(() -> InferCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"found\":true,\"value\":\"1\",\"basis_fields\":[],\"evidence_quotes\":[\"统筹拍板\"],\"reasoning\":\"理由\"}",
                canonSelectRefA
        ))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
    }

    @Test
    void verifyInferenceCallContractValidatesInputsOutputsAndStripsInferredAndBasisPositionIds() throws Exception {
        assertThat(VerifyInferenceCallContract.INSTANCE.kind()).isEqualTo(AiCallKind.VERIFY_INFERENCE);
        assertThat(VerifyInferenceCallContract.INSTANCE.defaultPromptVersion()).isEqualTo("v1");

        // 13.9 正例：空 basis_fields: [] 合法，打乱键序规范重排为 ["field", "inferred_value", "basis_fields", "evidence_quotes", "reasoning"]
        ObjectNode canonEmptyBasis = VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "reasoning": "原文提到\\"当日闭会\\"即可推出",
                  "evidence_quotes": ["当日闭会"],
                  "basis_fields": [],
                  "inferred_value": "\\"开工\\" 前 3 天",
                  "field": { "description": "提醒时间", "name": "提醒" }
                }
                """));
        assertThat(actualFieldNames(canonEmptyBasis))
                .containsExactly("field", "inferred_value", "basis_fields", "evidence_quotes", "reasoning");

        // 正例：inferred_value 与 basis_fields[*].value 含引用实例位置时去标识指纹跨实例一致
        ObjectNode canonRefVerifyA = VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "负责人", "description": "团队负责人" },
                  "inferred_value": "inst/s1[r05]/members[r06]",
                  "basis_fields": [
                    { "name": "成员", "value": ["inst/s1[r05]/members[r06]"] }
                  ],
                  "evidence_quotes": ["全组研发事务均由其统筹拍板"],
                  "reasoning": "唯一核心成员统筹全组研发事务"
                }
                """));
        ObjectNode canonRefVerifyB = VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeInput(MAPPER.readTree("""
                {
                  "field": { "name": "负责人", "description": "团队负责人" },
                  "inferred_value": "inst/s1[r80]/members[r81]",
                  "basis_fields": [
                    { "name": "成员", "value": ["inst/s1[r80]/members[r81]"] }
                  ],
                  "evidence_quotes": ["全组研发事务均由其统筹拍板"],
                  "reasoning": "唯一核心成员统筹全组研发事务"
                }
                """));
        ObjectNode strippedVerifyA = VerifyInferenceCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonRefVerifyA);
        ObjectNode strippedVerifyB = VerifyInferenceCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonRefVerifyB);
        assertThat(strippedVerifyA.get("inferred_value").asText()).isEqualTo("inst/s1[*]/members[*]");
        assertThat(strippedVerifyA.path("basis_fields").get(0).path("value").get(0).asText())
                .isEqualTo("inst/s1[*]/members[*]");
        assertThat(AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_INFERENCE, "v1", "fake-default", strippedVerifyA
        )).isEqualTo(AiCacheFingerprints.computeFingerprint(
                AiCallKind.VERIFY_INFERENCE, "v1", "fake-default", strippedVerifyB
        ));

        // 13.10 输入反例矩阵（含空 evidence_quotes: [] 报 FORMAT_VALUE_INVALID）
        assertThatThrownBy(() -> VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeInput(null))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        for (String badIn : List.of(
                "[]",
                "{}",
                // 空 evidence_quotes: []
                "{\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"inferred_value\":\"2026-06-10\",\"basis_fields\":[],\"evidence_quotes\":[],\"reasoning\":\"理由\"}",
                "{\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"inferred_value\":\"2026-06-10\",\"basis_fields\":[],\"evidence_quotes\":[\"\"],\"reasoning\":\"理由\"}",
                // field 缺 description 或带多余键，basis_fields 重名，inferred_value 或 reasoning 空白
                "{\"field\":{\"name\":\"结束\"},\"inferred_value\":\"2026-06-10\",\"basis_fields\":[],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                "{\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"inferred_value\":\"   \",\"basis_fields\":[],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                "{\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"inferred_value\":\"2026-06-10\",\"basis_fields\":[{\"name\":\"开始\",\"value\":\"1\"},{\"name\":\"开始\",\"value\":\"2\"}],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\"}",
                "{\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"inferred_value\":\"2026-06-10\",\"basis_fields\":[],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"   \"}",
                "{\"field\":{\"name\":\"结束\",\"description\":\"结束时间\"},\"inferred_value\":\"2026-06-10\",\"basis_fields\":[],\"evidence_quotes\":[\"当日闭会\"],\"reasoning\":\"理由\",\"extra\":1}"
        )) {
            JsonNode parsedBad = MAPPER.readTree(badIn);
            assertThatThrownBy(() -> VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法推断核验输入必须抛 FORMAT_VALUE_INVALID: " + badIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 输出正反例
        ObjectNode outOk = VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"依据充分且推理成立\",\"conclusion\":\"是\"}",
                canonRefVerifyA
        );
        assertThat(actualFieldNames(outOk)).containsExactly("conclusion", "reason");

        for (String badOut : List.of(
                "{\"conclusion\":\"不确定\",\"reason\":\"证据一般\"}",
                "{\"conclusion\":\"是\"}",
                "{\"conclusion\":\"否\",\"reason\":\"含\\\"英文双引号\\\"\"}"
        )) {
            assertThatThrownBy(() ->
                    VerifyInferenceCallContract.INSTANCE.validateAndCanonicalizeOutput(badOut, canonRefVerifyA)
            )
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void step61ThreeAiContractsPassTcRunLookupLayer6CasesAndAiStateSeederRejectsInvalidCacheWithAtomicRollback()
            throws Exception {
        // 1. 直接通过 CaseRunner.createDefault() 核验 TC-RUN-LOOKUP 中全部 12 条第 6 层 ai.call / ai.call_sequence 用例（001..012）
        CaseGroupFile lookupGroup;
        try (InputStream in = AiRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-LOOKUP.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-RUN-LOOKUP.json").isNotNull();
            lookupGroup = CaseFileReader.read(in);
        }
        CaseRunner runner = CaseRunner.createDefault();
        int executedAiCases = 0;
        for (CaseGroupFile.CaseItem item : lookupGroup.cases()) {
            if (!AiCapabilities.CALL.equals(item.capability())
                    && !AiCapabilities.CALL_SEQUENCE.equals(item.capability())) {
                continue;
            }
            executedAiCases++;
            CaseRunner.CaseRunResult res = runner.runCase(item);
            assertThat(res.passed())
                    .as("TC-RUN-LOOKUP 第 6 层用例 " + item.id() + " 执行失败: " + res.failureReason())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(res.actualResponse()))
                    .as("用例 " + item.id() + " 响应 JSON 每一层对象键序必须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
        assertThat(executedAiCases).isEqualTo(12);

        // 2. AiStateSeeder 预置非法 "回查核验（归属）" / "推断" / "推断核验" ai_cache 条目抛 StateRejectedException 并整库原子回滚
        for (String badCacheState : List.of(
                // 回查核验（归属）：filled_fields 重名
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "回查核验（归属）",
                      "input": {
                        "filled_fields": [
                          { "name": "姓名", "value": "甲" },
                          { "name": "姓名", "value": "乙" }
                        ],
                        "candidate_quote": "会员：是",
                        "sibling_items": []
                      },
                      "output": { "conclusion": "是", "reason": "归属明确" }
                    }
                  ]
                }
                """,
                // 回查核验（归属）：output.reason 含英文双引号
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "回查核验（归属）",
                      "input": {
                        "filled_fields": [],
                        "candidate_quote": "会员：是",
                        "sibling_items": []
                      },
                      "output": { "conclusion": "是", "reason": "属于\\"甲\\"本人" }
                    }
                  ]
                }
                """,
                // 推断：params 与 prior_fields 跨数组同名
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "推断",
                      "input": {
                        "materials": ["排期说明。"],
                        "field": {
                          "name": "计划完成",
                          "description": "计划完成日期",
                          "type": { "base": "def/core/time_point" }
                        },
                        "params": [{ "name": "截止时间", "value": "2026-10-31" }],
                        "prior_fields": [{ "name": "截止时间", "value": "2026-10-20" }]
                      },
                      "output": { "found": false, "result": "没有" }
                    }
                  ]
                }
                """,
                // 推断：output.basis_fields 跨输入越出 params ∪ prior_fields
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "推断",
                      "input": {
                        "materials": ["评审会当日闭会。"],
                        "field": {
                          "name": "结束",
                          "description": "结束时间",
                          "type": { "base": "def/core/time_point" }
                        },
                        "params": [],
                        "prior_fields": [{ "name": "开始", "value": "2026-06-10" }]
                      },
                      "output": {
                        "found": true,
                        "value": "2026-06-10",
                        "basis_fields": ["未声明字段"],
                        "evidence_quotes": ["当日闭会"],
                        "reasoning": "当日闭会"
                      }
                    }
                  ]
                }
                """,
                // 推断核验：evidence_quotes 为空数组 []
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "推断核验",
                      "input": {
                        "field": { "name": "结束", "description": "结束时间" },
                        "inferred_value": "2026-06-10",
                        "basis_fields": [],
                        "evidence_quotes": [],
                        "reasoning": "当日闭会"
                      },
                      "output": { "conclusion": "是", "reason": "依据充分" }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
                try (Connection conn = ds.getConnection()) {
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM type_version WHERE status = 'BUILTIN'"))
                            .isEqualTo(14L);
                }
            }
        }
    }

    @Test
    void standaloneDeadlockWhitelistAndBoundedRetryRecoverTransient40001WithoutDuplicateRows() throws Exception {
        // 1. 白名单正反例识别核对
        assertThat(AiRuntimeService.isSerializationDeadlock(
                new me.mzj.baton.lang.db.DbAccessException(
                        "写入类型库失败: Deadlock",
                        new SQLException("Deadlock found when trying to get lock; try restarting transaction", "40001", 1213)
                )
        )).isTrue();
        assertThat(AiRuntimeService.isSerializationDeadlock(
                new SQLException("Deadlock detected", "40001", 40001)
        )).isTrue();
        SQLException chained = new SQLException("Batch wrapper", "HY000", 0);
        chained.setNextException(new SQLException("Deadlock found", "40001", 1213));
        assertThat(AiRuntimeService.isSerializationDeadlock(chained)).isTrue();

        assertThat(AiRuntimeService.isSerializationDeadlock(null)).isFalse();
        assertThat(AiRuntimeService.isSerializationDeadlock(
                new SQLException("Unknown 40001 vendor code", "40001", 9999)
        )).isFalse();
        assertThat(AiRuntimeService.isSerializationDeadlock(
                new SQLException("Lock wait timeout exceeded", "HY000", 1205)
        )).isFalse();
        assertThat(AiRuntimeService.isSerializationDeadlock(
                new SQLException("Duplicate entry for key 'ai_cache.uk_ai_cache_fingerprint'", "23000", 1062)
        )).isFalse();

        // 2. 注入前 2 次写连接 commit 抛 MySQL 1213 (40001) 死锁、第 3 次成功：断言透明恢复且缓存与日志均仅落 1 行
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource rawDs = sandbox.dataSource();
            java.util.concurrent.atomic.AtomicInteger writeCommits = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger remainingDeadlocks = new java.util.concurrent.atomic.AtomicInteger(2);
            java.util.concurrent.atomic.AtomicReference<SQLException> forcedError =
                    new java.util.concurrent.atomic.AtomicReference<>();

            DataSource faultInjectingDs = (DataSource) java.lang.reflect.Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(),
                    new Class<?>[]{DataSource.class},
                    (proxy, method, args) -> {
                        if ("getConnection".equals(method.getName()) && (args == null || args.length == 0)) {
                            Connection realConn = rawDs.getConnection();
                            return java.lang.reflect.Proxy.newProxyInstance(
                                    Connection.class.getClassLoader(),
                                    new Class<?>[]{Connection.class},
                                    (cProxy, cMethod, cArgs) -> {
                                        if ("commit".equals(cMethod.getName())) {
                                            writeCommits.incrementAndGet();
                                            SQLException nonRetryErr = forcedError.get();
                                            if (nonRetryErr != null) {
                                                realConn.rollback();
                                                throw nonRetryErr;
                                            }
                                            if (remainingDeadlocks.getAndDecrement() > 0) {
                                                realConn.rollback();
                                                throw new SQLException(
                                                        "Deadlock found when trying to get lock; try restarting transaction",
                                                        "40001",
                                                        1213
                                                );
                                            }
                                        }
                                        try {
                                            return cMethod.invoke(realConn, cArgs);
                                        } catch (java.lang.reflect.InvocationTargetException ite) {
                                            throw ite.getTargetException();
                                        }
                                    }
                            );
                        }
                        try {
                            return method.invoke(rawDs, args);
                        } catch (java.lang.reflect.InvocationTargetException ite) {
                            throw ite.getTargetException();
                        }
                    }
            );

            AiRuntimeService svc = new AiRuntimeService(faultInjectingDs);
            ObjectNode okReq = (ObjectNode) MAPPER.readTree("""
                    {
                      "call_kind": "抽取",
                      "input": {
                        "materials": ["死锁重试恢复核验：达成率99.1%"],
                        "field": {
                          "name": "达成率",
                          "description": "目标达成率",
                          "type": { "base": "def/core/number" }
                        },
                        "params": [],
                        "prior_fields": []
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          {
                            "call_kind": "抽取",
                            "reply_json": { "found": true, "value": "99.1", "quote": "99.1%" }
                          }
                        ]
                      }
                    }
                    """);
            AiCallResult recovered = svc.callFromJson(okReq, false);
            assertThat(recovered.cacheHit()).isFalse();
            assertThat(recovered.output().path("value").asText()).isEqualTo("99.1");
            assertThat(writeCommits.get()).isEqualTo(3);

            ObjectNode snapAfterRecover = AiStateExporter.read(rawDs);
            assertThat(snapAfterRecover.path("ai_cache")).hasSize(1);
            assertThat(snapAfterRecover.path("ai_call_logs")).hasSize(1);

            // 3. 超过有界重试上限（5 次重试 = 共 6 次尝试）时确定性抛出 DbAccessException，零残留脏行
            writeCommits.set(0);
            remainingDeadlocks.set(AiRuntimeService.MAX_STANDALONE_DEADLOCK_RETRIES + 2);
            ObjectNode exhaustedReq = (ObjectNode) MAPPER.readTree("""
                    {
                      "call_kind": "抽取",
                      "input": {
                        "materials": ["死锁重试上限耗尽：达成率88.2%"],
                        "field": {
                          "name": "达成率",
                          "description": "目标达成率",
                          "type": { "base": "def/core/number" }
                        },
                        "params": [],
                        "prior_fields": []
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          {
                            "call_kind": "抽取",
                            "reply_json": { "found": true, "value": "88.2", "quote": "88.2%" }
                          }
                        ]
                      }
                    }
                    """);
            assertThatThrownBy(() -> svc.callFromJson(exhaustedReq, false))
                    .isInstanceOf(me.mzj.baton.lang.db.DbAccessException.class)
                    .hasMessageContaining("Deadlock found");
            assertThat(writeCommits.get()).isEqualTo(AiRuntimeService.MAX_STANDALONE_DEADLOCK_RETRIES + 1);
            assertThat(AiStateExporter.read(rawDs)).isEqualTo(snapAfterRecover);

            // 4. 非死锁 SQL 异常（如 1205 锁等待超时）零重试立即抛出
            writeCommits.set(0);
            remainingDeadlocks.set(0);
            forcedError.set(new SQLException("Lock wait timeout exceeded", "HY000", 1205));
            assertThatThrownBy(() -> svc.callFromJson(exhaustedReq, false))
                    .isInstanceOf(me.mzj.baton.lang.db.DbAccessException.class)
                    .hasMessageContaining("Lock wait timeout");
            assertThat(writeCommits.get()).isEqualTo(1);
            assertThat(AiStateExporter.read(rawDs)).isEqualTo(snapAfterRecover);
        }
    }

    @Test
    void generateGuideQuestionContractAndTcRunGuide001To007Pass() throws Exception {
        CaseGroupFile group;
        try (InputStream in = AiRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-GUIDE.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-RUN-GUIDE.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        CaseRunner runner = CaseRunner.createDefault();
        int aiCaseCount = 0;
        for (CaseGroupFile.CaseItem item : group.cases()) {
            if (AiCapabilities.CALL.equals(item.capability())
                    || AiCapabilities.CALL_SEQUENCE.equals(item.capability())) {
                aiCaseCount++;
                CaseRunner.CaseRunResult res = runner.runCase(item);
                assertThat(res.passed())
                        .as("TC-RUN-GUIDE AI 用例 " + item.id() + " 执行失败: " + res.failureReason())
                        .isTrue();
                assertThat(CanonicalJsonPrinter.printJsonNode(res.actualResponse()))
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
            }
        }
        assertThat(aiCaseCount).isEqualTo(7);

        // 契约单点边界反例补充核对：
        // (1) problem.kind 属于填写期但默认交设计（如 "重复" / "未归属"）或链接期（"版本不可用"）必须报 FORMAT_VALUE_INVALID
        for (String badKind : List.of("派发不足", "未归属", "重复", "定义失败", "不收敛", "版本不可用", "输入不匹配")) {
            JsonNode badProbIn = MAPPER.readTree("""
                    {
                      "problem": {
                        "kind": "%s",
                        "position": "inst/s1[r01]/name",
                        "found_at": "抽取",
                        "reason": "原因"
                      },
                      "field": { "name": "姓名", "fill_mode": "抽取" },
                      "asked_questions": []
                    }
                    """.formatted(badKind));
            assertThatThrownBy(() -> GenerateGuideQuestionCallContract.INSTANCE.validateAndCanonicalizeInput(badProbIn))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // (2) 抽取模式带 type 却缺 description，或夹带 options，或 type.base 非 6 种内置值类型
        for (String badFieldJson : List.of(
                "{\"name\":\"姓名\",\"fill_mode\":\"抽取\",\"type\":{\"base\":\"def/core/text\"}}",
                "{\"name\":\"姓名\",\"description\":\"描述\",\"fill_mode\":\"抽取\",\"options\":[\"甲\"]}",
                "{\"name\":\"姓名\",\"description\":\"描述\",\"fill_mode\":\"抽取\",\"type\":{\"base\":\"def/core/Select\"}}",
                "{\"name\":\"姓名\",\"fill_mode\":\"选择\",\"options\":[\"甲\"]}"
        )) {
            JsonNode badIn = MAPPER.readTree("""
                    {
                      "problem": {
                        "kind": "缺失",
                        "position": "inst/s1[r01]/name",
                        "found_at": "抽取",
                        "reason": "原因"
                      },
                      "field": %s,
                      "asked_questions": []
                    }
                    """.formatted(badFieldJson));
            assertThatThrownBy(() -> GenerateGuideQuestionCallContract.INSTANCE.validateAndCanonicalizeInput(badIn))
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // (3) 选择模式去标识指纹：problem.position、problem.found_at 与 field.options[*].label 中的 [id] 均被剥离
        ObjectNode canonRefSelect = GenerateGuideQuestionCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "problem": {
                            "kind": "缺失",
                            "position": "inst/s1[r01]/leader",
                            "found_at": "inst/s1[r01]/leader",
                            "reason": "未指定负责人"
                          },
                          "field": {
                            "name": "负责人",
                            "description": "团队负责人",
                            "fill_mode": "选择",
                            "options": [
                              { "key": "1", "label": "inst/s1[r01]/members[r02]" },
                              { "key": "2", "label": "inst/s1[r01]/deputies[r03]" }
                            ]
                          },
                          "asked_questions": ["请指出负责人，例如\\"张三\\"。"]
                        }
                        """)
        );
        ObjectNode stripped = GenerateGuideQuestionCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonRefSelect);
        assertThat(stripped.path("problem").path("position").asText()).isEqualTo("inst/s1[*]/leader");
        assertThat(stripped.path("problem").path("found_at").asText()).isEqualTo("inst/s1[*]/leader");
        assertThat(stripped.path("field").path("options").get(0).path("label").asText())
                .isEqualTo("inst/s1[*]/members[*]");
        assertThat(stripped.path("field").path("options").get(1).path("label").asText())
                .isEqualTo("inst/s1[*]/deputies[*]");
    }

    // =========================================================================
    // 13. 步骤 6.3(1/4) 新增："影响范围判定" 契约、跨执行缓存终点重绑定与多段 quotes 契约扩展测试
    // =========================================================================

    @Test
    void tcRunImpactLayer6AiCases001To012PassAndAiStateSeederRejectsInvalidImpactCacheWithAtomicRollback()
            throws Exception {
        CaseGroupFile group;
        try (InputStream in = AiRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-RUN-IMPACT.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-IMPACT");

        CaseRunner runner = CaseRunner.createDefault();
        List<String> executedIds = new ArrayList<>();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            if (!AiCapabilities.CALL.equals(item.capability())
                    && !AiCapabilities.CALL_SEQUENCE.equals(item.capability())) {
                continue;
            }
            executedIds.add(item.id());
            CaseRunner.CaseRunResult res = runner.runCase(item);
            assertThat(res.passed())
                    .as("TC-RUN-IMPACT 第 6 层 AI 用例 " + item.id() + " 执行失败: " + res.failureReason())
                    .isTrue();
            assertThat(CanonicalJsonPrinter.printJsonNode(res.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出每一层对象键序必须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
        assertThat(executedIds).containsExactly(
                "TC-RUN-IMPACT-001",
                "TC-RUN-IMPACT-002",
                "TC-RUN-IMPACT-003",
                "TC-RUN-IMPACT-004",
                "TC-RUN-IMPACT-005",
                "TC-RUN-IMPACT-006",
                "TC-RUN-IMPACT-007",
                "TC-RUN-IMPACT-008",
                "TC-RUN-IMPACT-009",
                "TC-RUN-IMPACT-010",
                "TC-RUN-IMPACT-011",
                "TC-RUN-IMPACT-012"
        );

        // AiStateSeeder 预置违规的 "影响范围判定" 或多段 quotes ai_cache 条目必须抛 StateRejectedException 并整库原子回滚
        for (String badCacheState : List.of(
                // 影响范围判定：input.instances 非严格祖先链
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "影响范围判定",
                      "input": {
                        "annotation_text": "补充文本。",
                        "question_text": "请问张衡是会员吗？",
                        "instances": [
                          { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张衡。" },
                          { "position": "inst/s1[r01]/members[r03]", "type_name": "人", "rendered_sentence": "杜甫。" }
                        ]
                      },
                      "output": { "propagate": false, "reason": "不传递" }
                    }
                  ]
                }
                """,
                // 影响范围判定：根实例单层链返回 propagate:true
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "影响范围判定",
                      "input": {
                        "annotation_text": "补充团队成员。",
                        "question_text": "请提供成员？",
                        "instances": [
                          { "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" }
                        ]
                      },
                      "output": {
                        "propagate": true,
                        "target_position": "inst/s1[r01]",
                        "evidence_quotes": ["补充团队成员"],
                        "reason": "根实例非法向上传递"
                      }
                    }
                  ]
                }
                """,
                // 影响范围判定：target_position 指向 instances[0] 提问实例自身
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "影响范围判定",
                      "input": {
                        "annotation_text": "张衡是会员。",
                        "question_text": "请问张衡是会员吗？",
                        "instances": [
                          { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张衡。" },
                          { "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" }
                        ]
                      },
                      "output": {
                        "propagate": true,
                        "target_position": "inst/s1[r01]/members[r02]",
                        "evidence_quotes": ["张衡是会员"],
                        "reason": "终点未严格上浮"
                      }
                    }
                  ]
                }
                """,
                // 定位出处：output 同时携带 quote 与 quotes
                """
                {
                  "ai_cache": [
                    {
                      "call_kind": "定位出处",
                      "input": {
                        "materials": ["执行团队：云帆团队。"],
                        "field": { "name": "团队" },
                        "target_type": { "name": "团队", "sentence": "{team_name}团队。" }
                      },
                      "output": {
                        "found": true,
                        "quote": "云帆团队",
                        "quotes": ["云帆团队"]
                      }
                    }
                  ]
                }
                """
        )) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                DataSource ds = sandbox.dataSource();
                JsonNode parsedState = MAPPER.readTree(badCacheState);
                assertThatThrownBy(() -> AiStateSeeder.seed(ds, parsedState, true, AiCapabilities.CALL))
                        .isInstanceOf(StateRejectedException.class);
                assertThat(AiStateExporter.read(ds)).isEqualTo(AiStateExporter.emptyState());
                try (Connection conn = ds.getConnection()) {
                    assertThat(queryLong(conn, "SELECT COUNT(*) FROM type_version WHERE status = 'BUILTIN'"))
                            .isEqualTo(14L);
                }
            }
        }
    }

    @Test
    void determineImpactScopeCallContractValidatesInputsOutputsFingerprintsAndCounterexamples() throws Exception {
        // 1. 单层根实例与三层严格复合祖先链输入规范重排（打乱键序、多行含双引号与表情 annotation_text、含双引号 question_text 与 rendered_sentence）
        ObjectNode canonRootOnly = DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "instances": [
                            {
                              "rendered_sentence": "云帆团队，负责人\\"张衡\\"。",
                              "type_name": "团队",
                              "position": "inst/s1[r01]"
                            }
                          ],
                          "question_text": "请确认\\"云帆\\"团队标签？",
                          "annotation_text": "第一行补充🚀：\\n标签为\\"研发\\"。"
                        }
                        """)
        );
        assertThat(actualFieldNames(canonRootOnly))
                .containsExactly("annotation_text", "question_text", "instances");
        assertThat(actualFieldNames(canonRootOnly.path("instances").get(0)))
                .containsExactly("position", "type_name", "rendered_sentence");

        ObjectNode canonThreeLayers = DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "question_text": "请问杜甫是会员吗？",
                          "instances": [
                            {
                              "rendered_sentence": "杜甫，是否会员：（待补：是否会员）。",
                              "type_description": "一个人的基本信息。",
                              "position": "inst/s1[r01]/team[r02]/members[r03]",
                              "type_name": "人"
                            },
                            {
                              "position": "inst/s1[r01]/team[r02]",
                              "rendered_sentence": "云帆团队，成员有杜甫。",
                              "type_name": "团队"
                            },
                            {
                              "type_description": "单个业务项目。",
                              "rendered_sentence": "星河项目，云帆团队负责。",
                              "type_name": "项目",
                              "position": "inst/s1[r01]"
                            }
                          ],
                          "annotation_text": "杜甫是会员；另外项目截止期顺延至2026-12-31。"
                        }
                        """)
        );
        assertThat(actualFieldNames(canonThreeLayers.path("instances").get(0)))
                .containsExactly("position", "type_name", "type_description", "rendered_sentence");
        assertThat(actualFieldNames(canonThreeLayers.path("instances").get(1)))
                .containsExactly("position", "type_name", "rendered_sentence");

        // 2. 去实例标识指纹剥离：仅剥离 instances[*].position 中的 [id] -> [*]
        ObjectNode stripped = DetermineImpactScopeCallContract.INSTANCE.stripInstanceIdsForFingerprint(canonThreeLayers);
        assertThat(stripped.path("instances").get(0).path("position").asText())
                .isEqualTo("inst/s1[*]/team[*]/members[*]");
        assertThat(stripped.path("instances").get(1).path("position").asText())
                .isEqualTo("inst/s1[*]/team[*]");
        assertThat(stripped.path("instances").get(2).path("position").asText())
                .isEqualTo("inst/s1[*]");
        assertThat(stripped.path("annotation_text").asText())
                .isEqualTo(canonThreeLayers.path("annotation_text").asText());

        // 3. 输入反例核对（统一抛 FORMAT_VALUE_INVALID）
        for (String badInput : List.of(
                // 字段级位置（末段未带实例标识）
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [
                    { "position": "inst/s1[r01]/team", "type_name": "团队", "rendered_sentence": "云帆团队。" }
                  ]
                }
                """,
                // 子字段级位置
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [
                    { "position": "inst/s1[r01]/members[r02]/name", "type_name": "人", "rendered_sentence": "张三。" }
                  ]
                }
                """,
                // 非严格祖先链：根在前、子在后（方向颠倒）
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [
                    { "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" },
                    { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张三。" }
                  ]
                }
                """,
                // 非严格祖先链：重复相同位置
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [
                    { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张三。" },
                    { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张三。" }
                  ]
                }
                """,
                // 非严格祖先链：不同 stage 或不同 root
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [
                    { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张三。" },
                    { "position": "inst/s2[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" }
                  ]
                }
                """,
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [
                    { "position": "inst/s1[r01]/members[r02]", "type_name": "人", "rendered_sentence": "张三。" },
                    { "position": "inst/s1[r09]", "type_name": "团队", "rendered_sentence": "云帆团队。" }
                  ]
                }
                """,
                // instances 空数组
                """
                { "annotation_text": "补充文本", "question_text": "问题？", "instances": [] }
                """,
                // annotation_text 纯空白或含 NUL
                """
                {
                  "annotation_text": "   \\n\\t  ",
                  "question_text": "问题？",
                  "instances": [{ "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" }]
                }
                """,
                """
                {
                  "annotation_text": "含\\u0000字符",
                  "question_text": "问题？",
                  "instances": [{ "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" }]
                }
                """,
                // question_text 含换行
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "第一行\\n第二行？",
                  "instances": [{ "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆团队。" }]
                }
                """,
                // type_name 含英文双引号
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [{ "position": "inst/s1[r01]", "type_name": "含\\"引号\\"名", "rendered_sentence": "云帆团队。" }]
                }
                """,
                // type_description 含英文双引号
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [{
                    "position": "inst/s1[r01]",
                    "type_name": "团队",
                    "type_description": "含\\"引号\\"说明",
                    "rendered_sentence": "云帆团队。"
                  }]
                }
                """,
                // rendered_sentence 含换行
                """
                {
                  "annotation_text": "补充文本",
                  "question_text": "问题？",
                  "instances": [{ "position": "inst/s1[r01]", "type_name": "团队", "rendered_sentence": "云帆\\n团队。" }]
                }
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badInput);
            assertThatThrownBy(() -> DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("非法影响范围判定输入必须抛 FORMAT_VALUE_INVALID: " + badInput)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 4. 输出正向规范化与键序核验
        ObjectNode outNoProp = DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"仅补充当前子实例信息\",\"propagate\":false}",
                canonThreeLayers
        );
        assertThat(actualFieldNames(outNoProp)).containsExactly("propagate", "reason");
        assertThat(outNoProp.path("propagate").asBoolean()).isFalse();

        ObjectNode outPropMid = DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"reason\":\"新增了团队成员\",\"evidence_quotes\":[\"杜甫是会员\"],\"target_position\":\"inst/s1[r01]/team[r02]\",\"propagate\":true}",
                canonThreeLayers
        );
        assertThat(actualFieldNames(outPropMid))
                .containsExactly("propagate", "target_position", "evidence_quotes", "reason");
        assertThat(outPropMid.path("target_position").asText()).isEqualTo("inst/s1[r01]/team[r02]");

        // 5. 输出反例核对（统一抛 AI_OUTPUT_INVALID）
        assertThatThrownBy(() -> DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]\",\"evidence_quotes\":[\"标签\"],\"reason\":\"根实例不能再传递\"}",
                canonRootOnly
        ))
                .isInstanceOf(AiException.class)
                .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));

        for (String badOutput : List.of(
                // propagate=false 夹带 target_position 或 reason 含双引号
                "{\"propagate\":false,\"target_position\":\"inst/s1[r01]\",\"reason\":\"不传递\"}",
                "{\"propagate\":false,\"reason\":\"含\\\"英文双引号\\\"的理由\"}",
                // propagate=true 但 target_position 指向 instances[0] 自身
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]/team[r02]/members[r03]\",\"evidence_quotes\":[\"杜甫\"],\"reason\":\"指向自身\"}",
                // target_position 指向祖先链外位置或字段级位置
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]/team[r99]\",\"evidence_quotes\":[\"杜甫\"],\"reason\":\"链外位置\"}",
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]/team\",\"evidence_quotes\":[\"杜甫\"],\"reason\":\"字段级位置\"}",
                // evidence_quotes 为空数组、含空串或含 NUL
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]\",\"evidence_quotes\":[],\"reason\":\"无引文\"}",
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]\",\"evidence_quotes\":[\"\"],\"reason\":\"空串引文\"}",
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]\",\"evidence_quotes\":[\"甲\\u0000乙\"],\"reason\":\"含NUL引文\"}",
                // propagate=true 的 reason 含英文双引号或缺少必填键
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]\",\"evidence_quotes\":[\"杜甫\"],\"reason\":\"含\\\"双引号\\\"\"}",
                "{\"propagate\":true,\"target_position\":\"inst/s1[r01]\",\"reason\":\"缺少引文键\"}"
        )) {
            assertThatThrownBy(() -> DetermineImpactScopeCallContract.INSTANCE.validateAndCanonicalizeOutput(
                    badOutput,
                    canonThreeLayers
            ))
                    .as("非法影响范围判定输出必须抛 AI_OUTPUT_INVALID: " + badOutput)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }
    }

    @Test
    void crossExecutionImpactScopeCacheHitRebindsTargetPositionInStandaloneAndSingleConnectionDualBranches()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            AiStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01", "r50", "r60", "r70"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                                { "execution_id": "r50", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                                { "execution_id": "r60", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                                { "execution_id": "r70", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                              ]
                            }
                            """.formatted(DEMO_ENTRY_V1)),
                    true,
                    AiCapabilities.CALL
            );

            AiRuntimeService aiService = new AiRuntimeService(ds);
            SrcRuntimeService srcService = new SrcRuntimeService(ds);
            AtomicInteger backendCalls = new AtomicInteger();

            String inputTemplate = """
                    {
                      "annotation_text": "杜甫是会员；另外团队同时新增成员王维。",
                      "question_text": "请问杜甫是会员吗？",
                      "instances": [
                        {
                          "position": "inst/s1[%s]/team[%s]/members[%s]",
                          "type_name": "人",
                          "type_description": "一个人的基本信息。",
                          "rendered_sentence": "杜甫，是否会员：（待补：是否会员）。"
                        },
                        {
                          "position": "inst/s1[%s]/team[%s]",
                          "type_name": "团队",
                          "rendered_sentence": "云帆团队，成员有杜甫。"
                        },
                        {
                          "position": "inst/s1[%s]",
                          "type_name": "项目",
                          "rendered_sentence": "星河项目，云帆团队负责。"
                        }
                      ]
                    }
                    """;

            // 1. 执行 r01 首次调用（未命中缓存）：返回指向中间层祖先 inst/s1[r01]/team[r02]，落入 ai_cache
            AiCallSpec r01Spec = new AiCallSpec(
                    "影响范围判定",
                    null,
                    "v1",
                    "r01",
                    "inst/s1[r01]/team[r02]/members[r03]",
                    MAPPER.readTree(inputTemplate.formatted("r01", "r02", "r03", "r01", "r02", "r01"))
            );
            AiCallResult r01Res = aiService.call(r01Spec, ctx -> {
                backendCalls.incrementAndGet();
                return new BackendReply.ReplyText("""
                        {
                          "propagate": true,
                          "target_position": "inst/s1[r01]/team[r02]",
                          "evidence_quotes": ["团队同时新增成员王维"],
                          "reason": "补充回答新增了团队成员，需上浮至中间层团队实例"
                        }
                        """);
            });
            assertThat(backendCalls.get()).isEqualTo(1);
            assertThat(r01Res.cacheHit()).isFalse();
            assertThat(r01Res.output().path("target_position").asText()).isEqualTo("inst/s1[r01]/team[r02]");
            String fp = r01Res.fingerprint();

            String originalCachedResponseJson;
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT response_json FROM ai_cache WHERE fingerprint = ?")) {
                ps.setString(1, fp);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    originalCachedResponseJson = rs.getString(1);
                }
            }
            assertThat(originalCachedResponseJson).contains("\"target_position\":\"inst/s1[r01]/team[r02]\"");

            // 2. 路径一（独立调用 executeSingleInvocation 跨执行缓存命中）：执行 r50 命中缓存，target_position 重绑为 inst/s1[r50]/team[r51]
            AiCallSpec r50Spec = new AiCallSpec(
                    "影响范围判定",
                    null,
                    "v1",
                    "r50",
                    "inst/s1[r50]/team[r51]/members[r52]",
                    MAPPER.readTree(inputTemplate.formatted("r50", "r51", "r52", "r50", "r51", "r50"))
            );
            AiCallResult r50Res = aiService.call(r50Spec, ctx -> {
                backendCalls.incrementAndGet();
                throw new AssertionError("命中缓存时不应调用后端");
            });
            assertThat(backendCalls.get()).isEqualTo(1);
            assertThat(r50Res.cacheHit()).isTrue();
            assertThat(r50Res.fingerprint()).isEqualTo(fp);
            assertThat(actualFieldNames(r50Res.output()))
                    .containsExactly("propagate", "target_position", "evidence_quotes", "reason");
            assertThat(r50Res.output().path("target_position").asText()).isEqualTo("inst/s1[r50]/team[r51]");

            // 3. 路径二（单连接 callOnConnection 跨执行缓存命中的 postValidator SUCCESS 与 FAILED 双分支）
            try (Connection conn = ds.getConnection()) {
                boolean origAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long r60RowId = queryExecutionRowId(conn, "r60");
                    long r70RowId = queryExecutionRowId(conn, "r70");
                    AiRuntimeService.ResolvedModelProvider fakeProv =
                            AiRuntimeService.checkModelEnabledOnConnection(conn, "fake-default");

                    // (a) 分支 A：r60 补充文档包含依据引文 -> postValidator 接收重绑后的 reboundOutput 并通过，写 cache_hit=true SUCCESS 日志（reply=reboundReplyJson）
                    lockExecutionRowForUpdate(conn, r60RowId);
                    srcService.registerDocOnConnection(
                            conn, r60RowId, "r60", "用户补充", "杜甫是会员；另外团队同时新增成员王维。", null
                    );
                    AiCallSpec r60Spec = new AiCallSpec(
                            "影响范围判定",
                            null,
                            "v1",
                            "r60",
                            "inst/s1[r60]/team[r61]/members[r62]",
                            MAPPER.readTree(inputTemplate.formatted("r60", "r61", "r62", "r60", "r61", "r60"))
                    );
                    List<String> postValidatedTargets = new ArrayList<>();
                    AiCallResult r60Res = aiService.callOnConnection(
                            conn,
                            r60RowId,
                            "s1",
                            r60Spec,
                            fakeProv,
                            ctx -> {
                                throw new AssertionError("callOnConnection 命中缓存时不应调用后端");
                            },
                            reboundOut -> {
                                postValidatedTargets.add(reboundOut.path("target_position").asText());
                                for (JsonNode q : reboundOut.path("evidence_quotes")) {
                                    locateQuoteAsPostValidator(
                                            srcService, conn, r60RowId, "r60", List.of("src/d1"), q.asText()
                                    );
                                }
                            }
                    );
                    assertThat(postValidatedTargets).containsExactly("inst/s1[r60]/team[r61]");
                    assertThat(r60Res.cacheHit()).isTrue();
                    assertThat(r60Res.output().path("target_position").asText()).isEqualTo("inst/s1[r60]/team[r61]");

                    // (b) 分支 B：r70 补充文档不包含依据引文 -> postValidator 接收重绑后的 reboundOutput 后抛 AI_OUTPUT_INVALID，
                    //     写 cache_hit=true FAILED 日志且 reply 同样记录重绑后的 reboundReplyJson（含 inst/s1[r70]/team[r71]）
                    lockExecutionRowForUpdate(conn, r70RowId);
                    srcService.registerDocOnConnection(
                            conn, r70RowId, "r70", "用户补充", "这段文档里故意不含原缓存引文。", null
                    );
                    AiCallSpec r70Spec = new AiCallSpec(
                            "影响范围判定",
                            null,
                            "v1",
                            "r70",
                            "inst/s1[r70]/team[r71]/members[r72]",
                            MAPPER.readTree(inputTemplate.formatted("r70", "r71", "r72", "r70", "r71", "r70"))
                    );
                    List<String> failedPostValidatedTargets = new ArrayList<>();
                    assertThatThrownBy(() -> aiService.callOnConnection(
                            conn,
                            r70RowId,
                            "s1",
                            r70Spec,
                            fakeProv,
                            ctx -> {
                                throw new AssertionError("callOnConnection 命中缓存时不应调用后端");
                            },
                            reboundOut -> {
                                failedPostValidatedTargets.add(reboundOut.path("target_position").asText());
                                for (JsonNode q : reboundOut.path("evidence_quotes")) {
                                    locateQuoteAsPostValidator(
                                            srcService, conn, r70RowId, "r70", List.of("src/d1"), q.asText()
                                    );
                                }
                            }
                    ))
                            .isInstanceOf(AiException.class)
                            .satisfies(ex -> assertThat(((AiException) ex).code())
                                    .isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
                    assertThat(failedPostValidatedTargets).containsExactly("inst/s1[r70]/team[r71]");

                    conn.commit();
                } catch (Throwable t) {
                    conn.rollback();
                    throw t;
                } finally {
                    conn.setAutoCommit(origAuto);
                }
            }

            // 4. 核对全部 4 条 ai_call_logs 的 reply 重绑结果与 ai_cache.response_json 原记录逐字节未变
            ObjectNode exported = AiStateExporter.read(ds);
            assertThat(exported.path("ai_cache")).hasSize(1);
            assertThat(exported.path("ai_cache").get(0).path("output").path("target_position").asText())
                    .isEqualTo("inst/s1[r01]/team[r02]");

            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT response_json FROM ai_cache WHERE fingerprint = ?")) {
                ps.setString(1, fp);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1))
                            .as("ai_cache.response_json 原缓存记录必须逐字节保持只读未改")
                            .isEqualTo(originalCachedResponseJson);
                }
            }

            JsonNode logs = exported.path("ai_call_logs");
            assertThat(logs).hasSize(4);

            // log[0]: r01 首次写入
            assertThat(logs.get(0).path("execution_id").asText()).isEqualTo("r01");
            assertThat(logs.get(0).path("cache_hit").asBoolean()).isFalse();
            assertThat(logs.get(0).path("status").asText()).isEqualTo("SUCCESS");
            assertThat(logs.get(0).path("reply").asText()).contains("\"target_position\":\"inst/s1[r01]/team[r02]\"");

            // log[1]: r50 独立调用缓存命中重绑定
            assertThat(logs.get(1).path("execution_id").asText()).isEqualTo("r50");
            assertThat(logs.get(1).path("cache_hit").asBoolean()).isTrue();
            assertThat(logs.get(1).path("status").asText()).isEqualTo("SUCCESS");
            assertThat(logs.get(1).path("reply").asText())
                    .isEqualTo(CanonicalJsonPrinter.printCompactJsonNode(r50Res.output()))
                    .contains("\"target_position\":\"inst/s1[r50]/team[r51]\"");

            // log[2]: r60 callOnConnection 缓存命中 + postValidator 通过 -> SUCCESS + reboundReplyJson
            assertThat(logs.get(2).path("execution_id").asText()).isEqualTo("r60");
            assertThat(logs.get(2).path("cache_hit").asBoolean()).isTrue();
            assertThat(logs.get(2).path("status").asText()).isEqualTo("SUCCESS");
            assertThat(logs.get(2).path("reply").asText())
                    .contains("\"target_position\":\"inst/s1[r60]/team[r61]\"")
                    .doesNotContain("r01");

            // log[3]: r70 callOnConnection 缓存命中 + postValidator 失败 -> FAILED + AI_OUTPUT_INVALID + reboundReplyJson
            assertThat(logs.get(3).path("execution_id").asText()).isEqualTo("r70");
            assertThat(logs.get(3).path("cache_hit").asBoolean()).isTrue();
            assertThat(logs.get(3).path("status").asText()).isEqualTo("FAILED");
            assertThat(logs.get(3).path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");
            assertThat(logs.get(3).path("reply").asText())
                    .contains("\"target_position\":\"inst/s1[r70]/team[r71]\"")
                    .doesNotContain("r01");
        }
    }

    @Test
    void multiQuotesBackwardCompatibleExtensionsEnforceMutualExclusionAndPreChildMultilineBindings() throws Exception {
        // 1. LocateSourceCallContract：found=true 下 quote 与 quotes 严格二选一互斥
        ObjectNode locateSingle = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"quote\":\"片段甲\",\"found\":true}"
        );
        assertThat(actualFieldNames(locateSingle)).containsExactly("found", "quote");

        ObjectNode locateMulti = LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"quotes\":[\"片段甲\",\"片段乙\"],\"found\":true}"
        );
        assertThat(actualFieldNames(locateMulti)).containsExactly("found", "quotes");
        assertThat(locateMulti.path("quotes")).hasSize(2);

        for (String badLocateOut : List.of(
                "{\"found\":true,\"quote\":\"甲\",\"quotes\":[\"甲\"]}",
                "{\"found\":true}",
                "{\"found\":true,\"quotes\":[]}",
                "{\"found\":true,\"quotes\":[\"\"]}",
                "{\"found\":true,\"quotes\":[\"甲\\u0000乙\"]}"
        )) {
            assertThatThrownBy(() -> LocateSourceCallContract.INSTANCE.validateAndCanonicalizeOutput(badLocateOut))
                    .as("定位出处非法多段 quotes 输出必须抛 AI_OUTPUT_INVALID: " + badLocateOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }

        // 2. ListItemsCallContract：items[*] 单键二选一支持 quote / quotes 及同列表混排
        ObjectNode listMixed = ListItemsCallContract.INSTANCE.validateAndCanonicalizeOutput(
                "{\"items\":[{\"quote\":\"第一项单段\"},{\"quotes\":[\"第二项片段1\",\"第二项片段2\"]}]}"
        );
        assertThat(actualFieldNames(listMixed.path("items").get(0))).containsExactly("quote");
        assertThat(actualFieldNames(listMixed.path("items").get(1))).containsExactly("quotes");

        for (String badListOut : List.of(
                "{\"items\":[{\"quote\":\"甲\",\"quotes\":[\"甲\"]}]}",
                "{\"items\":[{}]}",
                "{\"items\":[{\"quotes\":[]}]}",
                "{\"items\":[{\"quotes\":[\"\"]}]}"
        )) {
            assertThatThrownBy(() -> ListItemsCallContract.INSTANCE.validateAndCanonicalizeOutput(badListOut))
                    .as("列项非法多段 quotes 输出必须抛 AI_OUTPUT_INVALID: " + badListOut)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.AI_OUTPUT_INVALID));
        }

        // 3. VerifyListCompletenessCallContract：输入 items[*] 互斥支持 [index, quote] 与 [index, quotes]
        ObjectNode completenessMixed = VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "materials": ["原文一", "补充二"],
                          "field": { "name": "成员" },
                          "items": [
                            { "quote": "成员甲", "index": 1 },
                            { "quotes": ["成员乙一段", "成员乙二段"], "index": 2 }
                          ]
                        }
                        """)
        );
        assertThat(actualFieldNames(completenessMixed.path("items").get(0))).containsExactly("index", "quote");
        assertThat(actualFieldNames(completenessMixed.path("items").get(1))).containsExactly("index", "quotes");

        for (String badCompletenessIn : List.of(
                """
                {"materials":["原文"],"field":{"name":"成员"},"items":[{"index":1,"quote":"甲","quotes":["甲"]}]}
                """,
                """
                {"materials":["原文"],"field":{"name":"成员"},"items":[{"index":1}]}
                """,
                """
                {"materials":["原文"],"field":{"name":"成员"},"items":[{"index":1,"quotes":[]}]}
                """,
                """
                {"materials":["原文"],"field":{"name":"成员"},"items":[{"index":1,"quotes":[""]}]}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badCompletenessIn);
            assertThatThrownBy(() -> VerifyListCompletenessCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("列全核验非法多段 quotes 输入必须抛 FORMAT_VALUE_INVALID: " + badCompletenessIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }

        // 4. FieldCheckNlCallContract：current 三种合法形态、scope="整体" 有无 value 统一性，以及前置复合无 value 形态与含 value 形态下 bindings[*].value 换行符放行/拦截对比
        ObjectNode preChildSelfMultiline = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "field": { "name": "团队" },
                          "scope": "本身",
                          "check_text": "{team} 归属同一个团队",
                          "current": { "quotes": ["第一段\\"云帆\\"团队", "第二段负责人张衡"] },
                          "bindings": [
                            { "ref": "team", "name": "团队", "value": "第一段\\"云帆\\"团队\\n第二段负责人张衡" }
                          ]
                        }
                        """)
        );
        assertThat(actualFieldNames(preChildSelfMultiline.get("current"))).containsExactly("quotes");
        assertThat(preChildSelfMultiline.path("bindings").get(0).path("value").asText())
                .isEqualTo("第一段\"云帆\"团队\n第二段负责人张衡");

        ObjectNode preChildWholeMixedQuotes = FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(
                MAPPER.readTree("""
                        {
                          "field": { "name": "成员" },
                          "scope": "整体",
                          "check_text": "{members} 均为团队有效成员",
                          "current": {
                            "items": [
                              { "quote": "成员甲单段" },
                              { "quotes": ["成员乙一段", "成员乙二段"] }
                            ]
                          },
                          "bindings": [
                            { "ref": "members", "name": "成员", "value": ["成员甲单段", "成员乙一段\\n成员乙二段"] }
                          ]
                        }
                        """)
        );
        assertThat(actualFieldNames(preChildWholeMixedQuotes.path("current").path("items").get(0)))
                .containsExactly("quote");
        assertThat(actualFieldNames(preChildWholeMixedQuotes.path("current").path("items").get(1)))
                .containsExactly("quotes");

        for (String badFieldCheckIn : List.of(
                // current 同时传 quote 与 quotes
                """
                {"field":{"name":"团队"},"scope":"本身","check_text":"校验","current":{"quote":"甲","quotes":["甲"]},"bindings":[]}
                """,
                // current 带 value 却配 quotes
                """
                {"field":{"name":"团队"},"scope":"本身","check_text":"校验","current":{"value":"甲","quotes":["甲"]},"bindings":[]}
                """,
                // current.quotes 为空数组
                """
                {"field":{"name":"团队"},"scope":"每项","check_text":"校验","current":{"quotes":[]},"bindings":[]}
                """,
                // scope="整体" 下含 value 与无 value (quotes) 混排
                """
                {"field":{"name":"成员"},"scope":"整体","check_text":"校验",
                 "current":{"items":[{"value":"甲","quote":"甲"},{"quotes":["乙1","乙2"]}]},"bindings":[]}
                """,
                // 前置复合无 value 形态下 bindings[*].value 虽允许换行，但仍拒绝纯空白或含 NUL
                """
                {"field":{"name":"团队"},"scope":"本身","check_text":"校验","current":{"quotes":["甲"]},
                 "bindings":[{"ref":"team","name":"团队","value":"  \\n\\t  "}]}
                """,
                """
                {"field":{"name":"团队"},"scope":"本身","check_text":"校验","current":{"quotes":["甲"]},
                 "bindings":[{"ref":"team","name":"团队","value":"甲\\u0000乙"}]}
                """,
                // 常规含 value 形态（isPreChildComp == false）下 bindings[*].value 严禁包含换行符（单字符串与数组元素均拦截）
                """
                {"field":{"name":"备注"},"scope":"本身","check_text":"校验","current":{"value":"甲","quote":"甲"},
                 "bindings":[{"ref":"remark","name":"备注","value":"第一行\\n第二行"}]}
                """,
                """
                {"field":{"name":"成员"},"scope":"整体","check_text":"校验",
                 "current":{"items":[{"value":"甲","quote":"甲"}]},
                 "bindings":[{"ref":"members","name":"成员","value":["第一行\\n第二行"]}]}
                """
        )) {
            JsonNode parsedBad = MAPPER.readTree(badFieldCheckIn);
            assertThatThrownBy(() -> FieldCheckNlCallContract.INSTANCE.validateAndCanonicalizeInput(parsedBad))
                    .as("字段校验（自然语言）非法输入必须抛 FORMAT_VALUE_INVALID: " + badFieldCheckIn)
                    .isInstanceOf(AiException.class)
                    .satisfies(ex -> assertThat(((AiException) ex).code()).isEqualTo(AiErrorCode.FORMAT_VALUE_INVALID));
        }
    }

    // =========================================================================
    // 内部测试桩与辅助方法（非 Test 结尾类名，不被 Surefire 误当顶层测试类执行）
    // =========================================================================

    private static final class StubDynamicDefineContract implements AiCallContract {

        @Override
        public AiCallKind kind() {
            return AiCallKind.DYNAMIC_DEFINE;
        }

        @Override
        public String defaultPromptVersion() {
            return "v1-dyn";
        }

        @Override
        public JsonNode validateAndCanonicalizeInput(JsonNode rawInput) {
            if (rawInput == null
                    || !rawInput.isObject()
                    || rawInput.size() != 2
                    || !rawInput.has("clues")
                    || !rawInput.has("target_pos")) {
                throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "动态定义桩契约输入须含 clues 与 target_pos");
            }
            JsonNode clues = rawInput.get("clues");
            JsonNode pos = rawInput.get("target_pos");
            if (!clues.isArray() || clues.isEmpty() || !pos.isTextual()
                    || !InstRuntimeService.isPlainTextValid(pos.textValue(), true)) {
                throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "动态定义桩契约 clues 或 target_pos 不合法");
            }
            ArrayNode canonClues = NF.arrayNode(clues.size());
            for (JsonNode item : clues) {
                if (!item.isTextual() || !InstRuntimeService.isPlainTextValid(item.textValue(), false)) {
                    throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "动态定义桩契约线索必须是普通文本");
                }
                canonClues.add(item.textValue());
            }
            ObjectNode out = NF.objectNode();
            out.set("clues", canonClues);
            out.put("target_pos", pos.textValue());
            return out;
        }

        @Override
        public JsonNode validateAndCanonicalizeOutput(String rawReplyText) {
            JsonNode parsed = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
            if (!parsed.isObject() || parsed.size() != 1 || !parsed.has("inferred")) {
                throw new AiException(AiErrorCode.AI_OUTPUT_INVALID, "动态定义桩契约输出键集合须精确为 {inferred}");
            }
            JsonNode inferred = parsed.get("inferred");
            if (!inferred.isTextual() || !InstRuntimeService.isPlainTextValid(inferred.textValue(), false)) {
                throw new AiException(AiErrorCode.AI_OUTPUT_INVALID, "动态定义桩契约 inferred 值不合法");
            }
            ObjectNode out = NF.objectNode();
            out.put("inferred", inferred.textValue());
            return out;
        }

        @Override
        public JsonNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
            ObjectNode copy = ((ObjectNode) canonicalInput).deepCopy();
            copy.put("target_pos", AiCacheFingerprints.stripIdsIfPositionString(copy.get("target_pos").asText()));
            return copy;
        }
    }

    private static List<String> actualFieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private static long queryExecutionRowId(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE ident = ?")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static void lockExecutionRowForUpdate(Connection conn, long rowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, rowId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }
        }
    }

    private static String locateQuoteAsPostValidator(
            SrcRuntimeService srcService,
            Connection conn,
            long executionRowId,
            String executionId,
            List<String> scope,
            String quote
    ) {
        try {
            return srcService.locateQuoteOnConnection(conn, executionRowId, executionId, scope, quote).position();
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.QUOTE_NOT_FOUND || ex.code() == SrcErrorCode.QUOTE_AMBIGUOUS) {
                throw new AiException(AiErrorCode.AI_OUTPUT_INVALID, "引文唯一定位失败: " + ex.getMessage(), ex);
            }
            throw ex;
        } catch (SQLException sqlEx) {
            throw new IllegalStateException("测试定位引文 SQL 失败", sqlEx);
        }
    }

    private static String buildValidComplexBaseStateJson() {
        return """
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01", "r02"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/ai_demo/entry@1", "status": "执行中" },
                    { "execution_id": "r02", "stage": "s2", "entry_type": "def/ai_demo/entry@1", "status": "执行中" }
                  ],
                  "model_instances": [
                    {
                      "instance_key": "inst-solo",
                      "name": "独享通道模型",
                      "provider_key": "prov-solo",
                      "provider_type": "openai",
                      "provider_enabled": true,
                      "model_id": "gpt-4o",
                      "enabled": true,
                      "is_default": true
                    },
                    {
                      "instance_key": "inst-shared-1",
                      "name": "共享通道模型一",
                      "provider_key": "prov-shared",
                      "provider_type": "anthropic",
                      "provider_enabled": true,
                      "model_id": "claude-3-7-sonnet",
                      "enabled": true,
                      "is_default": false
                    },
                    {
                      "instance_key": "inst-shared-2",
                      "name": "共享通道模型二",
                      "provider_key": "prov-shared",
                      "provider_type": "anthropic",
                      "provider_enabled": true,
                      "model_id": "claude-3-5-haiku",
                      "enabled": false,
                      "is_default": false
                    }
                  ],
                  "ai_cache": [
                    {
                      "call_kind": "抽取",
                      "input": %s,
                      "output": { "found": true, "value": "0.5", "quote": "0.5小时" }
                    }
                  ],
                  "ai_call_logs": [
                    {
                      "instance_key": "agy-direct",
                      "provider_type": "agy-cli",
                      "model_id": "gemini-4-carbon-high",
                      "status": "SUCCESS",
                      "prompt": "直调测试提示词",
                      "reply": "直调测试回复"
                    },
                    {
                      "instance_key": "fake-default",
                      "provider_type": "fake-ai",
                      "model_id": "fake-script",
                      "call_kind": "抽取",
                      "prompt_version": "v1",
                      "fingerprint": "%s",
                      "cache_hit": false,
                      "execution_id": "r01",
                      "status": "SUCCESS",
                      "prompt": "[baton-prompt/v1] 抽取\\n{}",
                      "reply": "{\\"found\\":false,\\"result\\":\\"没有\\"}"
                    },
                    {
                      "instance_key": "inst-solo",
                      "provider_type": "openai",
                      "model_id": "gpt-4o",
                      "call_kind": "抽取",
                      "prompt_version": "v1",
                      "fingerprint": "%s",
                      "cache_hit": false,
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "status": "FAILED",
                      "prompt": "[baton-prompt/v1] 抽取\\n{}",
                      "error_message": "FAKE_AI_NO_MATCH"
                    }
                  ]
                }
                """.formatted(DEMO_ENTRY_V1, SAMPLE_EXTRACT_INPUT_JSON, "a".repeat(64), "b".repeat(64));
    }

    private static ObjectNode buildMixedScenarioCallBody(int tid) throws Exception {
        if (tid < 2) {
            // tid 0, 1: 共享合格新指纹甲
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "call_kind": "抽取",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["混合并发合格素材甲"],
                        "field": { "name": "字段甲", "description": "描述甲", "type": { "base": "def/core/text" } },
                        "params": [],
                        "prior_fields": []
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          { "call_kind": "抽取", "reply_json": { "found": true, "value": "值甲", "quote": "素材甲" } }
                        ]
                      }
                    }
                    """);
        }
        if (tid < 4) {
            // tid 2, 3: 共享合格新指纹乙
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "call_kind": "抽取",
                      "execution_id": "r01",
                      "instance_position": "inst/s1[r01]/title",
                      "input": {
                        "materials": ["混合并发合格素材乙"],
                        "field": { "name": "字段乙", "description": "描述乙", "type": { "base": "def/core/text" } },
                        "params": [],
                        "prior_fields": []
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          { "call_kind": "抽取", "reply_json": { "found": false, "result": "没有" } }
                        ]
                      }
                    }
                    """);
        }
        if (tid < 7) {
            // tid 4, 5, 6: AI_OUTPUT_INVALID
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "call_kind": "抽取",
                      "input": {
                        "materials": ["混合并发不合格输出素材-%d"],
                        "field": { "name": "坏输出", "description": "描述", "type": { "base": "def/core/text" } },
                        "params": [],
                        "prior_fields": []
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          { "call_kind": "抽取", "reply_raw": "{bad-output-json" }
                        ]
                      }
                    }
                    """.formatted(tid));
        }
        if (tid < 10) {
            // tid 7, 8, 9: AI_INVOCATION_FAILED
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "call_kind": "抽取",
                      "input": {
                        "materials": ["混合并发调用异常素材-%d"],
                        "field": { "name": "抛错字段", "description": "描述", "type": { "base": "def/core/text" } },
                        "params": [],
                        "prior_fields": []
                      },
                      "fake_ai": {
                        "format": "baton-fake-ai/1",
                        "steps": [
                          { "call_kind": "抽取", "throw_error": "模拟并发网关超时" }
                        ]
                      }
                    }
                    """.formatted(tid));
        }
        // tid 10, 11: FAKE_AI_NO_MATCH
        return (ObjectNode) MAPPER.readTree("""
                {
                  "call_kind": "抽取",
                  "input": {
                    "materials": ["混合并发无匹配素材-%d"],
                    "field": { "name": "无匹配字段", "description": "描述", "type": { "base": "def/core/text" } },
                    "params": [],
                    "prior_fields": []
                  },
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": []
                  }
                }
                """.formatted(tid));
    }

    private static CapturedRun captureCapabilityRun(String capability, String requestJson) throws Exception {
        JsonNode input = MAPPER.readTree(requestJson);
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode response = ctx.call(capability, input);
        JsonNode states = ctx.attachments().get(AiCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        return new CapturedRun(
                capability,
                input,
                (ObjectNode) response,
                (ObjectNode) states.get("before"),
                (ObjectNode) states.get("after")
        );
    }

    private record CapturedRun(
            String capability,
            JsonNode input,
            ObjectNode response,
            ObjectNode before,
            ObjectNode after
    ) {
        Optional<AiStateExpectation.Mismatch> verifyBaseline() {
            return AiStateExpectation.verify(capability, input, response, before, after);
        }
    }

    private static void resetCleanAiTablesWithBuiltins(DataSource dataSource) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            TypeLibraryTestCleaner.clearAiModelTablesIfPresent(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    private static void shutdownAndAwait(ExecutorService pool) {
        pool.shutdownNow();
        try {
            pool.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static Path resolveLangSourceRoot() {
        Set<Path> visited = new HashSet<>();
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null && visited.add(cur)) {
            Path fromRepoRoot = cur.resolve("server/src/main/java/me/mzj/baton/lang");
            if (Files.isDirectory(fromRepoRoot)) {
                return fromRepoRoot;
            }
            Path fromServerDir = cur.resolve("src/main/java/me/mzj/baton/lang");
            if (Files.isDirectory(fromServerDir)) {
                return fromServerDir;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("未能定位 server/src/main/java/me/mzj/baton/lang 源码目录");
    }

    private static InvalidStateCase mutatedState(
            String label,
            String baseJson,
            Consumer<ObjectNode> mutator
    ) throws Exception {
        ObjectNode copy = (ObjectNode) MAPPER.readTree(baseJson);
        mutator.accept(copy);
        return new InvalidStateCase(label, copy.toString());
    }

    private record InvalidStateCase(String label, String stateJson) {
    }

    private record TamperCheck(String label, Callable<Optional<String>> verifier) {
    }
}
