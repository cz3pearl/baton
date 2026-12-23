package me.mzj.baton.lang.prob;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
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
import me.mzj.baton.lang.cases.InstCapabilities;
import me.mzj.baton.lang.cases.ProbCapabilities;
import me.mzj.baton.lang.cases.SrcCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.InstanceStatus;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.inst.VoidSubtreeResult;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.inst.state.InstStateSeeder;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.prob.ProblemSnapshot.FoundAtSnapshot;
import me.mzj.baton.lang.prob.ProblemSnapshot.JudgmentSnapshot;
import me.mzj.baton.lang.prob.RecordProblemInput.FoundAtInput;
import me.mzj.baton.lang.prob.RecordProblemInput.JudgmentInput;
import me.mzj.baton.lang.prob.state.ProbStateExpectation;
import me.mzj.baton.lang.prob.state.ProbStateExporter;
import me.mzj.baton.lang.prob.state.ProbStateSeeder;
import me.mzj.baton.lang.src.state.SrcStateExporter;
import me.mzj.baton.lang.src.state.SrcStateSeeder;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 4.4 问题表配置、问题记录与字段状态联动单元测试矩阵：
 * <ol>
 *   <li>通过 {@link CaseRunner#createDefault()} 运行 {@code /lang/TC-PROB.json} 全量 123 条用例（含 {@code PostStateVerifier}
 *       自动触发 {@link ProbStateExpectation}）并逐条核对规范 JSON 键序逐字节一致；</li>
 *   <li>{@link ProblemHandlerRegistry} 按问题种类逐个注册默认处理器的正向调用、异常拦截（空参、只读空实例/已冻结实例、链接期无自动处理问题、重复注册）
 *       及与默认注册表 {@code prob.table_config} 零串扰核对；</li>
 *   <li>{@code src.*} 与 {@code inst.*} 跨步状态隔离及受阻外键无损读回回归断言；</li>
 *   <li>{@link ProbStateSeeder} 正向边界（{@code "state": {}} 空对象放行与 {@code !stateKeyPresent} 脏数据源抛 {@link IllegalStateException}）
 *       及基于合法多执行多实例多问题复杂基线 {@code state} 的 52 项单点违规反例矩阵（回滚零残留 + 经 {@link ProbCapabilities} 转抛 {@link CapabilityInputException}）；</li>
 *   <li>{@link ProbStateExpectation} 覆盖全部 5 个有状态 {@code prob.*} 能力与 {@code prob.table_config} 的守恒性破坏、越界修改、列表项漏改、
 *       {@code updated_fields} 排序错误、只读/报错后状态漂移及值相等键序打乱单点篡改反例；</li>
 *   <li>双端共享三场景多线程并发写验证（同执行并发 {@code prob.record} 连续分配 {@code 1..N}、同问题并发 {@code prob.append_step}
 *       连续分配 {@code 1..M}、并发 {@code prob.resolve} 置 {@code "受阻"} 与 {@code inst.complete} / {@code inst.void_subtree} 交错竞争严格满足串行等价 {@code G4} 不变量）；</li>
 *   <li>仅挂载 Jackson 三个核心 JAR 使用系统 {@link JavaCompiler} 独立编译 {@code me.mzj.baton.lang.*} 全部源文件，验证零越层依赖。</li>
 * </ol>
 */
class ProbRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String DEMO_CHILD_V1 = """
            {
              "identifier": "def/demo/child",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "子项",
              "params": [
                { "identifier": "pool", "name": "候选池", "quantity": "列表", "type": "def/core/text" }
              ],
              "sentence": "{label}[选{picked_from_pool} | 未选]",
              "fields": [
                { "identifier": "label", "name": "标签", "quantity": "必填", "type": "def/core/text", "description": "子标签" },
                { "identifier": "picked_from_pool", "name": "池中选定", "quantity": "可选", "ref_target": "$pool", "description": "从候选池选择" }
              ]
            }
            """;

    private static final String DEMO_ROOT_V1 = """
            {
              "identifier": "def/demo/root",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "根项",
              "sentence": "根{title}[备注{opt_note} | 无备注][标签{tags} | 无标签][主签{pick_tag} | 无主签]定义{val_def}[分数{dyn_score} | 无分数][单子{single_child} | 无单子][多子{children} | 无多子]",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" },
                { "identifier": "opt_note", "name": "备注", "quantity": "可选", "type": "def/core/text", "description": "可选备注" },
                {
                  "identifier": "tags",
                  "name": "标签组",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/core/text",
                  "description": "标签列表"
                },
                { "identifier": "pick_tag", "name": "主标签", "quantity": "可选", "ref_target": "tags", "description": "主标签引用" },
                { "identifier": "val_def", "name": "分值定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "动态分值定义" },
                { "identifier": "dyn_score", "name": "动态分值", "quantity": "可选", "type": "{val_def}", "description": "按分值定义填写" },
                {
                  "identifier": "single_child",
                  "name": "单个子项",
                  "quantity": "可选",
                  "type": "def/demo/child@1",
                  "arguments": [
                    { "param": "pool", "value": "{tags}" }
                  ]
                },
                {
                  "identifier": "children",
                  "name": "子项列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/demo/child@1",
                  "arguments": [
                    { "param": "pool", "value": "{tags}" }
                  ]
                }
              ],
              "type_checks": [
                { "scope": "本身", "form": "表达式", "content": "{opt_note} 不为空" }
              ]
            }
            """;

    private static final String CONC_HOST_V1 = """
            {
              "identifier": "def/conc/prob_host",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "问题并发宿主",
              "sentence": "{f1}[{f2} | 空二][{tags} | 无签]",
              "fields": [
                { "identifier": "f1", "name": "字一", "quantity": "必填", "type": "def/core/text", "description": "一" },
                { "identifier": "f2", "name": "字二", "quantity": "可选", "type": "def/core/text", "description": "二" },
                {
                  "identifier": "tags",
                  "name": "标签列",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/core/text",
                  "description": "标签列表"
                }
              ]
            }
            """;

    // =========================================================================
    // 1. 全量 TC-PROB 123 条用例执行与规范 JSON 键序逐字节核对
    // =========================================================================

    @Test
    void tcProbAll123CasesPassAndMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = ProbRuntimeTest.class.getResourceAsStream("/lang/TC-PROB.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-PROB.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-PROB");
        assertThat(group.cases()).hasSize(123);

        CaseRunner runner = CaseRunner.createDefault();
        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 执行失败: " + result.failureReason())
                    .isTrue();
            assertThat(result.actualResponse()).isNotNull();
            if (ProbCapabilities.TABLE_CONFIG.equals(item.capability())) {
                assertThat(ProbStateExpectation.verifyTableConfigResponse(item.input(), result.actualResponse()))
                        .as("用例 " + item.id() + " prob.table_config 响应结构与固定键序核对失败")
                        .isEmpty();
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 响应 JSON 对象各层字段插入顺序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        // 顶层非对象输入在无状态与有状态能力上均不抛 CapabilityInputException，返回 FORMAT_STRUCTURE_INVALID 且后状态守恒通过
        for (String cap : List.of(
                ProbCapabilities.TABLE_CONFIG,
                ProbCapabilities.RECORD,
                ProbCapabilities.APPEND_STEP,
                ProbCapabilities.RESOLVE,
                ProbCapabilities.GET,
                ProbCapabilities.LIST
        )) {
            CaseGroupFile.CaseItem nonObjectCase = new CaseGroupFile.CaseItem(
                    "SYNTH-NON-OBJ-" + cap,
                    cap,
                    List.of("SYNTH/non_obj"),
                    "顶层非对象输入核对",
                    MAPPER.readTree("[1, 2]"),
                    MAPPER.readTree("{\"error\": \"FORMAT_STRUCTURE_INVALID\"}")
            );
            CaseRunner.CaseRunResult res = runner.runCase(nonObjectCase);
            assertThat(res.passed()).as(cap + " 顶层数组输入必须通过: " + res.failureReason()).isTrue();
        }
    }

    // =========================================================================
    // 2. ProblemHandlerRegistry 扩展接口正向与反例单测及默认注册表零影响核对
    // =========================================================================

    @Test
    void problemHandlerRegistrySupportsPerKindRegistrationRejectsInvalidCallsAndIsolatesDefaultTableConfig()
            throws Exception {
        ProblemHandlerRegistry<String, String> mutable = ProblemHandlerRegistry.createMutable();
        assertThat(mutable.isFrozen()).isFalse();
        assertThat(mutable.entries())
                .hasSize(14)
                .allMatch(e -> !e.handlerRegistered());

        ProblemSnapshot sampleProblem = new ProblemSnapshot(
                "p1",
                1,
                "r01",
                ProblemKind.MISSING,
                ProblemPositionKind.INSTANCE,
                "inst/s1[r01]/title",
                List.of(),
                FoundAtSnapshot.verification("抽取查找"),
                JudgmentSnapshot.aiOrMechanical("未找到", List.of(), "全文无标题"),
                null,
                List.of(),
                null,
                null
        );

        // 逐个注册填写期默认处理器并验证调用与快照反映
        mutable.register(ProblemKind.MISSING, (prob, ctx) -> prob.problemId() + ":" + prob.kind().code() + ":" + ctx);
        mutable.register(ProblemKind.DEFINITION_FAILED, (prob, ctx) -> "redefine:" + ctx);
        mutable.register(ProblemKind.UNDER_DISPATCHED, (prob, ctx) -> "adopt-report:" + ctx);

        assertThat(mutable.isRegistered(ProblemKind.MISSING)).isTrue();
        assertThat(mutable.isRegistered(ProblemKind.DEFINITION_FAILED)).isTrue();
        assertThat(mutable.isRegistered(ProblemKind.UNDER_DISPATCHED)).isTrue();
        assertThat(mutable.isRegistered(ProblemKind.DUPLICATE)).isFalse();
        assertThat(mutable.entryFor(ProblemKind.MISSING).handlerRegistered()).isTrue();
        assertThat(mutable.entryFor(ProblemKind.DUPLICATE).handlerRegistered()).isFalse();
        assertThat(mutable.findHandler(ProblemKind.MISSING)).isPresent();
        assertThat(mutable.findHandler(ProblemKind.MISSING).orElseThrow().handle(sampleProblem, "step5"))
                .isEqualTo("p1:MISSING:step5");
        assertThat(mutable.findHandler(ProblemKind.DUPLICATE)).isEmpty();

        List<ProblemConfigEntry> snapshotEntries = mutable.entries();
        assertThat(snapshotEntries).hasSize(14);
        assertThat(snapshotEntries.stream().filter(ProblemConfigEntry::handlerRegistered).map(ProblemConfigEntry::kind))
                .containsExactly(
                        ProblemKind.MISSING,
                        ProblemKind.DEFINITION_FAILED,
                        ProblemKind.UNDER_DISPATCHED
                );

        // 绑定局部注册表的 ProbRuntimeService 能按实例读取注册状态
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            ProbRuntimeService customSvc = new ProbRuntimeService(sandbox.dataSource(), mutable);
            assertThat(customSvc.handlerRegistry()).isSameAs(mutable);
            assertThat(customSvc.tableConfig("缺失").handlerRegistered()).isTrue();
            assertThat(customSvc.tableConfig("重复").handlerRegistered()).isFalse();
            assertThat(customSvc.tableConfig().stream().filter(ProblemConfigEntry::handlerRegistered)).hasSize(3);
        }

        // 反例 1：null 参数抛 NullPointerException
        assertThatThrownBy(() -> mutable.register(null, (p, c) -> "x"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> mutable.register(ProblemKind.OMISSION, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> mutable.isRegistered(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> mutable.findHandler(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> mutable.entryFor(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ProbRuntimeService.tableConfigAll(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ProbRuntimeService.tableConfigByKind(null, "缺失"))
                .isInstanceOf(NullPointerException.class);

        // 反例 2：链接期无自动处理问题（ProblemDefaultAction.NONE）禁止注册默认处理器
        for (ProblemKind linkKind : List.of(
                ProblemKind.VERSION_UNAVAILABLE,
                ProblemKind.VERSION_CONFLICT,
                ProblemKind.INPUT_MISMATCH
        )) {
            assertThat(linkKind.defaultAction()).isEqualTo(ProblemDefaultAction.NONE);
            assertThatThrownBy(() -> mutable.register(linkKind, (p, c) -> "bad"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(linkKind.label());
        }

        // 反例 3：同一实例重复注册同一 ProblemKind 抛 IllegalStateException（禁止静默覆盖）
        assertThatThrownBy(() -> mutable.register(ProblemKind.MISSING, (p, c) -> "override"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺失");

        // 反例 4：empty() 单例与已 freeze() 实例禁止注册
        ProblemHandlerRegistry<String, String> emptyReg = ProblemHandlerRegistry.empty();
        assertThat(emptyReg.isFrozen()).isTrue();
        assertThatThrownBy(() -> emptyReg.register(ProblemKind.OMISSION, (p, c) -> "x"))
                .isInstanceOf(IllegalStateException.class);

        mutable.freeze();
        assertThat(mutable.isFrozen()).isTrue();
        assertThatThrownBy(() -> mutable.register(ProblemKind.OMISSION, (p, c) -> "x"))
                .isInstanceOf(IllegalStateException.class);
        // 冻结后既有已注册处理器仍可正常查询调用
        assertThat(mutable.findHandler(ProblemKind.MISSING).orElseThrow().handle(sampleProblem, "after-freeze"))
                .isEqualTo("p1:MISSING:after-freeze");

        // 隔离核对：DefaultCapabilities 中的 prob.table_config 仍固定输出全部 14 项 handler_registered == false
        JsonNode defaultTableRes = DefaultCapabilities.registry()
                .newCallContext()
                .call(ProbCapabilities.TABLE_CONFIG, MAPPER.createObjectNode());
        assertThat(ProbStateExpectation.verifyTableConfigResponse(MAPPER.createObjectNode(), defaultTableRes)).isEmpty();
        JsonNode defaultEntries = defaultTableRes.path("ok").path("entries");
        assertThat(defaultEntries).hasSize(14);
        for (int i = 0; i < defaultEntries.size(); i++) {
            assertThat(defaultEntries.get(i).path("handler_registered").booleanValue())
                    .as("DefaultCapabilities prob.table_config 第 " + i + " 项 handler_registered 必须恒为 false")
                    .isFalse();
        }
    }

    // =========================================================================
    // 3. src.* 与 inst.* 跨步状态隔离及受阻外键无损读回回归测试
    // =========================================================================

    @Test
    void crossStepIsolationAndInstBlockedForeignKeyReadbackHoldAfterProblemLinkage() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            ProbStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s, %s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "跨步隔离与受阻读回测试素材" }
                              ]
                            }
                            """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1)),
                    true,
                    ProbCapabilities.RECORD
            );

            InstRuntimeService instService = new InstRuntimeService(ds);
            instService.createRoot("r01", List.of("src/d1"));
            instService.putField(new PutFieldInput(
                    "r01",
                    "title",
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    true,
                    literalItem("主标题", "src/d1/1~3"),
                    false,
                    null
            ));
            instService.putField(new PutFieldInput(
                    "r01",
                    "tags",
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    List.of(
                            literalItem("标签一", "src/d1/1~3"),
                            literalItem("标签二", "src/d1/4~6")
                    )
            ));

            ProbRuntimeService probService = new ProbRuntimeService(ds);
            ProblemSnapshot p1 = probService.record(new RecordProblemInput(
                    "r01",
                    "定义失败",
                    "inst/s1[r01]/opt_note",
                    null,
                    FoundAtInput.ofVerification("动态定义静态检查"),
                    JudgmentInput.ofJudgment("定义不合法", List.of("src/d1/1~5"), "静态规则不通过"),
                    null
            ));
            assertThat(p1.problemId()).isEqualTo("p1");

            // 联动整字段 opt_note 与单个已落地列表项 tags[r03] 置为 "受阻"（写入非空 blocked_by_problem_id）
            ResolveProblemResult resolved = probService.resolve(new ResolveProblemInput(
                    "r01",
                    "p1",
                    "交给设计",
                    List.of("inst/s1[r01]/opt_note", "inst/s1[r01]/tags[r03]"),
                    null,
                    null
            ));
            assertThat(resolved.problem().outcome()).isEqualTo(ProblemOutcome.HANDED_TO_DESIGN);
            assertThat(resolved.updatedFields()).hasSize(2);

            // 1. SrcStateExporter 仍只输出 4 个顶层键
            ObjectNode srcExported = SrcStateExporter.read(ds);
            assertThat(fieldNamesOf(srcExported))
                    .containsExactly("library", "allocated_ids", "executions", "material_docs");

            // 2. InstStateExporter 仍只输出 5 个顶层键（不含 "problems"），且无损将受阻字段与列表项还原为 "p1"
            ObjectNode instExported = InstStateExporter.read(ds);
            assertThat(fieldNamesOf(instExported))
                    .containsExactly("library", "allocated_ids", "executions", "material_docs", "instances");

            JsonNode exportedRootInst = instExported.path("instances").get(0);
            JsonNode optNoteJson = findFieldInInstanceJson(exportedRootInst, "opt_note");
            assertThat(optNoteJson.path("status").asText()).isEqualTo("受阻");
            assertThat(optNoteJson.path("blocked_by_problem").asText()).isEqualTo("p1");

            JsonNode tagsJson = findFieldInInstanceJson(exportedRootInst, "tags");
            assertThat(tagsJson.path("status").asText()).isEqualTo("受阻");
            assertThat(tagsJson.path("blocked_by_problem").asText()).isEqualTo("p1");
            assertThat(tagsJson.path("items").get(0).path("item_id").asText()).isEqualTo("r02");
            assertThat(tagsJson.path("items").get(0).path("status").asText()).isEqualTo("已确认");
            assertThat(tagsJson.path("items").get(0).has("blocked_by_problem")).isFalse();
            assertThat(tagsJson.path("items").get(1).path("item_id").asText()).isEqualTo("r03");
            assertThat(tagsJson.path("items").get(1).path("status").asText()).isEqualTo("受阻");
            assertThat(tagsJson.path("items").get(1).path("blocked_by_problem").asText()).isEqualTo("p1");

            // InstRuntimeService.get 直接读回同样无损还原
            InstanceSnapshot instGetSnap = instService.get("r01");
            FieldStateSnapshot optNoteSnap = instGetSnap.fields().stream()
                    .filter(f -> "opt_note".equals(f.field()))
                    .findFirst()
                    .orElseThrow();
            assertThat(optNoteSnap.status()).isEqualTo(FieldStatus.BLOCKED);
            assertThat(optNoteSnap.blockedByProblem()).isEqualTo("p1");

            // ProbStateExporter 完整输出 6 个顶层键
            ObjectNode probExported = ProbStateExporter.read(ds);
            assertThat(fieldNamesOf(probExported)).containsExactly(
                    "library", "allocated_ids", "executions", "material_docs", "instances", "problems"
            );
            assertThat(probExported.path("problems")).hasSize(1);
        }

        // 3. SrcStateSeeder 与 InstStateSeeder 仍严格拒绝 "problems" 键，InstStateSeeder 与 inst.put_field 仍严格拒绝 "受阻" / "blocked_by_problem"
        CapabilityRegistry reg = DefaultCapabilities.registry();
        JsonNode stateWithProblems = MAPPER.readTree("{\"problems\": []}");
        try (H2SandboxDatabase s1 = H2SandboxDatabase.open(true)) {
            assertThatThrownBy(() -> SrcStateSeeder.seed(s1.dataSource(), stateWithProblems, true, SrcCapabilities.LIST_DOCS))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("problems");
        }
        assertThatThrownBy(() -> reg.newCallContext().call(
                SrcCapabilities.LIST_DOCS,
                MAPPER.readTree("{\"state\": {\"problems\": []}, \"execution_id\": \"r01\"}")
        )).isInstanceOf(CapabilityInputException.class);

        try (H2SandboxDatabase s2 = H2SandboxDatabase.open(true)) {
            assertThatThrownBy(() -> InstStateSeeder.seed(s2.dataSource(), stateWithProblems, true, InstCapabilities.GET))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("problems");
        }
        assertThatThrownBy(() -> reg.newCallContext().call(
                InstCapabilities.GET,
                MAPPER.readTree("{\"state\": {\"problems\": []}, \"instance_id\": \"r01\"}")
        )).isInstanceOf(CapabilityInputException.class);

        JsonNode instStateWithBlocked = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/demo/root@1",
                      "fields": [
                        { "field": "opt_note", "status": "受阻", "blocked_by_problem": "p1" }
                      ]
                    }
                  ]
                }
                """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1));
        try (H2SandboxDatabase s3 = H2SandboxDatabase.open(true)) {
            assertThatThrownBy(() -> InstStateSeeder.seed(s3.dataSource(), instStateWithBlocked, true, InstCapabilities.GET))
                    .isInstanceOf(StateRejectedException.class);
        }

        JsonNode instStateWithBlockedAttr = MAPPER.readTree("""
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/demo/root@1",
                      "fields": [
                        { "field": "opt_note", "status": "待引导", "blocked_by_problem": "p1" }
                      ]
                    }
                  ]
                }
                """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1));
        try (H2SandboxDatabase s4 = H2SandboxDatabase.open(true)) {
            assertThatThrownBy(() -> InstStateSeeder.seed(s4.dataSource(), instStateWithBlockedAttr, true, InstCapabilities.GET))
                    .isInstanceOf(StateRejectedException.class);
        }

        JsonNode putBlockedRes = reg.newCallContext().call(
                InstCapabilities.PUT_FIELD,
                MAPPER.readTree("""
                        {
                          "state": {
                            "finalized": [%s, %s],
                            "allocated_ids": ["r01"],
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" }
                            ],
                            "instances": [
                              { "instance_id": "r01", "execution_id": "r01", "type": "def/demo/root@1" }
                            ]
                          },
                          "instance_id": "r01",
                          "field": "opt_note",
                          "status": "受阻"
                        }
                        """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1))
        );
        assertThat(putBlockedRes).isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_VALUE_INVALID\"}"));
    }

    // =========================================================================
    // 4. ProbStateSeeder 正向边界与 52 项单点违规反例矩阵
    // =========================================================================

    @Test
    void probStateSeederAllowsEmptyStateObjectChecksDirtyDataSourceAndRejectsAll52SinglePointInvalidPreStates()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 1. 正向验证合法空对象 "state": {} 正常放行
        try (H2SandboxDatabase emptyObjSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode seededEmpty = ProbStateSeeder.seed(
                    emptyObjSandbox.dataSource(),
                    MAPPER.createObjectNode(),
                    true,
                    ProbCapabilities.LIST
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(seededEmpty))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(ProbStateExporter.emptyState()));
        }
        JsonNode listNotFoundRes = registry.newCallContext()
                .call(ProbCapabilities.LIST, MAPPER.readTree("{\"state\": {}, \"execution_id\": \"r01\"}"));
        assertThat(listNotFoundRes).isEqualTo(MAPPER.readTree("{\"error\": \"EXECUTION_NOT_FOUND\"}"));

        JsonNode listKeyMissingRes = registry.newCallContext()
                .call(ProbCapabilities.LIST, MAPPER.readTree("{\"state\": {}}"));
        assertThat(listKeyMissingRes).isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_KEY_MISSING\"}"));

        // 2. !stateKeyPresent：干净沙盒返回 emptyState，存在残留数据时抛 IllegalStateException
        try (H2SandboxDatabase cleanSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode emptyActual = ProbStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    ProbCapabilities.LIST
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(emptyActual))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(ProbStateExporter.emptyState()));

            try (Connection conn = cleanSandbox.dataSource().getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            }
            assertThatThrownBy(() -> ProbStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    ProbCapabilities.LIST
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未清理残留数据");
        }

        // 3. 构造并验证 100% 合法可落库的多执行、多层实例、受阻字段/列表项与多生命周期问题基线 state
        String baseValidProbJson = """
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01", "r02", "r03", "r20"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" },
                    { "execution_id": "r02", "stage": "s2", "entry_type": "def/demo/root@1", "status": "执行中" },
                    { "execution_id": "r03", "stage": "s3", "entry_type": "def/demo/root@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "首份问题测试素材原文内容共十六字" },
                    { "execution_id": "r02", "doc": "src/d1", "source": "原始数据", "content": "执行二问题测试原文" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/demo/root@1",
                      "materials": [
                        { "position": "src/d1/1~10", "source": "上层传下" }
                      ],
                      "fields": [
                        {
                          "field": "title",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "主标题",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "opt_note",
                          "status": "受阻",
                          "blocked_by_problem": "p1"
                        },
                        {
                          "field": "tags",
                          "status": "受阻",
                          "blocked_by_problem": "p1",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r04",
                              "value_kind": "字面量",
                              "value": "标签甲",
                              "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                              "status": "待引导"
                            },
                            {
                              "item_seq": 2,
                              "item_id": "r05",
                              "value_kind": "字面量",
                              "value": "标签乙",
                              "source": { "kind": "原文", "materials": ["src/d1/4~6"] },
                              "status": "受阻",
                              "blocked_by_problem": "p1"
                            },
                            {
                              "item_seq": 3,
                              "item_id": "r06",
                              "value_kind": "字面量",
                              "value": "标签丙",
                              "source": { "kind": "原文", "materials": ["src/d1/7~9"] },
                              "status": "受阻",
                              "blocked_by_problem": "p3"
                            }
                          ]
                        },
                        {
                          "field": "val_def",
                          "status": "已确认",
                          "result": {
                            "value_kind": "定义数据",
                            "child_instance_id": "r07",
                            "source": { "kind": "定义", "materials": ["src/d1/1~8"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "dyn_score",
                          "status": "受阻",
                          "blocked_by_problem": "p1",
                          "result": {
                            "value_kind": "字面量",
                            "value": "95",
                            "source": { "kind": "原文", "materials": ["src/d1/1~2"] },
                            "status": "受阻",
                            "blocked_by_problem": "p1"
                          }
                        },
                        {
                          "field": "single_child",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r08",
                            "source": { "kind": "原文", "materials": ["src/d1/1~8"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r07",
                      "execution_id": "r01",
                      "type": "def/core/value_type_def",
                      "parent_instance_id": "r01",
                      "parent_field": "val_def",
                      "fields": [
                        {
                          "field": "base",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "def/core/number",
                            "source": { "kind": "定义", "materials": ["src/d1/1~8"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r08",
                      "execution_id": "r01",
                      "type": "def/demo/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "single_child",
                      "fields": [
                        {
                          "field": "label",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "子标签",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r20",
                      "execution_id": "r02",
                      "type": "def/demo/root@1",
                      "fields": [
                        {
                          "field": "opt_note",
                          "status": "受阻",
                          "blocked_by_problem": "p2"
                        }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "定义失败",
                      "position": "inst/s1[r01]/val_def",
                      "found_at": {
                        "kind": "校验",
                        "position": "dyn/s1[r01]/val_def#类型校验1",
                        "check_text": "{dyn_score} 不高于 \\"上限\\""
                      },
                      "judgment": {
                        "kind": "系统计算",
                        "expression": "{dyn_score} 不高于 100",
                        "result": "类型不相容"
                      },
                      "steps": [
                        { "step_no": 1, "action": "重新定义", "result": "二次生成仍类型不相容" },
                        { "step_no": 2, "action": "排查原因", "result": "判定为定义原因" }
                      ],
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    },
                    {
                      "problem_id": "p2",
                      "execution_id": "r01",
                      "kind": "缺失",
                      "position": "inst/s1[r01]/single_child[r08]/picked_from_pool",
                      "found_at": {
                        "kind": "核验",
                        "name": "抽取查找"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "素材未提及选定项",
                        "evidence": ["src/d1/1~6"],
                        "reason": "全文未出现候选池对应词"
                      },
                      "cause_problem_id": "p1",
                      "hand_to": "用户"
                    },
                    {
                      "problem_id": "p3",
                      "execution_id": "r01",
                      "kind": "重复",
                      "position": "inst/s1[r01]/tags",
                      "candidate_sources": ["src/d1/1~3", "src/d1/4~6"],
                      "found_at": {
                        "kind": "核验",
                        "name": "列全核验"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "两候选项语义重复",
                        "evidence": ["src/d1/1~6"],
                        "reason": "均指向同一标签"
                      },
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    },
                    {
                      "problem_id": "p4",
                      "execution_id": "r01",
                      "kind": "派发不足",
                      "position": "inst/s1[r01]/single_child[r08]/label",
                      "found_at": {
                        "kind": "核验",
                        "name": "回查核验"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "上层素材回查命中",
                        "reason": "子实例切片漏派"
                      },
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    },
                    {
                      "problem_id": "p5",
                      "execution_id": "r01",
                      "kind": "未归属",
                      "position": "inst/s1[r01]/title",
                      "found_at": {
                        "kind": "校验",
                        "position": "def/demo/root@1#类型校验1"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "存在未归属信息",
                        "reason": "末尾文字不属于任何字段"
                      }
                    },
                    {
                      "problem_id": "p6",
                      "execution_id": "r01",
                      "kind": "版本不可用",
                      "position": "def/demo/root@1",
                      "found_at": {
                        "kind": "核验",
                        "name": "链接校验"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "依赖版本不存在",
                        "reason": "L1 检查未通过"
                      },
                      "steps": [],
                      "hand_to": "设计",
                      "outcome": "执行未开始"
                    },
                    {
                      "problem_id": "p7",
                      "execution_id": "r01",
                      "kind": "矛盾",
                      "position": "inst/s1[r01]",
                      "found_at": {
                        "kind": "校验",
                        "position": "def/core/value_type_def#类型校验1"
                      },
                      "judgment": {
                        "kind": "系统计算",
                        "expression": "{title} 不为空",
                        "result": "不成立"
                      }
                    },
                    {
                      "problem_id": "p1",
                      "execution_id": "r02",
                      "kind": "不清楚",
                      "position": "inst/s2[r20]/title",
                      "found_at": {
                        "kind": "核验",
                        "name": "类型检查"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "表述含糊",
                        "reason": "存在歧义"
                      }
                    },
                    {
                      "problem_id": "p2",
                      "execution_id": "r02",
                      "kind": "定义失败",
                      "position": "inst/s2[r20]/opt_note",
                      "found_at": {
                        "kind": "核验",
                        "name": "动态定义静态检查"
                      },
                      "judgment": {
                        "kind": "判断",
                        "conclusion": "定义不合法",
                        "reason": "违反 S1"
                      },
                      "hand_to": "设计",
                      "outcome": "已交给设计"
                    }
                  ]
                }
                """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1);

        try (H2SandboxDatabase baseCheck = H2SandboxDatabase.open(true)) {
            ObjectNode okBase = ProbStateSeeder.seed(
                    baseCheck.dataSource(),
                    MAPPER.readTree(baseValidProbJson),
                    true,
                    ProbCapabilities.GET
            );
            assertThat(okBase.path("instances")).hasSize(4);
            assertThat(okBase.path("problems")).hasSize(9);
        }

        // 4. 基于已验证基线构造 52 项严格单点违规反例
        List<InvalidStateCase> cases = new ArrayList<>();

        // A. 顶层 state、problems 容器及问题/步骤对象键结构（11 项）
        cases.add(new InvalidStateCase("01-state-null", "null"));
        cases.add(new InvalidStateCase("02-state-array", "[]"));
        cases.add(new InvalidStateCase("03-unknown-top-key", "{\"extra_top\": 1}"));
        cases.add(mutatedCase("04-problems-not-array", baseValidProbJson,
                root -> root.putObject("problems")));
        cases.add(mutatedCase("05-problem-elem-empty-object", baseValidProbJson,
                root -> ((ArrayNode) root.get("problems")).set(6, MAPPER.createObjectNode())));
        cases.add(mutatedCase("06-problem-unknown-key", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).put("position_kind", "实例位置")));
        cases.add(mutatedCase("07-problem-missing-required-judgment", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).remove("judgment")));
        cases.add(mutatedCase("08-problem-prop-null", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).putNull("cause_problem_id")));
        cases.add(mutatedCase("09-problem-candidate-sources-empty-array", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(2)).putArray("candidate_sources")));
        cases.add(mutatedCase("10-step-unknown-key", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(0).path("steps").get(0)).put("extra_step", "x")));
        cases.add(mutatedCase("11-step-missing-required-result", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(0).path("steps").get(0)).remove("result")));

        // B. execution_id、problem_id 词法/连续性及 problem_no 一致性（5 项）
        cases.add(mutatedCase("12-problem-execution-not-in-state", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).put("execution_id", "r99")));
        cases.add(mutatedCase("13-problem-id-lexical-invalid", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).put("problem_id", "p0")));
        cases.add(mutatedCase("14-problem-id-not-starting-from-p1", baseValidProbJson,
                root -> {
                    ObjectNode p = root.path("problems").get(5).deepCopy();
                    p.put("execution_id", "r03");
                    p.put("problem_id", "p2");
                    ((ArrayNode) root.get("problems")).add(p);
                }));
        cases.add(mutatedCase("15-problem-id-gap-in-same-exec", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).put("problem_id", "p8")));
        cases.add(mutatedCase("16-problem-no-disagrees-with-problem-id", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).put("problem_no", 99)));

        // C. kind、position 分流与实例/字段解析、candidate_sources 与链接期 steps（9 项）
        cases.add(mutatedCase("17-unknown-problem-kind", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6)).put("kind", "未知种类")));
        cases.add(mutatedCase("18-link-problem-with-instance-position", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(5)).put("position", "inst/s1[r01]/title")));
        cases.add(mutatedCase("19-filling-problem-with-def-position", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4)).put("position", "def/demo/root@1#title")));
        cases.add(mutatedCase("20-filling-problem-instance-not-found", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4)).put("position", "inst/s1[r99]/title")));
        cases.add(mutatedCase("21-filling-problem-field-not-declared", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4)).put("position", "inst/s1[r01]/no_such_field")));
        cases.add(mutatedCase("22-link-problem-with-candidate-sources", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(5)).putArray("candidate_sources").add("src/d1/1~2")));
        cases.add(mutatedCase("23-non-list-field-with-candidate-sources", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4)).putArray("candidate_sources").add("src/d1/1~2")));
        cases.add(mutatedCase("24-candidate-sources-range-out-of-bounds", baseValidProbJson,
                root -> ((ArrayNode) root.path("problems").get(2).get("candidate_sources")).set(0, MAPPER.getNodeFactory().textNode("src/d1/1~999"))));
        cases.add(mutatedCase("25-link-problem-with-non-empty-steps", baseValidProbJson,
                root -> ((ArrayNode) root.path("problems").get(5).get("steps")).addObject()
                        .put("action", "重试")
                        .put("result", "链接期不允许步骤")));

        // D. found_at、judgment、cause_problem_id、steps 序号/列宽与生命周期组合（17 项）
        cases.add(mutatedCase("26-found-at-static-check-missing-version", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4).get("found_at"))
                        .put("position", "def/demo/root#类型校验1")));
        cases.add(mutatedCase("27-found-at-static-check-with-check-text", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4).get("found_at"))
                        .put("check_text", "{title} 不为空")));
        cases.add(mutatedCase("28-found-at-builtin-check-with-check-text", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(6).get("found_at"))
                        .put("check_text", "base_is_value_type")));
        cases.add(mutatedCase("29-found-at-dynamic-check-missing-check-text", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(0).get("found_at")).remove("check_text")));
        cases.add(mutatedCase("30-found-at-verification-unknown-name", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(1).get("found_at")).put("name", "未知核验")));
        cases.add(mutatedCase("31-judgment-system-expr-syntax-invalid", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(0).get("judgment")).put("expression", "{dyn_score} 属于")));
        cases.add(mutatedCase("32-judgment-evidence-out-of-bounds", baseValidProbJson,
                root -> ((ArrayNode) root.path("problems").get(1).path("judgment").get("evidence"))
                        .set(0, MAPPER.getNodeFactory().textNode("src/d1/1~999"))));
        cases.add(mutatedCase("33-cause-problem-id-self-ref", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(1)).put("cause_problem_id", "p2")));
        cases.add(mutatedCase("34-cause-problem-id-forward-ref", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(1)).put("cause_problem_id", "p3")));
        cases.add(mutatedCase("35-cause-problem-id-not-found", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(1)).put("cause_problem_id", "p99")));
        cases.add(mutatedCase("36-steps-step-no-gap", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(0).path("steps").get(1)).put("step_no", 3)));
        cases.add(mutatedCase("37-steps-action-over-64", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(0).path("steps").get(0)).put("action", "动".repeat(65))));
        cases.add(mutatedCase("38-judgment-conclusion-over-128", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(1).get("judgment")).put("conclusion", "结".repeat(129))));
        cases.add(mutatedCase("39-lifecycle-user-kind-handed-to-design", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(1)).put("hand_to", "设计")));
        cases.add(mutatedCase("40-lifecycle-non-def-failed-converted", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(4)).put("outcome", "已转为其他问题")));
        cases.add(mutatedCase("41-lifecycle-under-dispatched-open", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(3)).remove("outcome")));
        cases.add(mutatedCase("42-lifecycle-link-version-unavailable-wrong-hand-to", baseValidProbJson,
                root -> ((ObjectNode) root.path("problems").get(5)).put("hand_to", "前一环节")));

        // E. state.instances 受阻状态、聚合一致性与 blocked_by_problem 外键联合不变量（10 项）
        cases.add(mutatedCase("43-blocked-field-missing-blocked-by-problem", baseValidProbJson,
                root -> findField(root, 0, "opt_note").remove("blocked_by_problem")));
        cases.add(mutatedCase("44-non-blocked-field-with-blocked-by-problem", baseValidProbJson,
                root -> findField(root, 0, "title").put("blocked_by_problem", "p1")));
        cases.add(mutatedCase("45-single-field-result-blocked-problem-mismatch", baseValidProbJson,
                root -> ((ObjectNode) findField(root, 0, "dyn_score").get("result")).put("blocked_by_problem", "p3")));
        cases.add(mutatedCase("46-blocked-by-problem-not-found-in-exec", baseValidProbJson,
                root -> findField(root, 0, "opt_note").put("blocked_by_problem", "p99")));
        cases.add(mutatedCase("47-blocked-by-problem-exists-only-in-other-exec", baseValidProbJson,
                root -> findField(root, 3, "opt_note").put("blocked_by_problem", "p3")));
        cases.add(mutatedCase("48-blocked-by-problem-unhanded-to-design", baseValidProbJson,
                root -> findField(root, 0, "opt_note").put("blocked_by_problem", "p2")));
        cases.add(mutatedCase("49-blocked-by-problem-non-blocking-under-dispatched", baseValidProbJson,
                root -> findField(root, 0, "opt_note").put("blocked_by_problem", "p4")));
        cases.add(mutatedCase("50-list-field-blocked-aggregation-status-mismatch", baseValidProbJson,
                root -> findField(root, 0, "tags").put("status", "待引导")));
        cases.add(mutatedCase("51-list-field-blocked-first-item-problem-mismatch", baseValidProbJson,
                root -> findField(root, 0, "tags").put("blocked_by_problem", "p3")));
        cases.add(mutatedCase("52-list-item-blocked-by-non-blocking-under-dispatched", baseValidProbJson,
                root -> ((ObjectNode) findField(root, 0, "tags").path("items").get(2))
                        .put("blocked_by_problem", "p4")));

        assertThat(cases).hasSize(52);

        String expectedEmptyText = CanonicalJsonPrinter.printJsonNode(ProbStateExporter.emptyState());
        for (InvalidStateCase tc : cases) {
            JsonNode stateNode = MAPPER.readTree(tc.stateJson());
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> ProbStateSeeder.seed(
                        sandbox.dataSource(),
                        stateNode,
                        true,
                        ProbCapabilities.GET
                ))
                        .as("反例 [" + tc.label() + "] ProbStateSeeder.seed 必须抛出 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);

                ObjectNode afterRollback = ProbStateExporter.read(sandbox.dataSource());
                assertThat(CanonicalJsonPrinter.printJsonNode(afterRollback))
                        .as("反例 [" + tc.label() + "] 回滚后数据库必须与 emptyState() 逐字节一致零残留")
                        .isEqualTo(expectedEmptyText);
            }

            ObjectNode fullInput = MAPPER.createObjectNode();
            fullInput.set("state", stateNode);
            fullInput.put("execution_id", "r01");
            fullInput.put("problem_id", "p1");
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(ProbCapabilities.GET, fullInput))
                    .as("反例 [" + tc.label() + "] 经 DefaultCapabilities 调用必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    // =========================================================================
    // 5. ProbStateExpectation 单点篡改反例测试（覆盖全部 5 个有状态能力 + prob.table_config）
    // =========================================================================

    @Test
    void probStateExpectationCatchesConservationDriftLinkageOmissionsAndKeyOrderMutationsAcrossAllCapabilities()
            throws Exception {
        // 先验证无状态 prob.table_config 响应键序与结构核对反例
        JsonNode validTableAll = DefaultCapabilities.registry()
                .newCallContext()
                .call(ProbCapabilities.TABLE_CONFIG, MAPPER.createObjectNode());
        assertThat(ProbStateExpectation.verifyTableConfigResponse(MAPPER.createObjectNode(), validTableAll)).isEmpty();

        ObjectNode badTableOrder = validTableAll.deepCopy();
        ObjectNode entry0 = (ObjectNode) badTableOrder.path("ok").path("entries").get(0);
        ObjectNode scrambledCfg = MAPPER.createObjectNode();
        scrambledCfg.put("phase", entry0.get("phase").textValue());
        scrambledCfg.put("kind", entry0.get("kind").textValue());
        entry0.properties().forEach(e -> {
            if (!"phase".equals(e.getKey()) && !"kind".equals(e.getKey())) {
                scrambledCfg.set(e.getKey(), e.getValue().deepCopy());
            }
        });
        ((ArrayNode) badTableOrder.path("ok").path("entries")).set(0, scrambledCfg);
        assertThat(ProbStateExpectation.verifyTableConfigResponse(MAPPER.createObjectNode(), badTableOrder)).isPresent();

        ObjectNode nonBlockingWithTargetStatus = validTableAll.deepCopy();
        ((ObjectNode) nonBlockingWithTargetStatus.path("ok").path("entries").get(9))
                .put("target_field_status", "受阻");
        assertThat(ProbStateExpectation.verifyTableConfigResponse(MAPPER.createObjectNode(), nonBlockingWithTargetStatus))
                .isPresent();

        // 在真实 H2 沙盒中生成全部 5 个有状态能力的真实合规 (before, input, response, after) 基线
        ObjectNode beforeRecord;
        ObjectNode recordIn = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "kind": "定义失败",
                  "position": "inst/s1[r01]/tags",
                  "candidate_sources": ["src/d1/1~3", "src/d1/4~6"],
                  "found_at": {
                    "kind": "校验",
                    "position": "dyn/s1[r01]/val_def#类型校验1",
                    "check_text": "{f1} 不为空"
                  },
                  "judgment": {
                    "kind": "判断",
                    "conclusion": "动态结构不匹配",
                    "evidence": ["src/d1/1~6"],
                    "reason": "缺少关键属性"
                  }
                }
                """);
        ObjectNode recordOk;
        ObjectNode afterRecord;

        ObjectNode appendIn = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "problem_id": "p1",
                  "action": "重新定义",
                  "result": "带着原因重试仍未通过"
                }
                """);
        ObjectNode appendOk;
        ObjectNode afterAppend;

        ObjectNode resolveIn = (ObjectNode) MAPPER.readTree("""
                {
                  "execution_id": "r01",
                  "problem_id": "p1",
                  "action": "交给设计",
                  "involved_fields": ["inst/s1[r01]/tags", "inst/s1[r01]/f1"]
                }
                """);
        ObjectNode resolveOk;
        ObjectNode afterResolve;

        ObjectNode getIn = (ObjectNode) MAPPER.readTree("{\"execution_id\": \"r01\", \"problem_id\": \"p1\"}");
        ObjectNode getOk;

        ObjectNode listIn = (ObjectNode) MAPPER.readTree("{\"execution_id\": \"r01\"}");
        ObjectNode listOk;

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            ProbStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/prob_host@1", "status": "执行中" }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "后状态篡改核对素材原文" }
                              ]
                            }
                            """.formatted(CONC_HOST_V1)),
                    true,
                    ProbCapabilities.RECORD
            );
            InstRuntimeService instSvc = new InstRuntimeService(ds);
            instSvc.createRoot("r01", List.of("src/d1"));
            instSvc.putField(new PutFieldInput(
                    "r01",
                    "f1",
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    true,
                    literalItem("字段一值", "src/d1/1~4"),
                    false,
                    null
            ));
            instSvc.putField(new PutFieldInput(
                    "r01",
                    "tags",
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    List.of(
                            literalItem("签甲", "src/d1/1~2"),
                            literalItem("签乙", "src/d1/3~4")
                    )
            ));

            beforeRecord = ProbStateExporter.read(ds);
            ProbRuntimeService probSvc = new ProbRuntimeService(ds);

            ProblemSnapshot recorded = probSvc.record(new RecordProblemInput(
                    "r01",
                    "定义失败",
                    "inst/s1[r01]/tags",
                    List.of("src/d1/1~3", "src/d1/4~6"),
                    FoundAtInput.ofCheck("dyn/s1[r01]/val_def#类型校验1", "{f1} 不为空"),
                    JudgmentInput.ofJudgment("动态结构不匹配", List.of("src/d1/1~6"), "缺少关键属性"),
                    null
            ));
            recordOk = MAPPER.createObjectNode();
            recordOk.putObject("ok").set("problem", ProbStateExporter.toProblemJson(recorded));
            afterRecord = ProbStateExporter.read(ds);

            ProblemSnapshot appended = probSvc.appendStep("r01", "p1", "重新定义", "带着原因重试仍未通过");
            appendOk = MAPPER.createObjectNode();
            appendOk.putObject("ok").set("problem", ProbStateExporter.toProblemJson(appended));
            afterAppend = ProbStateExporter.read(ds);

            // involved_fields 故意传 [tags, f1]（逆序），返回的 updated_fields 必须按字段声明顺序排为 [f1, tags]
            ResolveProblemResult resolved = probSvc.resolve(new ResolveProblemInput(
                    "r01",
                    "p1",
                    "交给设计",
                    List.of("inst/s1[r01]/tags", "inst/s1[r01]/f1"),
                    null,
                    null
            ));
            resolveOk = MAPPER.createObjectNode();
            resolveOk.set("ok", ProbStateExporter.toResolveResultJson(resolved));
            afterResolve = ProbStateExporter.read(ds);

            ProblemSnapshot got = probSvc.get("r01", "p1");
            getOk = MAPPER.createObjectNode();
            getOk.putObject("ok").set("problem", ProbStateExporter.toProblemJson(got));

            List<ProblemSnapshot> listed = probSvc.list("r01");
            listOk = MAPPER.createObjectNode();
            listOk.set("ok", ProbStateExporter.toProblemListJson("r01", listed));
        }

        // 基线全部核对通过
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, afterRecord)).isEmpty();
        assertThat(ProbStateExpectation.verify(ProbCapabilities.APPEND_STEP, appendIn, appendOk, afterRecord, afterAppend)).isEmpty();
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RESOLVE, resolveIn, resolveOk, afterAppend, afterResolve)).isEmpty();
        assertThat(ProbStateExpectation.verify(ProbCapabilities.GET, getIn, getOk, afterResolve, afterResolve.deepCopy())).isEmpty();
        assertThat(ProbStateExpectation.verify(ProbCapabilities.LIST, listIn, listOk, afterResolve, afterResolve.deepCopy())).isEmpty();

        // 1. 守恒性破坏（library / allocated_ids / executions / material_docs）与顶层 6 键顺序打乱
        ObjectNode libTampered = afterRecord.deepCopy();
        ((ArrayNode) libTampered.path("library").path("designs"))
                .add(MAPPER.readTree("{\"name\":\"偷改设计\",\"status\":\"进行中\"}"));
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, libTampered)).isPresent();

        ObjectNode allocTampered = afterRecord.deepCopy();
        ((ArrayNode) allocTampered.get("allocated_ids")).add("r99");
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, allocTampered)).isPresent();

        ObjectNode execTampered = afterRecord.deepCopy();
        ((ObjectNode) execTampered.path("executions").get(0)).put("status", "已结束");
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, execTampered)).isPresent();

        ObjectNode docTampered = afterRecord.deepCopy();
        ((ObjectNode) docTampered.path("material_docs").get(0)).put("content", "偷改原文");
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, docTampered)).isPresent();

        ObjectNode topOrderScrambled = MAPPER.createObjectNode();
        topOrderScrambled.set("library", afterRecord.get("library").deepCopy());
        topOrderScrambled.set("allocated_ids", afterRecord.get("allocated_ids").deepCopy());
        topOrderScrambled.set("executions", afterRecord.get("executions").deepCopy());
        topOrderScrambled.set("material_docs", afterRecord.get("material_docs").deepCopy());
        topOrderScrambled.set("problems", afterRecord.get("problems").deepCopy());
        topOrderScrambled.set("instances", afterRecord.get("instances").deepCopy());
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, topOrderScrambled)).isPresent();

        // 2. prob.record / prob.append_step 越界修改 instances，或 append_step 偷改非 steps 属性 / 漏记步骤
        ObjectNode recordMutatedInst = afterRecord.deepCopy();
        ((ObjectNode) recordMutatedInst.path("instances").get(0).path("fields").get(1)).put("status", "待引导");
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, recordMutatedInst)).isPresent();

        ObjectNode recordMissingProb = afterRecord.deepCopy();
        ((ArrayNode) recordMissingProb.get("problems")).removeAll();
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RECORD, recordIn, recordOk, beforeRecord, recordMissingProb)).isPresent();

        ObjectNode appendMutatedInst = afterAppend.deepCopy();
        ((ObjectNode) appendMutatedInst.path("instances").get(0).path("fields").get(1)).put("status", "待引导");
        assertThat(ProbStateExpectation.verify(ProbCapabilities.APPEND_STEP, appendIn, appendOk, afterRecord, appendMutatedInst)).isPresent();

        ObjectNode appendMutatedReasonOk = appendOk.deepCopy();
        ((ObjectNode) appendMutatedReasonOk.path("ok").path("problem").path("judgment")).put("reason", "被篡改理由");
        ObjectNode afterAppendMutatedReason = afterAppend.deepCopy();
        ((ObjectNode) afterAppendMutatedReason.path("problems").get(0).path("judgment")).put("reason", "被篡改理由");
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.APPEND_STEP, appendIn, appendMutatedReasonOk, afterRecord, afterAppendMutatedReason)).isPresent();

        // 3. prob.resolve 越界修改兄弟字段 f2、漏改列表项 run_field_value 状态、updated_fields 排序错误
        ObjectNode resolveMutatedSibling = afterResolve.deepCopy();
        ((ObjectNode) resolveMutatedSibling.path("instances").get(0).path("fields").get(1)).put("status", "待引导");
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.RESOLVE, resolveIn, resolveOk, afterAppend, resolveMutatedSibling)).isPresent();

        ObjectNode resolveOmittedListItem = afterResolve.deepCopy();
        ObjectNode item1 = (ObjectNode) resolveOmittedListItem.path("instances").get(0).path("fields").get(2).path("items").get(1);
        item1.put("status", "已确认");
        item1.remove("blocked_by_problem");
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.RESOLVE, resolveIn, resolveOk, afterAppend, resolveOmittedListItem)).isPresent();

        ObjectNode resolveWrongUpdatedOrderOk = resolveOk.deepCopy();
        ArrayNode origUf = (ArrayNode) resolveOk.path("ok").path("updated_fields");
        ArrayNode reversedUf = MAPPER.createArrayNode();
        reversedUf.add(origUf.get(1).deepCopy());
        reversedUf.add(origUf.get(0).deepCopy());
        ((ObjectNode) resolveWrongUpdatedOrderOk.path("ok")).set("updated_fields", reversedUf);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.RESOLVE, resolveIn, resolveWrongUpdatedOrderOk, afterAppend, afterResolve)).isPresent();

        // 4. 只读能力（prob.get / prob.list）与错误响应后状态漂移
        assertThat(ProbStateExpectation.verify(ProbCapabilities.GET, getIn, getOk, beforeRecord, afterResolve)).isPresent();
        assertThat(ProbStateExpectation.verify(ProbCapabilities.LIST, listIn, listOk, beforeRecord, afterResolve)).isPresent();
        ObjectNode errResp = (ObjectNode) MAPPER.readTree("{\"error\": \"INSTANCE_IMMUTABLE\"}");
        assertThat(ProbStateExpectation.verify(ProbCapabilities.RESOLVE, resolveIn, errResp, afterAppend, afterResolve)).isPresent();

        // 5. 值完全相等但打乱 ProblemSnapshot / found_at / judgment / steps / FieldStateSummary / ok 键顺序
        // 5a. ProblemSnapshot 键顺序打乱（execution_id 排在 problem_id 前）
        ObjectNode scrambledProbSnapOk = getOk.deepCopy();
        ObjectNode origProb = (ObjectNode) getOk.path("ok").path("problem");
        ObjectNode reorderedProb = MAPPER.createObjectNode();
        reorderedProb.put("execution_id", origProb.get("execution_id").textValue());
        reorderedProb.put("problem_id", origProb.get("problem_id").textValue());
        origProb.properties().forEach(e -> {
            if (!"execution_id".equals(e.getKey()) && !"problem_id".equals(e.getKey())) {
                reorderedProb.set(e.getKey(), e.getValue().deepCopy());
            }
        });
        ((ObjectNode) scrambledProbSnapOk.path("ok")).set("problem", reorderedProb);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.GET, getIn, scrambledProbSnapOk, afterResolve, afterResolve.deepCopy())).isPresent();

        // 5b. found_at 键顺序打乱（check_text 排在 position 前）
        ObjectNode scrambledFoundAtOk = getOk.deepCopy();
        ObjectNode origFa = (ObjectNode) origProb.get("found_at");
        ObjectNode badFa = MAPPER.createObjectNode();
        badFa.put("kind", origFa.get("kind").textValue());
        badFa.put("check_text", origFa.get("check_text").textValue());
        badFa.put("position", origFa.get("position").textValue());
        ((ObjectNode) scrambledFoundAtOk.path("ok").path("problem")).set("found_at", badFa);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.GET, getIn, scrambledFoundAtOk, afterResolve, afterResolve.deepCopy())).isPresent();

        // 5c. judgment 键顺序打乱（reason 排在 evidence 前）
        ObjectNode scrambledJudgmentOk = getOk.deepCopy();
        ObjectNode origJg = (ObjectNode) origProb.get("judgment");
        ObjectNode badJg = MAPPER.createObjectNode();
        badJg.put("kind", origJg.get("kind").textValue());
        badJg.put("conclusion", origJg.get("conclusion").textValue());
        badJg.put("reason", origJg.get("reason").textValue());
        badJg.set("evidence", origJg.get("evidence").deepCopy());
        ((ObjectNode) scrambledJudgmentOk.path("ok").path("problem")).set("judgment", badJg);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.GET, getIn, scrambledJudgmentOk, afterResolve, afterResolve.deepCopy())).isPresent();

        // 5d. steps[*] 键顺序打乱（action 排在 step_no 前）
        ObjectNode scrambledStepsOk = getOk.deepCopy();
        ObjectNode origStep0 = (ObjectNode) origProb.path("steps").get(0);
        ObjectNode badStep0 = MAPPER.createObjectNode();
        badStep0.put("action", origStep0.get("action").textValue());
        badStep0.put("step_no", origStep0.get("step_no").intValue());
        badStep0.put("result", origStep0.get("result").textValue());
        ((ArrayNode) scrambledStepsOk.path("ok").path("problem").path("steps")).set(0, badStep0);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.GET, getIn, scrambledStepsOk, afterResolve, afterResolve.deepCopy())).isPresent();

        // 5e. FieldStateSummary 键顺序打乱（blocked_by_problem 排在 status 前）
        ObjectNode scrambledSummaryOk = resolveOk.deepCopy();
        ObjectNode origSum0 = (ObjectNode) resolveOk.path("ok").path("updated_fields").get(0);
        ObjectNode badSum0 = MAPPER.createObjectNode();
        badSum0.put("instance_id", origSum0.get("instance_id").textValue());
        badSum0.put("field", origSum0.get("field").textValue());
        badSum0.put("position", origSum0.get("position").textValue());
        badSum0.put("blocked_by_problem", origSum0.get("blocked_by_problem").textValue());
        badSum0.put("status", origSum0.get("status").textValue());
        ((ArrayNode) scrambledSummaryOk.path("ok").path("updated_fields")).set(0, badSum0);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.RESOLVE, resolveIn, scrambledSummaryOk, afterAppend, afterResolve)).isPresent();

        // 5f. prob.resolve 与 prob.list 顶层 ok 键顺序打乱
        ObjectNode scrambledResolveTopOk = MAPPER.createObjectNode();
        ObjectNode badResInner = MAPPER.createObjectNode();
        badResInner.set("updated_fields", resolveOk.path("ok").path("updated_fields").deepCopy());
        badResInner.set("problem", resolveOk.path("ok").path("problem").deepCopy());
        scrambledResolveTopOk.set("ok", badResInner);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.RESOLVE, resolveIn, scrambledResolveTopOk, afterAppend, afterResolve)).isPresent();

        ObjectNode scrambledListTopOk = MAPPER.createObjectNode();
        ObjectNode badListInner = MAPPER.createObjectNode();
        badListInner.set("problems", listOk.path("ok").path("problems").deepCopy());
        badListInner.put("execution_id", "r01");
        scrambledListTopOk.set("ok", badListInner);
        assertThat(ProbStateExpectation.verify(
                ProbCapabilities.LIST, listIn, scrambledListTopOk, afterResolve, afterResolve.deepCopy())).isPresent();
    }

    // =========================================================================
    // 6. 双端共享（H2 & MySQL InnoDB）三场景并发写验证
    // =========================================================================

    @Test
    void concurrentScenariosABCPassOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = verifyThreeConcurrentScenarios(sandbox.dataSource(), "H2");
            assertThat(summary).contains("三场景问题记录与字段联动行锁并发核对全部通过");
        }
    }

    static String verifyThreeConcurrentScenarios(DataSource dataSource, String engineLabel) throws Exception {
        Throwable primary = null;
        try {
            verifyScenarioAConcurrentRecordSequentialProblemNos(dataSource, engineLabel);
            verifyScenarioBConcurrentAppendStepSequentialStepNos(dataSource, engineLabel);
            verifyScenarioCConcurrentResolveBlockedVsInstCompleteAndVoidSubtreeG4(dataSource, engineLabel);
            return engineLabel + " 三场景问题记录与字段联动行锁并发核对全部通过";
        } catch (Throwable t) {
            primary = t;
            if (t instanceof Exception ex) {
                throw ex;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(t);
        } finally {
            try (Connection conn = dataSource.getConnection()) {
                TypeLibraryTestCleaner.clearAllTypeTables(conn);
            } catch (Throwable cleanupEx) {
                if (primary != null) {
                    primary.addSuppressed(cleanupEx);
                } else if (cleanupEx instanceof Exception ex) {
                    throw ex;
                } else if (cleanupEx instanceof Error err) {
                    throw err;
                } else {
                    throw new RuntimeException(cleanupEx);
                }
            }
        }
    }

    private static void verifyScenarioAConcurrentRecordSequentialProblemNos(
            DataSource dataSource,
            String engineLabel
    ) throws Exception {
        resetWithBuiltins(dataSource);
        ProbStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/prob_host@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "并发问题登记测试素材原文共十六字" }
                          ],
                          "instances": [
                            { "instance_id": "r01", "execution_id": "r01", "type": "def/conc/prob_host@1" }
                          ]
                        }
                        """.formatted(CONC_HOST_V1)),
                true,
                ProbCapabilities.RECORD
        );

        int threads = 12;
        ProbRuntimeService service = new ProbRuntimeService(dataSource);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ProblemSnapshot>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                final int idx = i + 1;
                futures.add(pool.submit(timedTask(ready, start, () -> service.record(new RecordProblemInput(
                        "r01",
                        "缺失",
                        "inst/s1[r01]/f1",
                        null,
                        FoundAtInput.ofVerification("抽取查找"),
                        JudgmentInput.ofJudgment("并发未找到-" + idx, List.of("src/d1/1~4"), "线程-" + idx),
                        null
                )))));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Set<Integer> assignedNos = new TreeSet<>();
            Set<String> assignedIds = new HashSet<>();
            for (Future<ProblemSnapshot> f : futures) {
                ProblemSnapshot snap = f.get(30, TimeUnit.SECONDS);
                assertThat(assignedNos.add(snap.problemNo()))
                        .as(engineLabel + ": 并发 prob.record 不得出现重复 problem_no")
                        .isTrue();
                assignedIds.add(snap.problemId());
            }

            List<Integer> expected1ToN = new ArrayList<>(threads);
            List<String> expectedIds = new ArrayList<>(threads);
            for (int no = 1; no <= threads; no++) {
                expected1ToN.add(no);
                expectedIds.add("p" + no);
            }
            assertThat(assignedNos).containsExactlyElementsOf(expected1ToN);
            assertThat(assignedIds).containsExactlyInAnyOrderElementsOf(expectedIds);

            List<ProblemSnapshot> listed = service.list("r01");
            assertThat(listed).hasSize(threads);
            assertThat(listed).extracting(ProblemSnapshot::problemNo).containsExactlyElementsOf(expected1ToN);
            assertThat(listed).extracting(ProblemSnapshot::problemId).containsExactlyElementsOf(expectedIds);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    private static void verifyScenarioBConcurrentAppendStepSequentialStepNos(
            DataSource dataSource,
            String engineLabel
    ) throws Exception {
        resetWithBuiltins(dataSource);
        ProbStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/prob_host@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "并发追加经过步骤测试素材原文" }
                          ],
                          "instances": [
                            { "instance_id": "r01", "execution_id": "r01", "type": "def/conc/prob_host@1" }
                          ],
                          "problems": [
                            {
                              "problem_id": "p1",
                              "execution_id": "r01",
                              "kind": "缺失",
                              "position": "inst/s1[r01]/f1",
                              "found_at": { "kind": "核验", "name": "抽取查找" },
                              "judgment": { "kind": "判断", "conclusion": "未找到", "reason": "初始未找到" }
                            }
                          ]
                        }
                        """.formatted(CONC_HOST_V1)),
                true,
                ProbCapabilities.APPEND_STEP
        );

        int threads = 12;
        ProbRuntimeService service = new ProbRuntimeService(dataSource);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ProblemSnapshot>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                final int idx = i + 1;
                futures.add(pool.submit(timedTask(ready, start, () -> service.appendStep(
                        "r01",
                        "p1",
                        "并发处理动作-" + idx,
                        "并发处理结果-" + idx
                ))));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Set<Integer> observedStepCounts = new TreeSet<>();
            for (Future<ProblemSnapshot> f : futures) {
                ProblemSnapshot snap = f.get(30, TimeUnit.SECONDS);
                observedStepCounts.add(snap.steps().size());
            }

            List<Integer> expected1ToM = new ArrayList<>(threads);
            for (int s = 1; s <= threads; s++) {
                expected1ToM.add(s);
            }
            assertThat(observedStepCounts)
                    .as(engineLabel + ": 并发 prob.append_step 返回快照的步骤数必须严格构成 1..M 双射、零陈旧快照撕裂")
                    .containsExactlyElementsOf(expected1ToM);

            ProblemSnapshot finalProb = service.get("r01", "p1");
            assertThat(finalProb.steps()).hasSize(threads);
            assertThat(finalProb.steps())
                    .extracting(ProblemSnapshot.ProblemStepEntry::stepNo)
                    .containsExactlyElementsOf(expected1ToM);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    private static void verifyScenarioCConcurrentResolveBlockedVsInstCompleteAndVoidSubtreeG4(
            DataSource dataSource,
            String engineLabel
    ) throws Exception {
        // C1. 并发 prob.resolve("交给设计" -> "受阻") 与 inst.complete 竞争同一宿主实例（8 轮）
        for (int round = 1; round <= 8; round++) {
            seedHostInstanceWithOpenDesignProblemForScenarioC(dataSource);
            ProbRuntimeService probSvc = new ProbRuntimeService(dataSource);
            InstRuntimeService instSvc = new InstRuntimeService(dataSource);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                AtomicReference<ProbErrorCode> resolveErr = new AtomicReference<>();

                Future<ResolveProblemResult> resolveFuture = pool.submit(timedTask(ready, start, () -> {
                    try {
                        return probSvc.resolve(new ResolveProblemInput(
                                "r01",
                                "p1",
                                "交给设计",
                                List.of("inst/s1[r01]/f1", "inst/s1[r01]/tags[r03]"),
                                null,
                                null
                        ));
                    } catch (ProbException ex) {
                        resolveErr.set(ex.code());
                        return null;
                    }
                }));
                Future<InstanceSnapshot> completeFuture = pool.submit(timedTask(ready, start, () -> instSvc.complete("r01")));

                assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
                start.countDown();

                ResolveProblemResult resolveRes = resolveFuture.get(30, TimeUnit.SECONDS);
                InstanceSnapshot completeSnap = completeFuture.get(30, TimeUnit.SECONDS);
                assertThat(completeSnap.status()).isEqualTo(InstanceStatus.COMPLETED);

                ProblemSnapshot finalProb = probSvc.get("r01", "p1");
                InstanceSnapshot finalInst = instSvc.get("r01");
                assertThat(finalInst.status()).isEqualTo(InstanceStatus.COMPLETED);

                FieldStateSnapshot f1Snap = finalInst.fields().get(0);
                FieldStateSnapshot tagsSnap = finalInst.fields().get(2);

                if (resolveRes == null) {
                    // 串行等价序 1：inst.complete 先获锁 -> prob.resolve 必须精确报 INSTANCE_IMMUTABLE，问题未结且已完成实例零脏写
                    assertThat(resolveErr.get())
                            .as(engineLabel + " C1 round " + round + ": inst.complete 先提交时 prob.resolve 必须报 INSTANCE_IMMUTABLE")
                            .isEqualTo(ProbErrorCode.INSTANCE_IMMUTABLE);
                    assertThat(finalProb.handTo()).isNull();
                    assertThat(finalProb.outcome()).isNull();
                    assertThat(f1Snap.status()).isEqualTo(FieldStatus.CONFIRMED);
                    assertThat(f1Snap.blockedByProblem()).isNull();
                    assertThat(tagsSnap.status()).isEqualTo(FieldStatus.CONFIRMED);
                    assertThat(tagsSnap.blockedByProblem()).isNull();
                    assertThat(tagsSnap.items().get(1).status()).isEqualTo(FieldStatus.CONFIRMED);
                } else {
                    // 串行等价序 2：prob.resolve 先获锁提交 -> 问题与受阻字段/列表项原子落库，随后 inst.complete 看到受阻态并完成
                    assertThat(resolveErr.get()).isNull();
                    assertThat(finalProb.handTo()).isEqualTo(ProblemHandTo.DESIGN);
                    assertThat(finalProb.outcome()).isEqualTo(ProblemOutcome.HANDED_TO_DESIGN);
                    assertThat(f1Snap.status()).isEqualTo(FieldStatus.BLOCKED);
                    assertThat(f1Snap.blockedByProblem()).isEqualTo("p1");
                    assertThat(tagsSnap.status()).isEqualTo(FieldStatus.BLOCKED);
                    assertThat(tagsSnap.blockedByProblem()).isEqualTo("p1");
                    assertThat(tagsSnap.items().get(0).status()).isEqualTo(FieldStatus.CONFIRMED);
                    assertThat(tagsSnap.items().get(1).status()).isEqualTo(FieldStatus.BLOCKED);
                    assertThat(tagsSnap.items().get(1).blockedByProblem()).isEqualTo("p1");
                    assertThat(completeSnap.fields().get(0).status()).isEqualTo(FieldStatus.BLOCKED);
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }

        // C2. 并发 prob.resolve("交给设计" -> "受阻") 与 inst.void_subtree 竞争同一宿主实例（8 轮）
        for (int round = 1; round <= 8; round++) {
            seedHostInstanceWithOpenDesignProblemForScenarioC(dataSource);
            ProbRuntimeService probSvc = new ProbRuntimeService(dataSource);
            InstRuntimeService instSvc = new InstRuntimeService(dataSource);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                AtomicReference<ProbErrorCode> resolveErr = new AtomicReference<>();

                Future<ResolveProblemResult> resolveFuture = pool.submit(timedTask(ready, start, () -> {
                    try {
                        return probSvc.resolve(new ResolveProblemInput(
                                "r01",
                                "p1",
                                "交给设计",
                                List.of("inst/s1[r01]/f1", "inst/s1[r01]/tags[r03]"),
                                null,
                                null
                        ));
                    } catch (ProbException ex) {
                        resolveErr.set(ex.code());
                        return null;
                    }
                }));
                Future<VoidSubtreeResult> voidFuture = pool.submit(timedTask(
                        ready,
                        start,
                        () -> instSvc.voidSubtree("r01", "并发作废重做", null)
                ));

                assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
                start.countDown();

                ResolveProblemResult resolveRes = resolveFuture.get(30, TimeUnit.SECONDS);
                VoidSubtreeResult voidRes = voidFuture.get(30, TimeUnit.SECONDS);
                assertThat(voidRes.voidedIds()).containsExactly("r01", "r02", "r03");

                ProblemSnapshot finalProb = probSvc.get("r01", "p1");
                InstanceSnapshot finalInst = instSvc.get("r01");
                assertThat(finalInst.voided()).isTrue();

                FieldStateSnapshot f1Snap = finalInst.fields().get(0);
                FieldStateSnapshot tagsSnap = finalInst.fields().get(2);

                if (resolveRes == null) {
                    // 串行等价序 1：inst.void_subtree 先获锁 -> prob.resolve 必须精确报 INSTANCE_IMMUTABLE，问题未结且已作废实例零脏写
                    assertThat(resolveErr.get())
                            .as(engineLabel + " C2 round " + round + ": inst.void_subtree 先提交时 prob.resolve 必须报 INSTANCE_IMMUTABLE")
                            .isEqualTo(ProbErrorCode.INSTANCE_IMMUTABLE);
                    assertThat(finalProb.handTo()).isNull();
                    assertThat(finalProb.outcome()).isNull();
                    assertThat(f1Snap.status()).isEqualTo(FieldStatus.CONFIRMED);
                    assertThat(tagsSnap.status()).isEqualTo(FieldStatus.CONFIRMED);
                } else {
                    // 串行等价序 2：prob.resolve 先获锁提交 -> 问题与受阻字段原子落库，随后 inst.void_subtree 作废实例
                    assertThat(resolveErr.get()).isNull();
                    assertThat(finalProb.handTo()).isEqualTo(ProblemHandTo.DESIGN);
                    assertThat(finalProb.outcome()).isEqualTo(ProblemOutcome.HANDED_TO_DESIGN);
                    assertThat(f1Snap.status()).isEqualTo(FieldStatus.BLOCKED);
                    assertThat(f1Snap.blockedByProblem()).isEqualTo("p1");
                    assertThat(tagsSnap.status()).isEqualTo(FieldStatus.BLOCKED);
                    assertThat(tagsSnap.blockedByProblem()).isEqualTo("p1");
                    assertThat(voidRes.rootVoided().fields().get(0).status()).isEqualTo(FieldStatus.BLOCKED);
                }
            } finally {
                shutdownAndAwait(pool);
            }
        }
    }

    private static void seedHostInstanceWithOpenDesignProblemForScenarioC(DataSource dataSource) throws Exception {
        resetWithBuiltins(dataSource);
        ProbStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r01", "r02", "r03"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/prob_host@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "并发交错G4核对素材原文" }
                          ],
                          "instances": [
                            {
                              "instance_id": "r01",
                              "execution_id": "r01",
                              "type": "def/conc/prob_host@1",
                              "fields": [
                                {
                                  "field": "f1",
                                  "status": "已确认",
                                  "result": {
                                    "value_kind": "字面量",
                                    "value": "初始值一",
                                    "source": { "kind": "原文", "materials": ["src/d1/1~4"] },
                                    "status": "已确认"
                                  }
                                },
                                {
                                  "field": "tags",
                                  "status": "已确认",
                                  "items": [
                                    {
                                      "item_seq": 1,
                                      "item_id": "r02",
                                      "value_kind": "字面量",
                                      "value": "签一",
                                      "source": { "kind": "原文", "materials": ["src/d1/1~2"] },
                                      "status": "已确认"
                                    },
                                    {
                                      "item_seq": 2,
                                      "item_id": "r03",
                                      "value_kind": "字面量",
                                      "value": "签二",
                                      "source": { "kind": "原文", "materials": ["src/d1/3~4"] },
                                      "status": "已确认"
                                    }
                                  ]
                                }
                              ]
                            }
                          ],
                          "problems": [
                            {
                              "problem_id": "p1",
                              "execution_id": "r01",
                              "kind": "定义失败",
                              "position": "inst/s1[r01]/f1",
                              "found_at": { "kind": "核验", "name": "动态定义静态检查" },
                              "judgment": { "kind": "判断", "conclusion": "定义不合法", "reason": "准备并发交给设计" }
                            }
                          ]
                        }
                        """.formatted(CONC_HOST_V1)),
                true,
                ProbCapabilities.RESOLVE
        );
    }

    // =========================================================================
    // 7. me.mzj.baton.lang.* 仅挂载 Jackson 三 JAR 的独立 javac 纯净编译验证
    // =========================================================================

    @Test
    void langKernelWithProbPackageCompilesCleanlyWithSystemJavaCompilerAndJacksonJarsOnly(@TempDir Path tempDir)
            throws Exception {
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
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/prob/ProbRuntimeService.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/prob/ProblemHandlerRegistry.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/prob/state/ProbStateSeeder.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/prob/state/ProbStateExporter.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/prob/state/ProbStateExpectation.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/cases/ProbCapabilities.class"))).isTrue();
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private static ExtractionInput literalItem(String value, String materialPos) {
        return new ExtractionInput(
                ValueKind.LITERAL,
                value,
                null,
                null,
                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of(materialPos)),
                FieldStatus.CONFIRMED,
                null,
                null
        );
    }

    private static <T> Callable<T> timedTask(
            CountDownLatch ready,
            CountDownLatch start,
            Callable<T> action
    ) {
        return () -> {
            ready.countDown();
            if (!start.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发起跑信号超时");
            }
            return action.call();
        };
    }

    private static void shutdownAndAwait(ExecutorService pool) {
        pool.shutdownNow();
        try {
            pool.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void resetWithBuiltins(DataSource dataSource) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    private static List<String> fieldNamesOf(JsonNode obj) {
        List<String> names = new ArrayList<>();
        obj.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static JsonNode findFieldInInstanceJson(JsonNode instJson, String fieldIdent) {
        for (JsonNode f : instJson.path("fields")) {
            if (fieldIdent.equals(f.path("field").asText())) {
                return f;
            }
        }
        throw new IllegalArgumentException("实例 JSON 中未找到字段: " + fieldIdent);
    }

    private static ObjectNode findField(ObjectNode rootState, int instanceIdx, String fieldIdent) {
        ArrayNode fields = (ArrayNode) rootState.path("instances").get(instanceIdx).get("fields");
        for (int i = 0; i < fields.size(); i++) {
            ObjectNode f = (ObjectNode) fields.get(i);
            if (fieldIdent.equals(f.path("field").asText())) {
                return f;
            }
        }
        throw new IllegalArgumentException("基线实例 [" + instanceIdx + "] 中未找到字段: " + fieldIdent);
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

    private static InvalidStateCase mutatedCase(
            String label,
            String baseJson,
            java.util.function.Consumer<ObjectNode> mutator
    ) throws Exception {
        ObjectNode copy = (ObjectNode) MAPPER.readTree(baseJson);
        mutator.accept(copy);
        return new InvalidStateCase(label, copy.toString());
    }

    private record InvalidStateCase(String label, String stateJson) {
    }
}
