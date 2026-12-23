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
 *   <li>前置 {@code state} 32 项全类单点反例（含 {@code state.designs} 触发 {@code DbStorageException}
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

        assertThat(cases).hasSizeGreaterThanOrEqualTo(25);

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
