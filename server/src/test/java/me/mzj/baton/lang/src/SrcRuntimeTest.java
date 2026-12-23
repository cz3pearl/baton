package me.mzj.baton.lang.src;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.SrcCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.ExecutionRecord;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.PrepareExecutionResult;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.src.state.SrcStateExpectation;
import me.mzj.baton.lang.src.state.SrcStateExpectation.Mismatch;
import me.mzj.baton.lang.src.state.SrcStateExporter;
import me.mzj.baton.lang.src.state.SrcStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 4.1 素材文档运行核心、前后状态预置/导出/核对与双端共享并发单元测试：
 * <ol>
 *   <li>H2 物理约束反向验证（{@link RunMaterialDocConstraintVerification} 全部 8 项）；</li>
 *   <li>{@code TC-SRC} 全量 82 条用例通过且响应规范 JSON 键序逐字节一致；</li>
 *   <li>跨执行交错 {@code state.material_docs}、{@code state.executions} 可选携带 {@code plan} 与
 *       {@code !stateKeyPresent} 空库读回 / 脏数据源抛 {@link IllegalStateException} 验证；</li>
 *   <li>前置 {@code state} 33 项全类单点反例（含 {@code state.designs} 触发 {@code DbStorageException}
 *       与列宽超长 {@code SQLException} 均包装为 {@link StateRejectedException} 原子回滚零残留并转抛 {@link CapabilityInputException}）；</li>
 *   <li>{@link SrcStateExpectation} 后状态篡改与响应/快照键序打乱反例（含旧文档 {@code replaced_by} 排到 {@code content} 之后）；</li>
 *   <li>跨能力串联与同执行多线程 {@code FOR UPDATE} 并发登记连续 {@code doc_no} 不变量测试。</li>
 * </ol>
 */
class SrcRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MINIMAL_ITEM_V1 = """
            {
              "identifier": "def/a/item",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "条目",
              "sentence": "{title}",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" }
              ]
            }
            """;

    @Test
    void runMaterialDocConstraintsPassOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = RunMaterialDocConstraintVerification.verifyAll(sandbox.dataSource(), "H2");
            assertThat(summary).contains("H2 run_material_doc 物理约束反向核对全部通过");
        }
    }

    @Test
    void tcSrcAll82CasesPassAndMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = SrcRuntimeTest.class.getResourceAsStream("/lang/TC-SRC.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-SRC.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-SRC");
        assertThat(group.cases()).hasSize(82);

        CaseRunner runner = CaseRunner.createDefault();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 执行失败: " + result.failureReason())
                    .isTrue();
            assertThat(result.actualResponse()).isNotNull();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 响应 JSON 对象各层字段插入顺序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }
    }

    @Test
    void stateSeederSupportsInterleavedDocsOptionalPlanAndChecksDirtyDataSourceWhenStateAbsent() throws Exception {
        // 1. 先用一个沙盒由 prepareExecution 生成合法的 baton-plan/1 快照
        ObjectNode validPlan;
        try (H2SandboxDatabase planSandbox = H2SandboxDatabase.open(true)) {
            SrcStateSeeder.seed(
                    planSandbox.dataSource(),
                    MAPPER.readTree("{\"finalized\":[" + MINIMAL_ITEM_V1 + "]}"),
                    true,
                    SrcCapabilities.LIST_DOCS
            );
            PrepareExecutionResult prep = new LinkRuntimeService(planSandbox.dataSource())
                    .prepareExecution("s1", "def/a/item@1");
            assertThat(prep.linked()).isTrue();
            validPlan = prep.plan();
        }

        // 2. 构造 r01（已就绪 + 带 plan）与 r02（已就绪 + 不带 plan），且 material_docs 按 r02/d1 -> r01/d1 -> r02/d2 -> r01/d2 -> r01/d3 交错排列
        ObjectNode interleavedState = (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01", "r02"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪" },
                    { "execution_id": "r02", "stage": "s2", "entry_type": "def/a/item@1", "status": "已就绪" }
                  ],
                  "material_docs": [
                    { "execution_id": "r02", "doc": "src/d1", "doc_no": 1, "source": "原始数据", "content": "执行二旧文档" },
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "执行一旧文档A😀" },
                    { "execution_id": "r02", "doc": "src/d2", "source": "原始数据", "replaces_doc": "src/d1", "content": "执行二新文档" },
                    { "execution_id": "r01", "doc": "src/d2", "source": "用户补充", "content": "执行一用户补充" },
                    { "execution_id": "r01", "doc": "src/d3", "source": "原始数据", "replaces_doc": "src/d1", "content": "执行一新文档" }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1));
        ((ObjectNode) interleavedState.path("executions").get(0)).set("plan", validPlan);

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            ObjectNode exported = SrcStateSeeder.seed(
                    sandbox.dataSource(),
                    interleavedState,
                    true,
                    SrcCapabilities.LIST_DOCS
            );
            assertThat(exported.path("executions").get(0).has("plan")).isTrue();
            assertThat(exported.path("executions").get(1).has("plan")).isFalse();

            JsonNode docs = exported.path("material_docs");
            assertThat(docs).hasSize(5);
            assertThat(docs)
                    .extracting(n -> n.path("execution_id").asText() + ":" + n.path("doc").asText())
                    .containsExactly("r01:src/d1", "r01:src/d2", "r01:src/d3", "r02:src/d1", "r02:src/d2");
            assertThat(docs.get(0).path("replaced_by").asText()).isEqualTo("src/d3");
            assertThat(docs.get(0).path("char_count").asInt()).isEqualTo(8);
            assertThat(docs.get(2).path("replaces_doc").asText()).isEqualTo("src/d1");
            assertThat(docs.get(3).path("replaced_by").asText()).isEqualTo("src/d2");
            assertThat(docs.get(4).path("replaces_doc").asText()).isEqualTo("src/d1");
        }

        // 3. !stateKeyPresent：空库（仅预置内置类型）读回往返通过；脏数据源残留行精确抛 IllegalStateException
        try (H2SandboxDatabase cleanSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode emptyActual = SrcStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    SrcCapabilities.LIST_DOCS
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(emptyActual))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(SrcStateExporter.emptyState()));

            try (Connection conn = cleanSandbox.dataSource().getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'GENERAL')");
            }
            assertThatThrownBy(() -> SrcStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    SrcCapabilities.LIST_DOCS
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未清理残留数据");
        }
    }

    @Test
    void stateSeederRejectsAllSinglePointInvalidPreStatesRollsBackCleanlyAndPropagatesCapabilityInputException()
            throws Exception {
        String baseValidWithTwoDocs = """
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "doc_no": 1, "source": "原始数据", "content": "首份原始数据" },
                    { "execution_id": "r01", "doc": "src/d2", "doc_no": 2, "source": "用户补充", "content": "次份用户补充" }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1);

        // 先确认基线状态自身 100% 合法可落库（证明后续每个反例均为严格单点改动）
        try (H2SandboxDatabase baseCheck = H2SandboxDatabase.open(true)) {
            ObjectNode okBase = SrcStateSeeder.seed(
                    baseCheck.dataSource(),
                    MAPPER.readTree(baseValidWithTwoDocs),
                    true,
                    SrcCapabilities.LIST_DOCS
            );
            assertThat(okBase.path("material_docs")).hasSize(2);
        }

        String over128DesignName = "设".repeat(129);
        String over1000DesignDesc = "述".repeat(1001);

        List<InvalidStateCase> cases = new ArrayList<>();
        // 1. state 顶层非对象与未知键 / corrupted_finalized
        cases.add(new InvalidStateCase("01-state-null", "null"));
        cases.add(new InvalidStateCase("02-state-array", "[]"));
        cases.add(new InvalidStateCase("03-unknown-top-key", "{\"extra\": 1}"));
        cases.add(new InvalidStateCase("04-corrupted-finalized", "{\"corrupted_finalized\": []}"));

        // 2. state.executions "已创建" 态携带 plan
        cases.add(new InvalidStateCase("05-created-exec-with-plan", """
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": {} }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1)));

        // 3. state.designs / state.finalized 触发列宽 SQLException 与 DbStorageException(REFERENCE_UNRESOLVED)
        ObjectNode overlongNameState = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        overlongNameState.putArray("designs").addObject().put("name", over128DesignName);
        cases.add(new InvalidStateCase("06-design-name-over-128", overlongNameState.toString()));

        ObjectNode overlongDescState = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        overlongDescState.putArray("designs").addObject()
                .put("name", "说明超长设计")
                .put("description", over1000DesignDesc);
        cases.add(new InvalidStateCase("07-design-desc-over-1000", overlongDescState.toString()));

        cases.add(new InvalidStateCase("08-draft-unresolved-external-ref", """
                {
                  "finalized": [%s],
                  "designs": [
                    {
                      "name": "未解析引用设计",
                      "types": [
                        {
                          "identifier": "def/a/bad_draft",
                          "name": "坏草稿",
                          "sentence": "{x}",
                          "fields": [
                            { "identifier": "x", "name": "外部", "quantity": "必填", "type": "def/ext/missing@1" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1)));

        // 4. state.material_docs 容器类型与元素结构/键白名单反例
        ObjectNode docsNull = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        docsNull.putNull("material_docs");
        cases.add(new InvalidStateCase("09-material-docs-null", docsNull.toString()));

        ObjectNode docsNotArray = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        docsNotArray.putObject("material_docs");
        cases.add(new InvalidStateCase("10-material-docs-not-array", docsNotArray.toString()));

        ObjectNode elemNotObj = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ArrayNode) elemNotObj.get("material_docs")).set(0, MAPPER.getNodeFactory().textNode("src/d1"));
        cases.add(new InvalidStateCase("11-doc-elem-not-object", elemNotObj.toString()));

        ObjectNode elemEmptyObj = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ArrayNode) elemEmptyObj.get("material_docs")).set(0, MAPPER.createObjectNode());
        cases.add(new InvalidStateCase("12-doc-elem-empty-object", elemEmptyObj.toString()));

        ObjectNode propNull = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) propNull.path("material_docs").get(0)).putNull("replaces_doc");
        cases.add(new InvalidStateCase("13-doc-prop-null", propNull.toString()));

        ObjectNode unknownKeyCharCount = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) unknownKeyCharCount.path("material_docs").get(0)).put("char_count", 6);
        cases.add(new InvalidStateCase("14a-doc-unknown-key-char-count", unknownKeyCharCount.toString()));

        ObjectNode unknownKeyReplacedBy = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) unknownKeyReplacedBy.path("material_docs").get(0)).put("replaced_by", "src/d2");
        cases.add(new InvalidStateCase("14b-doc-unknown-key-replaced-by", unknownKeyReplacedBy.toString()));

        ObjectNode missingContent = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) missingContent.path("material_docs").get(0)).remove("content");
        cases.add(new InvalidStateCase("15-doc-missing-required-content", missingContent.toString()));

        // 5. execution_id、doc、doc_no、连续序号、source、content 与替换链单点反例
        ObjectNode unknownExec = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) unknownExec.path("material_docs").get(1)).put("execution_id", "r99");
        cases.add(new InvalidStateCase("16-doc-execution-not-in-state", unknownExec.toString()));

        ObjectNode docWithRange = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) docWithRange.path("material_docs").get(0)).put("doc", "src/d1/1~2");
        cases.add(new InvalidStateCase("17a-doc-with-range", docWithRange.toString()));

        ObjectNode docZero = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) docZero.path("material_docs").get(0)).remove("doc_no");
        ((ObjectNode) docZero.path("material_docs").get(0)).put("doc", "src/d0");
        cases.add(new InvalidStateCase("17b-doc-zero", docZero.toString()));

        ObjectNode docNoBoolean = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) docNoBoolean.path("material_docs").get(0)).put("doc_no", true);
        cases.add(new InvalidStateCase("18a-doc-no-boolean", docNoBoolean.toString()));

        ObjectNode docNoMismatch = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) docNoMismatch.path("material_docs").get(0)).put("doc_no", 2);
        cases.add(new InvalidStateCase("18b-doc-no-mismatch", docNoMismatch.toString()));

        ObjectNode seqStartsAt2 = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ArrayNode) seqStartsAt2.get("material_docs")).remove(0);
        cases.add(new InvalidStateCase("19a-doc-seq-starts-at-2", seqStartsAt2.toString()));

        ObjectNode seqGap = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) seqGap.path("material_docs").get(1)).put("doc", "src/d3").put("doc_no", 3);
        cases.add(new InvalidStateCase("19b-doc-seq-gap-d1-d3", seqGap.toString()));

        ObjectNode seqDescending = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        JsonNode firstDoc = seqDescending.path("material_docs").get(0).deepCopy();
        JsonNode secondDoc = seqDescending.path("material_docs").get(1).deepCopy();
        ((ArrayNode) seqDescending.get("material_docs")).set(0, secondDoc);
        ((ArrayNode) seqDescending.get("material_docs")).set(1, firstDoc);
        cases.add(new InvalidStateCase("19c-doc-seq-descending-d2-d1", seqDescending.toString()));

        ObjectNode badSource = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) badSource.path("material_docs").get(0)).put("source", "外部导入");
        cases.add(new InvalidStateCase("20-doc-source-invalid", badSource.toString()));

        ObjectNode emptyContent = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) emptyContent.path("material_docs").get(0)).put("content", "");
        cases.add(new InvalidStateCase("21a-doc-content-empty", emptyContent.toString()));

        ObjectNode blankContent = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) blankContent.path("material_docs").get(0)).put("content", " \t\r\n\u00A0\u3000");
        cases.add(new InvalidStateCase("21b-doc-content-whitespace-only", blankContent.toString()));

        ObjectNode nulContent = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) nulContent.path("material_docs").get(0)).put("content", "含空字符\u0000正文");
        cases.add(new InvalidStateCase("21c-doc-content-with-nul", nulContent.toString()));

        ObjectNode suppWithReplaces = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) suppWithReplaces.path("material_docs").get(1)).put("replaces_doc", "src/d1");
        cases.add(new InvalidStateCase("22-user-supplement-with-replaces-doc", suppWithReplaces.toString()));

        ObjectNode replacesSelf = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) replacesSelf.path("material_docs").get(0)).put("replaces_doc", "src/d1");
        cases.add(new InvalidStateCase("23a-replaces-doc-self", replacesSelf.toString()));

        ObjectNode replacesForward = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ObjectNode) replacesForward.path("material_docs").get(0)).put("replaces_doc", "src/d2");
        cases.add(new InvalidStateCase("23b-replaces-doc-forward", replacesForward.toString()));

        ObjectNode replacesSupplementTarget = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ArrayNode) replacesSupplementTarget.get("material_docs")).addObject()
                .put("execution_id", "r01")
                .put("doc", "src/d3")
                .put("source", "原始数据")
                .put("replaces_doc", "src/d2")
                .put("content", "试图替换用户补充文档");
        cases.add(new InvalidStateCase("24-replaces-target-is-user-supplement", replacesSupplementTarget.toString()));

        ObjectNode replacesTwice = (ObjectNode) MAPPER.readTree(baseValidWithTwoDocs);
        ((ArrayNode) replacesTwice.get("material_docs")).addObject()
                .put("execution_id", "r01")
                .put("doc", "src/d3")
                .put("source", "原始数据")
                .put("replaces_doc", "src/d1")
                .put("content", "首次替换d1");
        ((ArrayNode) replacesTwice.get("material_docs")).addObject()
                .put("execution_id", "r01")
                .put("doc", "src/d4")
                .put("source", "原始数据")
                .put("replaces_doc", "src/d1")
                .put("content", "二次替换d1");
        cases.add(new InvalidStateCase("25-replaces-same-old-doc-twice", replacesTwice.toString()));

        assertThat(cases).hasSize(33);

        CapabilityRegistry registry = DefaultCapabilities.registry();
        String expectedEmptyText = CanonicalJsonPrinter.printJsonNode(SrcStateExporter.emptyState());
        for (InvalidStateCase tc : cases) {
            JsonNode stateNode = MAPPER.readTree(tc.stateJson());
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> SrcStateSeeder.seed(
                        sandbox.dataSource(),
                        stateNode,
                        true,
                        SrcCapabilities.LIST_DOCS
                ))
                        .as("反例 [" + tc.label() + "] SrcStateSeeder.seed 必须抛出 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);

                // 验证事务完整回滚零残留
                ObjectNode afterRollback = SrcStateExporter.read(sandbox.dataSource());
                assertThat(CanonicalJsonPrinter.printJsonNode(afterRollback))
                        .as("反例 [" + tc.label() + "] 回滚后数据库必须零残留")
                        .isEqualTo(expectedEmptyText);
            }

            ObjectNode fullInput = MAPPER.createObjectNode();
            fullInput.set("state", stateNode);
            fullInput.put("execution_id", "r01");
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(SrcCapabilities.LIST_DOCS, fullInput))
                    .as("反例 [" + tc.label() + "] 经 SrcCapabilities 调用必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    @Test
    void postStateExpectationCatchesStateAndKeyOrderMutations() throws Exception {
        ObjectNode baseBefore;
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            baseBefore = SrcStateSeeder.seed(sandbox.dataSource(), MAPPER.readTree("""
                    {
                      "finalized": [%s],
                      "allocated_ids": ["r01", "r02"],
                      "executions": [
                        { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" },
                        { "execution_id": "r02", "stage": "s2", "entry_type": "def/a/item@1", "status": "已创建" }
                      ],
                      "material_docs": [
                        { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "甲乙丙丁" },
                        { "execution_id": "r02", "doc": "src/d1", "source": "原始数据", "content": "执行二文档" }
                      ]
                    }
                    """.formatted(MINIMAL_ITEM_V1)), true, SrcCapabilities.REGISTER_DOC);
        }

        // 基线正例 1：在 r01 上带 replaces_doc 登记 src/d2（插在 r01 分组末尾即 index=1，排在 r02:src/d1 之前，且旧文档 replaced_by 在 content 之前）
        ObjectNode regInput = (ObjectNode) MAPPER.readTree("""
                {"execution_id": "r01", "source": "原始数据", "replaces_doc": "src/d1", "content": "新原文"}
                """);
        ObjectNode regOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "doc": {
                      "doc": "src/d2",
                      "doc_no": 2,
                      "execution_id": "r01",
                      "source": "原始数据",
                      "char_count": 3,
                      "replaces_doc": "src/d1",
                      "content": "新原文"
                    }
                  }
                }
                """);
        ObjectNode validAfterReg = baseBefore.deepCopy();
        ArrayNode validAfterDocs = (ArrayNode) validAfterReg.get("material_docs");
        validAfterDocs.set(0, MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "doc": "src/d1",
                  "doc_no": 1,
                  "source": "原始数据",
                  "char_count": 4,
                  "replaced_by": "src/d2",
                  "content": "甲乙丙丁"
                }
                """));
        validAfterDocs.insert(1, MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "doc": "src/d2",
                  "doc_no": 2,
                  "source": "原始数据",
                  "char_count": 3,
                  "replaces_doc": "src/d1",
                  "content": "新原文"
                }
                """));
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, validAfterReg))
                .isEmpty();

        // 1. 篡改 after.library
        ObjectNode mutatedLib = validAfterReg.deepCopy();
        ((ArrayNode) mutatedLib.path("library").path("designs"))
                .add(MAPPER.readTree("{\"name\":\"偷改设计\",\"status\":\"进行中\"}"));
        Optional<Mismatch> mLib = SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, mutatedLib);
        assertThat(mLib).isPresent();
        assertThat(mLib.get().summary()).contains("类型库状态");

        // 2. 篡改 after.executions
        ObjectNode mutatedExec = validAfterReg.deepCopy();
        ((ObjectNode) mutatedExec.path("executions").get(0)).put("status", "执行中");
        Optional<Mismatch> mExec = SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, mutatedExec);
        assertThat(mExec).isPresent();
        assertThat(mExec.get().summary()).contains("执行主表状态");

        // 3. 只读能力（read_doc / list_docs）与恒拒绝能力（update_doc / delete_doc 报 MATERIAL_DOC_IMMUTABLE）后篡改 material_docs
        ObjectNode readSliceIn = (ObjectNode) MAPPER.readTree("{\"execution_id\":\"r01\",\"position\":\"src/d1/2~3\"}");
        ObjectNode readSliceOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "doc": "src/d1",
                    "position": "src/d1/2~3",
                    "source": "原始数据",
                    "char_count": 4,
                    "start": 2,
                    "end": 3,
                    "slice_length": 2,
                    "text": "乙丙"
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.READ_DOC, readSliceIn, readSliceOk, baseBefore, baseBefore.deepCopy()))
                .isEmpty();
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.READ_DOC, readSliceIn, readSliceOk, baseBefore, validAfterReg))
                .isPresent();

        ObjectNode listOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "execution_id": "r01",
                    "docs": [
                      { "doc": "src/d1", "doc_no": 1, "source": "原始数据", "char_count": 4 }
                    ]
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LIST_DOCS, MAPPER.createObjectNode(), listOk, baseBefore, baseBefore.deepCopy()))
                .isEmpty();
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LIST_DOCS, MAPPER.createObjectNode(), listOk, baseBefore, validAfterReg))
                .isPresent();

        ObjectNode immutableErr = (ObjectNode) MAPPER.readTree("{\"error\":\"MATERIAL_DOC_IMMUTABLE\"}");
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.UPDATE_DOC, MAPPER.createObjectNode(), immutableErr, baseBefore, baseBefore.deepCopy()))
                .isEmpty();
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.UPDATE_DOC, MAPPER.createObjectNode(), immutableErr, baseBefore, validAfterReg))
                .isPresent();
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.DELETE_DOC, MAPPER.createObjectNode(), immutableErr, baseBefore, validAfterReg))
                .isPresent();

        // 4. update_doc / delete_doc 假造返回 ok
        ObjectNode fakeOk = (ObjectNode) MAPPER.readTree("{\"ok\":{}}");
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.UPDATE_DOC, MAPPER.createObjectNode(), fakeOk, baseBefore, baseBefore.deepCopy()))
                .isPresent();
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.DELETE_DOC, MAPPER.createObjectNode(), fakeOk, baseBefore, baseBefore.deepCopy()))
                .isPresent();

        // 5. register_doc 后篡改 after.allocated_ids
        ObjectNode mutatedAlloc = validAfterReg.deepCopy();
        ((ArrayNode) mutatedAlloc.get("allocated_ids")).add("r03");
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, mutatedAlloc))
                .isPresent();

        // 6. register_doc 带 replaces_doc 后漏标旧文档 replaced_by
        ObjectNode missingReplacedBy = validAfterReg.deepCopy();
        ((ObjectNode) missingReplacedBy.path("material_docs").get(0)).remove("replaced_by");
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, missingReplacedBy))
                .isPresent();

        // 7. register_doc 后漏插新文档，或跨执行排序错位（r01:src/d2 被放到 r02:src/d1 后面）
        ObjectNode missingNewDoc = validAfterReg.deepCopy();
        ((ArrayNode) missingNewDoc.get("material_docs")).remove(1);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, missingNewDoc))
                .isPresent();

        ObjectNode wrongCrossExecOrder = validAfterReg.deepCopy();
        ArrayNode misorderedDocs = (ArrayNode) wrongCrossExecOrder.get("material_docs");
        JsonNode r01Doc2 = misorderedDocs.remove(1);
        misorderedDocs.add(r01Doc2);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, wrongCrossExecOrder))
                .isPresent();

        // 8. 值完全相等但打乱 ok.doc / read_doc ok / list_docs ok.docs[*] / after.material_docs[*] 键序
        ObjectNode wrongRegDocKeyOrder = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "doc": {
                      "execution_id": "r01",
                      "doc": "src/d2",
                      "doc_no": 2,
                      "source": "原始数据",
                      "char_count": 3,
                      "replaces_doc": "src/d1",
                      "content": "新原文"
                    }
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, wrongRegDocKeyOrder, baseBefore, validAfterReg))
                .isPresent();

        ObjectNode wrongReadKeyOrder = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "position": "src/d1/2~3",
                    "doc": "src/d1",
                    "source": "原始数据",
                    "char_count": 4,
                    "start": 2,
                    "end": 3,
                    "slice_length": 2,
                    "text": "乙丙"
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.READ_DOC, readSliceIn, wrongReadKeyOrder, baseBefore, baseBefore.deepCopy()))
                .isPresent();

        ObjectNode wrongListItemKeyOrder = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "execution_id": "r01",
                    "docs": [
                      { "doc_no": 1, "doc": "src/d1", "source": "原始数据", "char_count": 4 }
                    ]
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LIST_DOCS, MAPPER.createObjectNode(), wrongListItemKeyOrder, baseBefore, baseBefore.deepCopy()))
                .isPresent();

        // 旧文档 replaced_by 被误放到 content 之后（值完全相等，仅键序违规）
        ObjectNode replacedByAfterContent = validAfterReg.deepCopy();
        ((ArrayNode) replacedByAfterContent.get("material_docs")).set(0, MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "doc": "src/d1",
                  "doc_no": 1,
                  "source": "原始数据",
                  "char_count": 4,
                  "content": "甲乙丙丁",
                  "replaced_by": "src/d2"
                }
                """));
        Optional<Mismatch> mKeyOrder = SrcStateExpectation.verify(
                SrcCapabilities.REGISTER_DOC, regInput, regOk, baseBefore, replacedByAfterContent);
        assertThat(mKeyOrder).isPresent();
        assertThat(mKeyOrder.get().summary()).contains("键序");
    }

    @Test
    void crossCapabilityChainAndConcurrentRegisterDocMaintainImmutabilityAndContiguousDocNumbersOnH2()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            SrcStateSeeder.seed(
                    ds,
                    MAPPER.readTree("{\"finalized\":[" + MINIMAL_ITEM_V1 + "]}"),
                    true,
                    SrcCapabilities.REGISTER_DOC
            );

            LinkRuntimeService linkService = new LinkRuntimeService(ds);
            SrcRuntimeService srcService = new SrcRuntimeService(ds);

            ExecutionRecord exec = linkService.createExecution("stage_src", "def/a/item@1");
            assertThat(exec.executionId()).isEqualTo("r01");

            MaterialDocRecord d1 = srcService.registerDoc("r01", "原始数据", "A😀𠀀初版\n", null);
            assertThat(d1.doc()).isEqualTo("src/d1");
            assertThat(d1.charCount()).isEqualTo(6);

            MaterialDocRecord d2 = srcService.registerDoc("r01", "原始数据", "二版🚀修订", "src/d1");
            assertThat(d2.doc()).isEqualTo("src/d2");
            assertThat(d2.replacesDoc()).isEqualTo("src/d1");
            assertThat(d2.charCount()).isEqualTo(5);

            MaterialDocRecord d3 = srcService.registerDoc("r01", "用户补充", "补充口径\t\"自然月\"", null);
            assertThat(d3.doc()).isEqualTo("src/d3");
            assertThat(d3.charCount()).isEqualTo(10);

            for (String doc : List.of("src/d1", "src/d2", "src/d3")) {
                assertThatThrownBy(() -> srcService.updateDoc("r01", doc, "试图篡改"))
                        .isInstanceOf(SrcException.class)
                        .extracting(e -> ((SrcException) e).code())
                        .isEqualTo(SrcErrorCode.MATERIAL_DOC_IMMUTABLE);
                assertThatThrownBy(() -> srcService.deleteDoc("r01", doc))
                        .isInstanceOf(SrcException.class)
                        .extracting(e -> ((SrcException) e).code())
                        .isEqualTo(SrcErrorCode.MATERIAL_DOC_IMMUTABLE);
            }

            MaterialReadResult readOld = srcService.readDoc("r01", "src/d1/2~3");
            assertThat(readOld.text()).isEqualTo("😀𠀀");
            assertThat(readOld.sliceLength()).isEqualTo(2);
            assertThat(readOld.replacedBy()).isEqualTo("src/d2");

            MaterialReadResult readNew = srcService.readDoc("r01", "src/d2/3~5");
            assertThat(readNew.text()).isEqualTo("🚀修订");
            assertThat(readNew.replacesDoc()).isEqualTo("src/d1");
            assertThat(readNew.replacedBy()).isNull();

            List<MaterialDocSummary> listed = srcService.listDocs("r01");
            assertThat(listed).hasSize(3);
            assertThat(listed).extracting(MaterialDocSummary::doc).containsExactly("src/d1", "src/d2", "src/d3");
            assertThat(listed.get(0).replacedBy()).isEqualTo("src/d2");
            assertThat(listed.get(1).replacesDoc()).isEqualTo("src/d1");
        }

        try (H2SandboxDatabase concSandbox = H2SandboxDatabase.open(false)) {
            String summary = verifyConcurrentRegisterDoc(concSandbox.dataSource(), 16, 8, "H2");
            assertThat(summary).contains("并发登记严格连续唯一");
        }
    }

    @Test
    void tcSrcLocAll39CasesPassMatchCanonicalKeyOrderAndRoundtripReadDoc() throws Exception {
        CaseGroupFile group;
        try (InputStream in = SrcRuntimeTest.class.getResourceAsStream("/lang/TC-SRC-LOC.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-SRC-LOC.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-SRC-LOC");
        assertThat(group.cases()).hasSize(39);

        CapabilityRegistry registry = DefaultCapabilities.registry();
        CaseRunner runner = CaseRunner.createDefault();
        int okCaseCount = 0;
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 执行失败: " + result.failureReason())
                    .isTrue();
            assertThat(result.actualResponse()).isNotNull();
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 响应 JSON 对象各层字段插入顺序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            if (item.expect().has("ok")) {
                okCaseCount++;
                String position = result.actualResponse().path("ok").path("position").asText();
                ObjectNode readInput = MAPPER.createObjectNode();
                if (item.input().has("state")) {
                    readInput.set("state", item.input().get("state").deepCopy());
                }
                readInput.put("execution_id", item.input().path("execution_id").asText());
                readInput.put("position", position);

                JsonNode readResp = registry.newCallContext().call(SrcCapabilities.READ_DOC, readInput);
                assertThat(readResp.has("ok"))
                        .as("正例 " + item.id() + " 定位位置 " + position + " 调用 src.read_doc 应成功返回 ok")
                        .isTrue();
                assertThat(readResp.path("ok").path("text").asText())
                        .as("正例 " + item.id() + " 经 src.read_doc 读回的原文切片须与输入 quote 逐字一致")
                        .isEqualTo(item.input().path("quote").asText());
            }
        }
        assertThat(okCaseCount).isEqualTo(11);
    }

    @Test
    void locateQuoteAndResultRecordCoverDirectJavaApiBoundaries() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            SrcStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01", "r02"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" },
                                { "execution_id": "r02", "stage": "s2", "entry_type": "def/a/item@1", "status": "已创建" }
                              ]
                            }
                            """.formatted(MINIMAL_ITEM_V1)),
                    true,
                    SrcCapabilities.LOCATE_QUOTE
            );

            SrcRuntimeService service = new SrcRuntimeService(ds);

            // 1. 纯空白、换行符、制表符与含英文双引号多行引文精确命中及 readDoc 往返
            MaterialDocRecord d1 = service.registerDoc(
                    "r01",
                    "原始数据",
                    "首行\n  \t段落一：\"核心口径\"\r\n末行",
                    null
            );
            assertThat(d1.doc()).isEqualTo("src/d1");

            QuoteLocationResult wsLoc = service.locateQuote("r01", List.of("src/d1"), "\n  \t");
            assertThat(wsLoc.position()).isEqualTo("src/d1/3~6");
            assertThat(wsLoc.doc()).isEqualTo("src/d1");
            assertThat(wsLoc.start()).isEqualTo(3);
            assertThat(wsLoc.end()).isEqualTo(6);
            assertThat(wsLoc.quote()).isEqualTo("\n  \t");
            assertThat(service.readDoc("r01", wsLoc.position()).text()).isEqualTo("\n  \t");

            String multilineQuoted = "段落一：\"核心口径\"\r\n末行";
            QuoteLocationResult mlLoc = service.locateQuote("r01", List.of("src/d1"), multilineQuoted);
            assertThat(mlLoc.position()).isEqualTo("src/d1/7~20");
            assertThat(service.readDoc("r01", mlLoc.position()).text()).isEqualTo(multilineQuoted);

            // 2. 已被新文档替换的历史旧文档（replaces_doc / replaced_by）引文定位追溯（R4）
            MaterialDocRecord d2 = service.registerDoc("r01", "原始数据", "新版替代正文，完全不同", "src/d1");
            assertThat(d2.replacesDoc()).isEqualTo("src/d1");

            QuoteLocationResult oldWholeLoc = service.locateQuote("r01", List.of("src/d1"), "\"核心口径\"");
            assertThat(oldWholeLoc.position()).isEqualTo("src/d1/11~16");
            MaterialReadResult readReplacedWhole = service.readDoc("r01", oldWholeLoc.position());
            assertThat(readReplacedWhole.text()).isEqualTo("\"核心口径\"");
            assertThat(readReplacedWhole.replacedBy()).isEqualTo("src/d2");

            QuoteLocationResult oldSliceLoc = service.locateQuote("r01", List.of("src/d1/2~10"), "行\n  \t段");
            assertThat(oldSliceLoc.position()).isEqualTo("src/d1/2~7");
            MaterialReadResult readReplacedSlice = service.readDoc("r01", oldSliceLoc.position());
            assertThat(readReplacedSlice.text()).isEqualTo("行\n  \t段");
            assertThat(readReplacedSlice.replacedBy()).isEqualTo("src/d2");

            // 3. 四字节增补平面字符首尾单码点与子片段内纯增补平面引文绝对码点换算
            // 码点序列：1:😀, 2:中, 3:𠀀, 4:😀, 5:𠀀, 6:尾, 7:🚀（共 7 个码点，UTF-16 长度为 12）
            MaterialDocRecord d3 = service.registerDoc("r01", "原始数据", "😀中𠀀😀𠀀尾🚀", null);
            assertThat(d3.doc()).isEqualTo("src/d3");
            assertThat(d3.charCount()).isEqualTo(7);

            QuoteLocationResult headEmoji = service.locateQuote("r01", List.of("src/d3/1~3"), "😀");
            assertThat(headEmoji.position()).isEqualTo("src/d3/1~1");
            assertThat(service.readDoc("r01", headEmoji.position()).text()).isEqualTo("😀");

            QuoteLocationResult tailEmoji = service.locateQuote("r01", List.of("src/d3"), "🚀");
            assertThat(tailEmoji.position()).isEqualTo("src/d3/7~7");
            assertThat(service.readDoc("r01", tailEmoji.position()).text()).isEqualTo("🚀");

            QuoteLocationResult midSuppPair = service.locateQuote("r01", List.of("src/d3/3~6"), "😀𠀀");
            assertThat(midSuppPair.position()).isEqualTo("src/d3/4~5");
            assertThat(midSuppPair.start()).isEqualTo(4);
            assertThat(midSuppPair.end()).isEqualTo(5);
            assertThat(service.readDoc("r01", midSuppPair.position()).text()).isEqualTo("😀𠀀");

            // 4. "ababa" 自重叠与重叠 scope 窗口去重
            service.registerDoc("r02", "原始数据", "ababa", null);
            assertThatThrownBy(() -> service.locateQuote("r02", List.of("src/d1"), "aba"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.QUOTE_AMBIGUOUS);

            QuoteLocationResult lockedFirst = service.locateQuote("r02", List.of("src/d1/1~4"), "aba");
            assertThat(lockedFirst.position()).isEqualTo("src/d1/1~3");

            QuoteLocationResult dedupOverlap = service.locateQuote(
                    "r02",
                    List.of("src/d1/1~4", "src/d1/1~3"),
                    "aba"
            );
            assertThat(dedupOverlap.position()).isEqualTo("src/d1/1~3");

            // 5. 直接 Java API 防御边界
            assertThatThrownBy(() -> service.locateQuote(null, List.of("src/d1"), "a"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.EXECUTION_ID_INVALID);
            assertThatThrownBy(() -> service.locateQuote("r01", null, "首"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.FORMAT_STRUCTURE_INVALID);
            assertThatThrownBy(() -> service.locateQuote("r01", List.of(), "首"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.FORMAT_STRUCTURE_INVALID);
            assertThatThrownBy(() -> service.locateQuote("r01", Arrays.asList("src/d1", null), "首"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.MATERIAL_POSITION_INVALID);
            assertThatThrownBy(() -> service.locateQuote("r01", List.of("src/d1"), null))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.QUOTE_INVALID);
            assertThatThrownBy(() -> service.locateQuote("r01", List.of("src/d1"), ""))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.QUOTE_INVALID);
            assertThatThrownBy(() -> service.locateQuote("r01", List.of("src/d1"), "首\0行"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.QUOTE_INVALID);

            String over32ExecId = "r" + "a".repeat(32);
            assertThat(over32ExecId).hasSize(33);
            assertThatThrownBy(() -> service.locateQuote(over32ExecId, List.of("src/d1"), "首"))
                    .isInstanceOf(SrcException.class)
                    .extracting(e -> ((SrcException) e).code())
                    .isEqualTo(SrcErrorCode.EXECUTION_NOT_FOUND);
        }

        // 6. QuoteLocationResult 紧凑构造器全部不变量违规反例
        QuoteLocationResult validRecord = new QuoteLocationResult("src/d1/2~3", "src/d1", 2, 3, "😀𠀀");
        assertThat(validRecord.position()).isEqualTo("src/d1/2~3");

        assertThatThrownBy(() -> new QuoteLocationResult(null, "src/d1", 1, 1, "甲"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~1", null, 1, 1, "甲"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~1", "src/d1", 1, 1, null))
                .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> new QuoteLocationResult("src/d0/1~1", "src/d0", 1, 1, "甲"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1", "src/d1", 1, 1, "甲"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~2", "src/d2", 1, 2, "甲乙"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/2~3", "src/d1", 1, 3, "甲乙丙"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/2~3", "src/d1", 2, 4, "甲乙丙"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~1", "src/d1", 1, 1, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~2", "src/d1", 1, 2, "甲\0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~2", "src/d1", 1, 2, "甲乙丙"))
                .isInstanceOf(IllegalArgumentException.class);
        // UTF-16 长度为 2 但 Unicode 码点数仅为 1，不得冒充 1~2 两个码点
        assertThatThrownBy(() -> new QuoteLocationResult("src/d1/1~2", "src/d1", 1, 2, "😀"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void postStateExpectationCatchesAll15SinglePointLocateQuoteMutations() throws Exception {
        ObjectNode baseBefore;
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            baseBefore = SrcStateSeeder.seed(
                    sandbox.dataSource(),
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "甲乙丙丁戊" }
                              ]
                            }
                            """.formatted(MINIMAL_ITEM_V1)),
                    true,
                    SrcCapabilities.LOCATE_QUOTE
            );
        }
        assertThat(baseBefore.path("material_docs").get(0).path("char_count").asInt()).isEqualTo(5);

        ObjectNode baseInput = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "scope": ["src/d1/2~5"],
                  "quote": "乙丙"
                }
                """);
        ObjectNode baseOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "position": "src/d1/2~3",
                    "doc": "src/d1",
                    "start": 2,
                    "end": 3,
                    "quote": "乙丙"
                  }
                }
                """);
        ObjectNode errInput = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "scope": ["src/d1/2~5"],
                  "quote": "不存在"
                }
                """);
        ObjectNode baseErr = (ObjectNode) MAPPER.readTree("""
                { "error": "QUOTE_NOT_FOUND" }
                """);

        // 基线验证：正例基线与错误基线均返回 Optional.empty()
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, baseBefore, baseBefore.deepCopy()))
                .isEmpty();
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, errInput, baseErr, baseBefore, baseBefore.deepCopy()))
                .isEmpty();

        ObjectNode extraExportedDoc = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "doc": "src/d2",
                  "doc_no": 2,
                  "source": "用户补充",
                  "char_count": 2,
                  "content": "新增"
                }
                """);

        // 反例 1：ok 响应下，仅向 after.material_docs 多加 1 条文档
        ObjectNode afterMut1 = baseBefore.deepCopy();
        ((ArrayNode) afterMut1.get("material_docs")).add(extraExportedDoc.deepCopy());
        Optional<Mismatch> m1 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, baseBefore, afterMut1);
        assertThat(m1).isPresent();
        assertThat(m1.get().summary()).contains("运行状态发生了变化");

        // 反例 2：error 响应（QUOTE_NOT_FOUND）下，仅向 after.material_docs 多加 1 条文档
        ObjectNode afterMut2 = baseBefore.deepCopy();
        ((ArrayNode) afterMut2.get("material_docs")).add(extraExportedDoc.deepCopy());
        Optional<Mismatch> m2 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, errInput, baseErr, baseBefore, afterMut2);
        assertThat(m2).isPresent();
        assertThat(m2.get().summary()).contains("运行状态发生了变化");

        // 反例 3：ok 响应下，仅向 after.library.designs 多加 1 个设计
        ObjectNode afterMut3 = baseBefore.deepCopy();
        ((ArrayNode) afterMut3.path("library").path("designs"))
                .add(MAPPER.readTree("{\"name\":\"偷改设计\",\"status\":\"进行中\"}"));
        Optional<Mismatch> m3 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, baseBefore, afterMut3);
        assertThat(m3).isPresent();
        assertThat(m3.get().summary()).contains("类型库状态");

        // 反例 4：ok 响应下，仅将 after.executions[0].status 改为 "执行中"
        ObjectNode afterMut4 = baseBefore.deepCopy();
        ((ObjectNode) afterMut4.path("executions").get(0)).put("status", "执行中");
        Optional<Mismatch> m4 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, baseBefore, afterMut4);
        assertThat(m4).isPresent();
        assertThat(m4.get().summary()).contains("执行主表状态");

        // 反例 5：ok 响应下，仅向 after.allocated_ids 追加 "r02"
        ObjectNode afterMut5 = baseBefore.deepCopy();
        ((ArrayNode) afterMut5.get("allocated_ids")).add("r02");
        Optional<Mismatch> m5 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, baseBefore, afterMut5);
        assertThat(m5).isPresent();
        assertThat(m5.get().summary()).contains("运行状态发生了变化");

        // 反例 6：值完全相等，仅将 ok 键顺序打乱为 ["doc", "position", "start", "end", "quote"]
        ObjectNode okMut6 = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "doc": "src/d1",
                    "position": "src/d1/2~3",
                    "start": 2,
                    "end": 3,
                    "quote": "乙丙"
                  }
                }
                """);
        Optional<Mismatch> m6 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, okMut6, baseBefore, baseBefore.deepCopy());
        assertThat(m6).isPresent();
        assertThat(m6.get().summary()).contains("键顺序不合规范");

        // 反例 7：整份全文命中基线上，仅将 ok.position 改为无起止范围的 "src/d1"
        ObjectNode wholeInput = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "scope": ["src/d1"],
                  "quote": "甲乙丙丁戊"
                }
                """);
        ObjectNode wholeValidOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "position": "src/d1/1~5",
                    "doc": "src/d1",
                    "start": 1,
                    "end": 5,
                    "quote": "甲乙丙丁戊"
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, wholeInput, wholeValidOk, baseBefore, baseBefore.deepCopy()))
                .isEmpty();
        ObjectNode okMut7 = wholeValidOk.deepCopy();
        ((ObjectNode) okMut7.get("ok")).put("position", "src/d1");
        Optional<Mismatch> m7 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, wholeInput, okMut7, baseBefore, baseBefore.deepCopy());
        assertThat(m7).isPresent();
        assertThat(m7.get().summary()).contains("起~止");

        // 反例 8：仅将 ok.doc 单点改为 "src/d2"
        ObjectNode okMut8 = baseOk.deepCopy();
        ((ObjectNode) okMut8.get("ok")).put("doc", "src/d2");
        Optional<Mismatch> m8 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, okMut8, baseBefore, baseBefore.deepCopy());
        assertThat(m8).isPresent();
        assertThat(m8.get().summary()).contains("文档标识不一致");

        // 反例 9：仅将 ok.start（及 ok.end）单点改为与 position 不一致的整数
        ObjectNode okMut9Start = baseOk.deepCopy();
        ((ObjectNode) okMut9Start.get("ok")).put("start", 1);
        Optional<Mismatch> m9a = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, okMut9Start, baseBefore, baseBefore.deepCopy());
        assertThat(m9a).isPresent();
        assertThat(m9a.get().summary()).contains("ok.start / ok.end");

        ObjectNode okMut9End = baseOk.deepCopy();
        ((ObjectNode) okMut9End.get("ok")).put("end", 4);
        Optional<Mismatch> m9b = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, okMut9End, baseBefore, baseBefore.deepCopy());
        assertThat(m9b).isPresent();
        assertThat(m9b.get().summary()).contains("ok.start / ok.end");

        // 反例 10：仅将 ok.quote 单点改为与 input.quote 不同的等长字符串 "甲乙"
        ObjectNode okMut10 = baseOk.deepCopy();
        ((ObjectNode) okMut10.get("ok")).put("quote", "甲乙");
        Optional<Mismatch> m10 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, okMut10, baseBefore, baseBefore.deepCopy());
        assertThat(m10).isPresent();
        assertThat(m10.get().summary()).contains("ok.quote 与输入 quote 不一致");

        // 反例 11：保持 input、ok 一致，仅将 before 与 after 中 src/d1.content 单点改为等长 5 字符 "甲戊己丁戊"
        ObjectNode beforeMut11 = baseBefore.deepCopy();
        ((ObjectNode) beforeMut11.path("material_docs").get(0)).put("content", "甲戊己丁戊");
        Optional<Mismatch> m11 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, beforeMut11, beforeMut11.deepCopy());
        assertThat(m11).isPresent();
        assertThat(m11.get().summary()).contains("截取的原文切片与 quote 不一致");

        // 反例 12：原文在 1~2 与 5~6 两处均有 "乙丙"、输入 scope 为 ["src/d1/4~6"]，仅将 ok 改为指向 scope 外的 1~2
        ObjectNode twoHitsBefore;
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            twoHitsBefore = SrcStateSeeder.seed(
                    sandbox.dataSource(),
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "乙丙丁戊乙丙" }
                              ]
                            }
                            """.formatted(MINIMAL_ITEM_V1)),
                    true,
                    SrcCapabilities.LOCATE_QUOTE
            );
        }
        ObjectNode twoHitsInput = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "scope": ["src/d1/4~6"],
                  "quote": "乙丙"
                }
                """);
        ObjectNode twoHitsValidOk = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "position": "src/d1/5~6",
                    "doc": "src/d1",
                    "start": 5,
                    "end": 6,
                    "quote": "乙丙"
                  }
                }
                """);
        assertThat(SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, twoHitsInput, twoHitsValidOk, twoHitsBefore, twoHitsBefore.deepCopy()))
                .isEmpty();

        ObjectNode okMut12 = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "position": "src/d1/1~2",
                    "doc": "src/d1",
                    "start": 1,
                    "end": 2,
                    "quote": "乙丙"
                  }
                }
                """);
        Optional<Mismatch> m12 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, twoHitsInput, okMut12, twoHitsBefore, twoHitsBefore.deepCopy());
        assertThat(m12).isPresent();
        assertThat(m12.get().summary()).contains("未完整落在输入 scope");

        // 反例 13：仅在 input.scope 末尾追加本执行未登记的后序文档 "src/d2"
        ObjectNode inputMut13 = baseInput.deepCopy();
        ((ArrayNode) inputMut13.get("scope")).add("src/d2");
        Optional<Mismatch> m13 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, inputMut13, baseOk, baseBefore, baseBefore.deepCopy());
        assertThat(m13).isPresent();
        assertThat(m13.get().summary()).contains("未登记的素材文档");

        // 反例 14：仅在 input.scope 末尾追加超出 src/d1.char_count (5) 的后序越界片段 "src/d1/4~6"
        ObjectNode inputMut14 = baseInput.deepCopy();
        ((ArrayNode) inputMut14.get("scope")).add("src/d1/4~6");
        Optional<Mismatch> m14 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, inputMut14, baseOk, baseBefore, baseBefore.deepCopy());
        assertThat(m14).isPresent();
        assertThat(m14.get().summary()).contains("超出文档 char_count 的越界片段");

        // 反例 15：保持 input、ok 不变，仅将 before 与 after 中 src/d1.content 单点改为等长 5 字符 "甲乙丙乙丙"（scope 内两处命中）
        ObjectNode beforeMut15 = baseBefore.deepCopy();
        ((ObjectNode) beforeMut15.path("material_docs").get(0)).put("content", "甲乙丙乙丙");
        Optional<Mismatch> m15 = SrcStateExpectation.verify(
                SrcCapabilities.LOCATE_QUOTE, baseInput, baseOk, beforeMut15, beforeMut15.deepCopy());
        assertThat(m15).isPresent();
        assertThat(m15.get().summary()).contains("非唯一");
    }

    @Test
    void invalidPreStateThroughLocateQuoteRollsBackZeroResidueAndThrowsCapabilityInputException()
            throws Exception {
        String baseValidState = """
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "doc_no": 1, "source": "原始数据", "content": "首份原始数据" },
                    { "execution_id": "r01", "doc": "src/d2", "doc_no": 2, "source": "用户补充", "content": "次份用户补充" }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1);

        ObjectNode seqGapState = (ObjectNode) MAPPER.readTree(baseValidState);
        ((ObjectNode) seqGapState.path("material_docs").get(1)).put("doc", "src/d3").put("doc_no", 3);

        ObjectNode blankContentState = (ObjectNode) MAPPER.readTree(baseValidState);
        ((ObjectNode) blankContentState.path("material_docs").get(0)).put("content", " \t\r\n\u3000");

        ObjectNode overlongDesignNameState = (ObjectNode) MAPPER.readTree(baseValidState);
        overlongDesignNameState.putArray("designs").addObject().put("name", "设".repeat(129));

        List<InvalidStateCase> badStates = List.of(
                new InvalidStateCase("loc-01-state-null", "null"),
                new InvalidStateCase("loc-02-unknown-top-key", "{\"extra\": 1}"),
                new InvalidStateCase("loc-03-corrupted-finalized", "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("loc-04-material-docs-seq-gap", seqGapState.toString()),
                new InvalidStateCase("loc-05-material-doc-blank-content", blankContentState.toString()),
                new InvalidStateCase("loc-06-design-name-over-128", overlongDesignNameState.toString())
        );

        CapabilityRegistry registry = DefaultCapabilities.registry();
        String expectedEmptyText = CanonicalJsonPrinter.printJsonNode(SrcStateExporter.emptyState());
        for (InvalidStateCase tc : badStates) {
            JsonNode stateNode = MAPPER.readTree(tc.stateJson());
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> SrcStateSeeder.seed(
                        sandbox.dataSource(),
                        stateNode,
                        true,
                        SrcCapabilities.LOCATE_QUOTE
                ))
                        .as("反例 [" + tc.label() + "] 经 LOCATE_QUOTE 预置须抛 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);

                ObjectNode afterRollback = SrcStateExporter.read(sandbox.dataSource());
                assertThat(CanonicalJsonPrinter.printJsonNode(afterRollback))
                        .as("反例 [" + tc.label() + "] 回滚后须零残留")
                        .isEqualTo(expectedEmptyText);
            }

            ObjectNode badInput = MAPPER.createObjectNode();
            badInput.set("state", stateNode);
            badInput.put("execution_id", "r01");
            badInput.putArray("scope").add("src/d1");
            badInput.put("quote", "原始数据");
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(SrcCapabilities.LOCATE_QUOTE, badInput))
                    .as("反例 [" + tc.label() + "] 经 src.locate_quote 调用须抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    static String verifyConcurrentRegisterDoc(
            DataSource dataSource,
            int r01Threads,
            int r02Threads,
            String engineLabel
    ) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
        SrcStateSeeder.seed(dataSource, MAPPER.readTree("""
                {
                  "finalized": [%s],
                  "allocated_ids": ["r01", "r02"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "执行中" },
                    { "execution_id": "r02", "stage": "s2", "entry_type": "def/a/item@1", "status": "执行中" }
                  ]
                }
                """.formatted(MINIMAL_ITEM_V1)), true, SrcCapabilities.REGISTER_DOC);

        SrcRuntimeService service = new SrcRuntimeService(dataSource);
        int totalTasks = r01Threads + r02Threads;
        CountDownLatch readyLatch = new CountDownLatch(totalTasks);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(totalTasks);
        try {
            List<Future<MaterialDocRecord>> futures = new ArrayList<>(totalTasks);
            for (int i = 0; i < r01Threads; i++) {
                final int idx = i;
                final String source = (idx % 2 == 0) ? "原始数据" : "用户补充";
                final String content = "并发r01🚀条目#" + idx;
                futures.add(pool.submit(registerTask(service, "r01", source, content, readyLatch, startLatch)));
            }
            for (int i = 0; i < r02Threads; i++) {
                final int idx = i;
                final String content = "并发r02𠀀条目#" + idx;
                futures.add(pool.submit(registerTask(service, "r02", "原始数据", content, readyLatch, startLatch)));
            }

            assertThat(readyLatch.await(15, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            Map<Integer, String> r01ContentByNo = new HashMap<>();
            Map<Integer, String> r02ContentByNo = new HashMap<>();
            for (Future<MaterialDocRecord> f : futures) {
                MaterialDocRecord rec = f.get(30, TimeUnit.SECONDS);
                if ("r01".equals(rec.executionId())) {
                    assertThat(r01ContentByNo.put(rec.docNo(), rec.content()))
                            .as(engineLabel + ": r01 并发分配 doc_no 不得重号")
                            .isNull();
                } else {
                    assertThat(r02ContentByNo.put(rec.docNo(), rec.content()))
                            .as(engineLabel + ": r02 并发分配 doc_no 不得重号")
                            .isNull();
                }
            }

            Set<Integer> expectedR01Nos = new TreeSet<>();
            for (int n = 1; n <= r01Threads; n++) {
                expectedR01Nos.add(n);
            }
            Set<Integer> expectedR02Nos = new TreeSet<>();
            for (int n = 1; n <= r02Threads; n++) {
                expectedR02Nos.add(n);
            }
            assertThat(new TreeSet<>(r01ContentByNo.keySet())).isEqualTo(expectedR01Nos);
            assertThat(new TreeSet<>(r02ContentByNo.keySet())).isEqualTo(expectedR02Nos);

            for (Map.Entry<Integer, String> e : r01ContentByNo.entrySet()) {
                MaterialReadResult read = service.readDoc("r01", "src/d" + e.getKey());
                assertThat(read.text()).isEqualTo(e.getValue());
            }
            for (Map.Entry<Integer, String> e : r02ContentByNo.entrySet()) {
                MaterialReadResult read = service.readDoc("r02", "src/d" + e.getKey());
                assertThat(read.text()).isEqualTo(e.getValue());
            }
            assertThat(service.listDocs("r01")).hasSize(r01Threads);
            assertThat(service.listDocs("r02")).hasSize(r02Threads);
        } finally {
            pool.shutdownNow();
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            }
        }

        return engineLabel + " 并发登记严格连续唯一：r01=" + r01Threads + " 份 (1.." + r01Threads
                + ")，r02=" + r02Threads + " 份 (1.." + r02Threads + ")，零冲突、零重号、零漏号";
    }

    private static Callable<MaterialDocRecord> registerTask(
            SrcRuntimeService service,
            String executionId,
            String source,
            String content,
            CountDownLatch readyLatch,
            CountDownLatch startLatch
    ) {
        return () -> {
            readyLatch.countDown();
            if (!startLatch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发起跑信号超时");
            }
            return service.registerDoc(executionId, source, content, null);
        };
    }

    private record InvalidStateCase(String label, String stateJson) {
    }
}
