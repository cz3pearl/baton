package me.mzj.baton.lang.inst;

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
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.InstCapabilities;
import me.mzj.baton.lang.cases.SrcCapabilities;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.TypeLibraryTestCleaner;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.state.InstStateExpectation;
import me.mzj.baton.lang.inst.state.InstStateExpectation.Mismatch;
import me.mzj.baton.lang.inst.state.InstStateExporter;
import me.mzj.baton.lang.inst.state.InstStateSeeder;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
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
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 4.2 运行期实例、字段状态与提取结果存储单元测试矩阵：
 * <ol>
 *   <li>H2 上运行 {@link RunInstanceConstraintVerification#verifyAll(DataSource, String)} 验证五表 39 条命名约束与 25 列非空约束；</li>
 *   <li>通过 {@link CaseRunner#createDefault()} 运行 {@code /lang/TC-INST.json} 全量 164 条用例并逐条核对规范 JSON 键序逐字节一致；</li>
 *   <li>{@code src.*} 跨步状态隔离回归断言（写入实例数据后 {@link SrcStateExporter#read} 仍只输出 4 个顶层键，{@link SrcStateSeeder#seed} 传入含 {@code "instances"} 仍抛 {@link StateRejectedException}）；</li>
 *   <li>{@link InstStateSeeder} 正向边界（{@code "state": {}} 空对象放行与 {@code !stateKeyPresent} 脏数据源抛 {@link IllegalStateException}）及基于合法多实例基线 {@code state} 的 50 项单点违规反例矩阵（回滚零残留 + 转抛 {@link CapabilityInputException}）；</li>
 *   <li>{@link InstStateExpectation} 覆盖全部 7 个 {@code inst.*} 能力的后状态漂移、{@code G3}/{@code R2} 违反及值相等键序打乱单点篡改反例；</li>
 *   <li>双端共享三场景多线程并发写验证（含空表冷启动并发分配、跨执行并发分配与 {@code LinkException(STORAGE_CONFLICT)} 转换、同槽位竞争零额外标识消耗、同实例并发追加素材与写不同单值字段零陈旧快照撕裂）及 {@code me.mzj.baton.lang.*} 仅挂载 Jackson 三 JAR 的独立 {@code javac} 纯净编译验证。</li>
 * </ol>
 */
class InstRuntimeTest {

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
              ]
            }
            """;

    private static final String CONC_CHILD_V1 = """
            {
              "identifier": "def/conc/child",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发子项",
              "sentence": "{code}",
              "fields": [
                { "identifier": "code", "name": "编码", "quantity": "必填", "type": "def/core/text", "description": "编码" }
              ]
            }
            """;

    private static final String CONC_WIDE_V1 = """
            {
              "identifier": "def/conc/wide",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "并发宿主",
              "sentence": "{f1}[{f2} | 空二][{f3} | 空三][{f4} | 空四][{f5} | 空五][{f6} | 空六][{f7} | 空七][{f8} | 空八][{list_a} | 无甲][{list_b} | 无乙][{list_c} | 无丙][{list_d} | 无丁][{single_sub} | 无单][{sub_list} | 无子]",
              "fields": [
                { "identifier": "f1", "name": "字一", "quantity": "必填", "type": "def/core/text", "description": "一" },
                { "identifier": "f2", "name": "字二", "quantity": "可选", "type": "def/core/text", "description": "二" },
                { "identifier": "f3", "name": "字三", "quantity": "可选", "type": "def/core/text", "description": "三" },
                { "identifier": "f4", "name": "字四", "quantity": "可选", "type": "def/core/text", "description": "四" },
                { "identifier": "f5", "name": "字五", "quantity": "可选", "type": "def/core/text", "description": "五" },
                { "identifier": "f6", "name": "字六", "quantity": "可选", "type": "def/core/text", "description": "六" },
                { "identifier": "f7", "name": "字七", "quantity": "可选", "type": "def/core/text", "description": "七" },
                { "identifier": "f8", "name": "字八", "quantity": "可选", "type": "def/core/text", "description": "八" },
                { "identifier": "list_a", "name": "列甲", "quantity": "列表", "list_spec": { "min_items": 0 }, "type": "def/core/text", "description": "甲" },
                { "identifier": "list_b", "name": "列乙", "quantity": "列表", "list_spec": { "min_items": 0 }, "type": "def/core/text", "description": "乙" },
                { "identifier": "list_c", "name": "列丙", "quantity": "列表", "list_spec": { "min_items": 0 }, "type": "def/core/text", "description": "丙" },
                { "identifier": "list_d", "name": "列丁", "quantity": "列表", "list_spec": { "min_items": 0 }, "type": "def/core/text", "description": "丁" },
                { "identifier": "single_sub", "name": "单子", "quantity": "可选", "type": "def/conc/child@1" },
                { "identifier": "sub_list", "name": "子列", "quantity": "列表", "list_spec": { "min_items": 0 }, "type": "def/conc/child@1" }
              ]
            }
            """;

    @Test
    void runInstanceConstraintsPassOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = RunInstanceConstraintVerification.verifyAll(sandbox.dataSource(), "H2");
            assertThat(summary).contains("H2 V10 五张运行表物理约束反向核对全部通过");
        }
    }

    @Test
    void tcInstAll164CasesPassAndMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = InstRuntimeTest.class.getResourceAsStream("/lang/TC-INST.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-INST.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-INST");
        assertThat(group.cases()).hasSize(164);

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
    void srcStateExporterAndSeederRemainStrictlyIsolatedAfterV10InstanceDataPersisted() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            InstStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s, %s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "隔离核对素材原文" }
                              ]
                            }
                            """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1)),
                    true,
                    InstCapabilities.CREATE_ROOT
            );

            InstRuntimeService instService = new InstRuntimeService(ds);
            InstanceSnapshot root = instService.createRoot("r01", List.of("src/d1"));
            assertThat(root.instanceId()).isEqualTo("r01");

            // 写入 run_instance / run_instance_material / run_field_state 后，SrcStateExporter 仍只输出 4 个顶层键
            ObjectNode srcExported = SrcStateExporter.read(ds);
            List<String> srcKeys = new ArrayList<>();
            srcExported.fieldNames().forEachRemaining(srcKeys::add);
            assertThat(srcKeys).containsExactly("library", "allocated_ids", "executions", "material_docs");
            assertThat(InstStateExporter.read(ds).path("instances")).hasSize(1);
        }

        // SrcStateSeeder 传入含 "instances" 的状态仍精确抛 StateRejectedException（经 SrcCapabilities 转抛 CapabilityInputException）
        JsonNode stateWithInstances = MAPPER.readTree("{\"instances\": []}");
        try (H2SandboxDatabase srcSandbox = H2SandboxDatabase.open(true)) {
            assertThatThrownBy(() -> SrcStateSeeder.seed(
                    srcSandbox.dataSource(),
                    stateWithInstances,
                    true,
                    SrcCapabilities.LIST_DOCS
            ))
                    .isInstanceOf(StateRejectedException.class)
                    .hasMessageContaining("instances");
        }
        ObjectNode badSrcInput = MAPPER.createObjectNode();
        badSrcInput.set("state", stateWithInstances);
        badSrcInput.put("execution_id", "r01");
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        assertThatThrownBy(() -> ctx.call(SrcCapabilities.LIST_DOCS, badSrcInput))
                .isInstanceOf(CapabilityInputException.class);
    }

    @Test
    void instStateSeederAllowsEmptyStateObjectChecksDirtyDataSourceAndRejectsAll50SinglePointInvalidPreStates()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 1. 正向验证合法空对象 "state": {} 正常放行并预置为空运行状态
        try (H2SandboxDatabase emptyObjSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode seededEmpty = InstStateSeeder.seed(
                    emptyObjSandbox.dataSource(),
                    MAPPER.createObjectNode(),
                    true,
                    InstCapabilities.GET
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(seededEmpty))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(InstStateExporter.emptyState()));
        }
        JsonNode getNotFoundRes = registry.newCallContext()
                .call(InstCapabilities.GET, MAPPER.readTree("{\"state\": {}, \"instance_id\": \"r01\"}"));
        assertThat(getNotFoundRes).isEqualTo(MAPPER.readTree("{\"error\": \"INSTANCE_NOT_FOUND\"}"));

        JsonNode getKeyMissingRes = registry.newCallContext()
                .call(InstCapabilities.GET, MAPPER.readTree("{\"state\": {}}"));
        assertThat(getKeyMissingRes).isEqualTo(MAPPER.readTree("{\"error\": \"FORMAT_KEY_MISSING\"}"));

        // 2. !stateKeyPresent：干净沙盒返回 emptyState，存在残留数据时抛 IllegalStateException
        try (H2SandboxDatabase cleanSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode emptyActual = InstStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    InstCapabilities.GET
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(emptyActual))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(InstStateExporter.emptyState()));

            try (Connection conn = cleanSandbox.dataSource().getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'INSTANCE')");
            }
            assertThatThrownBy(() -> InstStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    InstCapabilities.GET
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未清理残留数据");
        }

        // 3. 构造并验证 100% 合法可落库的多实例基线 state
        String baseValidMultiInstJson = """
                {
                  "finalized": [%s, %s],
                  "allocated_ids": ["r01", "r20"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/demo/root@1", "status": "执行中" },
                    { "execution_id": "r02", "stage": "s2", "entry_type": "def/demo/root@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "首份测试素材原文内容共十二字" },
                    { "execution_id": "r02", "doc": "src/d1", "source": "原始数据", "content": "执行二原文" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/demo/root@1",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "旧根重做",
                      "voided_by": "r03",
                      "fields": [
                        {
                          "field": "tags",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r02",
                              "value_kind": "字面量",
                              "value": "旧树标签",
                              "source": { "kind": "原文", "materials": ["src/d1/1~4"] },
                              "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r11",
                      "execution_id": "r01",
                      "type": "def/demo/child@1",
                      "parent_instance_id": "r01",
                      "parent_field": "single_child",
                      "voided": true,
                      "void_reason": "随旧根作废",
                      "voided_by": "r03"
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/demo/root@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [
                        { "position": "src/d1/1~6", "source": "上层传下" }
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
                          "status": "暂缺",
                          "provided_by": "法务",
                          "provide_when": "下周一"
                        },
                        {
                          "field": "tags",
                          "status": "待引导",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r04",
                              "value_kind": "字面量",
                              "value": "标签甲",
                              "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                              "status": "已确认"
                            },
                            {
                              "item_seq": 2,
                              "item_id": "r05",
                              "value_kind": "字面量",
                              "value": "标签乙",
                              "source": { "kind": "原文", "materials": ["src/d1/4~6"] },
                              "status": "待引导"
                            }
                          ]
                        },
                        {
                          "field": "pick_tag",
                          "status": "已确认",
                          "result": {
                            "value_kind": "引用",
                            "ref_position": "inst/s1[r03]/tags[r04]",
                            "ref_target_id": "r04",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "val_def",
                          "status": "已确认",
                          "result": {
                            "value_kind": "定义数据",
                            "child_instance_id": "r06",
                            "source": { "kind": "定义", "materials": ["src/d1/1~6"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "dyn_score",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "95",
                            "source": {
                              "kind": "推断",
                              "basis_positions": ["inst/s1[r03]/title"],
                              "materials": ["src/d1/1~6"]
                            },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "single_child",
                          "status": "已确认",
                          "result": {
                            "value_kind": "下层实例",
                            "child_instance_id": "r07",
                            "source": { "kind": "原文", "materials": ["src/d1/1~6"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "children",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r08",
                              "item_position": "inst/s1[r03]/children[r08]",
                              "value_kind": "下层实例",
                              "child_instance_id": "r08",
                              "source": { "kind": "原文", "materials": ["src/d1/1~6"] },
                              "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r06",
                      "execution_id": "r01",
                      "type": "def/core/value_type_def",
                      "parent_instance_id": "r03",
                      "parent_field": "val_def",
                      "fields": [
                        {
                          "field": "base",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "def/core/number",
                            "source": { "kind": "定义", "materials": ["src/d1/1~6"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "min_value",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "0",
                            "source": { "kind": "定义", "materials": ["src/d1/1~6"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "max_value",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "100",
                            "source": { "kind": "定义", "materials": ["src/d1/1~6"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r07",
                      "execution_id": "r01",
                      "type": "def/demo/child@1",
                      "parent_instance_id": "r03",
                      "parent_field": "single_child",
                      "fields": [
                        {
                          "field": "label",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "单子标签",
                            "source": { "kind": "原文", "materials": ["src/d1/1~4"] },
                            "status": "已确认"
                          }
                        },
                        {
                          "field": "picked_from_pool",
                          "status": "已确认",
                          "result": {
                            "value_kind": "引用",
                            "ref_target_id": "r04",
                            "source": { "kind": "原文", "materials": ["src/d1/1~3"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r08",
                      "execution_id": "r01",
                      "type": "def/demo/child@1",
                      "parent_instance_id": "r03",
                      "parent_field": "children",
                      "item_seq": 1,
                      "fields": [
                        {
                          "field": "label",
                          "status": "已确认",
                          "result": {
                            "value_kind": "字面量",
                            "value": "列表子标签",
                            "source": { "kind": "原文", "materials": ["src/d1/1~4"] },
                            "status": "已确认"
                          }
                        }
                      ]
                    },
                    {
                      "instance_id": "r20",
                      "execution_id": "r02",
                      "type": "def/demo/root@1"
                    }
                  ]
                }
                """.formatted(DEMO_CHILD_V1, DEMO_ROOT_V1);

        try (H2SandboxDatabase baseCheck = H2SandboxDatabase.open(true)) {
            ObjectNode okBase = InstStateSeeder.seed(
                    baseCheck.dataSource(),
                    MAPPER.readTree(baseValidMultiInstJson),
                    true,
                    InstCapabilities.GET
            );
            assertThat(okBase.path("instances")).hasSize(7);
        }

        // 4. 基于已验证基线构造 50 项严格单点违规反例
        List<InvalidStateCase> cases = new ArrayList<>();

        // A. 顶层 state（5 项）
        cases.add(new InvalidStateCase("01-state-null", "null"));
        cases.add(new InvalidStateCase("02-state-array", "[]"));
        cases.add(new InvalidStateCase("03-unknown-top-key", "{\"extra\": 1}"));
        cases.add(new InvalidStateCase("04-corrupted-finalized", "{\"corrupted_finalized\": []}"));
        cases.add(new InvalidStateCase("05-problems-key-forbidden-in-42", "{\"problems\": []}"));

        // B. state.instances 容器与元素对象键结构（6 项）
        cases.add(mutatedCase("06-instances-not-array", baseValidMultiInstJson,
                root -> root.putObject("instances")));
        cases.add(mutatedCase("07-instance-elem-not-object", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).set(6, MAPPER.getNodeFactory().textNode("r20"))));
        cases.add(mutatedCase("08-instance-elem-empty-object", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).set(6, MAPPER.createObjectNode())));
        cases.add(mutatedCase("09-instance-prop-null", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).putNull("void_reason")));
        cases.add(mutatedCase("10-instance-unknown-key", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("position", "inst/s2[r20]")));
        cases.add(mutatedCase("11-instance-missing-required-type", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).remove("type")));

        // C. instance_id、item_id 词法/超长/重复与 execution_id 不存在（7 项）
        cases.add(mutatedCase("12-instance-id-lexical-invalid", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("instance_id", "Bad_20")));
        cases.add(mutatedCase("13-instance-id-over-32", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("instance_id", "r" + "1".repeat(32))));
        cases.add(mutatedCase("14-instance-id-duplicate", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("instance_id", "r03")));
        cases.add(mutatedCase("15-item-id-lexical-invalid", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "tags").path("items").get(1)).put("item_id", "9bad")));
        cases.add(mutatedCase("16-item-id-over-32", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "tags").path("items").get(1)).put("item_id", "r" + "2".repeat(32))));
        cases.add(mutatedCase("17-item-id-duplicate-with-instance", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "tags").path("items").get(1)).put("item_id", "r03")));
        cases.add(mutatedCase("18-execution-id-not-found", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("execution_id", "r99")));

        // D. 根实例不变量（4 项）
        cases.add(mutatedCase("19-root-with-parent-field", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("parent_field", "single_child")));
        cases.add(mutatedCase("20-root-with-item-seq", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("item_seq", 1)));
        cases.add(mutatedCase("21-root-type-mismatch-entry-type", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("type", "def/demo/child@1")));
        cases.add(mutatedCase("22-duplicate-active-root-in-exec", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r21")
                        .put("execution_id", "r02")
                        .put("type", "def/demo/root@1")));

        // E. 子实例父链、字段、类型、item_seq 与槽位唯一性不变量（8 项）
        cases.add(mutatedCase("23-child-parent-not-found", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/demo/child@1")
                        .put("parent_instance_id", "r99")
                        .put("parent_field", "children")
                        .put("item_seq", 2)));
        cases.add(mutatedCase("24-child-parent-cross-execution", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/demo/child@1")
                        .put("parent_instance_id", "r20")
                        .put("parent_field", "children")
                        .put("item_seq", 2)));
        cases.add(mutatedCase("25-parent-voided-child-active", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/demo/child@1")
                        .put("parent_instance_id", "r01")
                        .put("parent_field", "children")
                        .put("item_seq", 1)));
        cases.add(mutatedCase("26-child-parent-field-undeclared", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/demo/child@1")
                        .put("parent_instance_id", "r03")
                        .put("parent_field", "no_such_field")));
        cases.add(mutatedCase("27-child-type-mismatch-parent-field", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/core/value_type_def")
                        .put("parent_instance_id", "r03")
                        .put("parent_field", "children")
                        .put("item_seq", 2)));
        cases.add(mutatedCase("28-list-child-missing-item-seq", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/demo/child@1")
                        .put("parent_instance_id", "r03")
                        .put("parent_field", "children")));
        cases.add(mutatedCase("29-non-list-child-with-item-seq", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(4)).put("item_seq", 1)));
        cases.add(mutatedCase("30-duplicate-active-child-slot", baseValidMultiInstJson,
                root -> ((ArrayNode) root.get("instances")).addObject()
                        .put("instance_id", "r30")
                        .put("execution_id", "r01")
                        .put("type", "def/demo/child@1")
                        .put("parent_instance_id", "r03")
                        .put("parent_field", "children")
                        .put("item_seq", 1)));

        // F. voided / void_reason / voided_by 与实例 materials 边界（6 项）
        cases.add(mutatedCase("31-voided-missing-void-reason", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(1)).remove("void_reason")));
        cases.add(mutatedCase("32-void-reason-over-255", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(1)).put("void_reason", "废".repeat(256))));
        cases.add(mutatedCase("33-active-with-void-reason", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).put("void_reason", "未作废误带原因")));
        cases.add(mutatedCase("34-voided-by-inside-voided-subtree", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(0)).put("voided_by", "r11")));
        cases.add(mutatedCase("35-voided-by-cross-execution", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(0)).put("voided_by", "r20")));
        cases.add(mutatedCase("36-instance-material-out-of-bounds", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(2).path("materials").get(0))
                        .put("position", "src/d1/1~99")));

        // G. 字段状态、R3 推导位置、child_instance_id、跨旧作废根树引用、{base}/{path} 字面量及列宽（14 项）
        cases.add(mutatedCase("37-field-status-blocked-forbidden-in-42", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).putArray("fields").addObject()
                        .put("field", "title")
                        .put("status", "受阻")
                        .put("blocked_by_problem", "p1")));
        cases.add(mutatedCase("38-missing-temp-provided-by-over-255", baseValidMultiInstJson,
                root -> findField(root, 2, "opt_note").put("provided_by", "人".repeat(256))));
        cases.add(mutatedCase("39-list-field-status-aggregation-mismatch", baseValidMultiInstJson,
                root -> findField(root, 2, "tags").put("status", "已确认")));
        cases.add(mutatedCase("40-pending-field-with-result", baseValidMultiInstJson,
                root -> findField(root, 2, "title").put("status", "待处理")));
        cases.add(mutatedCase("41-required-field-confirmed-without-result", baseValidMultiInstJson,
                root -> ((ObjectNode) root.path("instances").get(6)).putArray("fields").addObject()
                        .put("field", "title")
                        .put("status", "已确认")));
        cases.add(mutatedCase("42-item-position-r3-mismatch", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "children").path("items").get(0))
                        .put("item_position", "inst/s1[r03]/children[r99]")));
        cases.add(mutatedCase("43-ref-position-r3-mismatch", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "pick_tag").get("result"))
                        .put("ref_position", "inst/s1[r03]/tags[r05]")));
        cases.add(mutatedCase("44-child-instance-id-wrong-parent", baseValidMultiInstJson,
                root -> {
                    ObjectNode f = ((ObjectNode) root.path("instances").get(6)).putArray("fields").addObject();
                    f.put("field", "single_child").put("status", "已确认");
                    ObjectNode res = f.putObject("result");
                    res.put("value_kind", "下层实例").put("child_instance_id", "r07");
                    res.putObject("source").put("kind", "原文").putArray("materials").add("src/d1/1~4");
                    res.put("status", "已确认");
                }));
        cases.add(mutatedCase("45-child-instance-id-duplicate-binding", baseValidMultiInstJson,
                root -> {
                    ArrayNode items = (ArrayNode) findField(root, 2, "children").get("items");
                    ObjectNode dup = items.get(0).deepCopy();
                    dup.put("item_seq", 2);
                    items.add(dup);
                }));
        cases.add(mutatedCase("46-active-instance-cross-voided-root-ref", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 4, "picked_from_pool").get("result"))
                        .put("ref_target_id", "r02")));
        cases.add(mutatedCase("47-value-type-def-base-literal-invalid", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 3, "max_value").get("result"))
                        .put("value", "非数值")));
        cases.add(mutatedCase("48-dynamic-path-value-literal-invalid", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "dyn_score").get("result"))
                        .put("value", "非数值")));
        cases.add(mutatedCase("49-literal-value-over-4000", baseValidMultiInstJson,
                root -> ((ObjectNode) findField(root, 2, "title").get("result"))
                        .put("value", "字".repeat(4001))));
        cases.add(mutatedCase("50-base-design-name-over-128-db-exception", baseValidMultiInstJson,
                root -> root.putArray("designs").addObject().put("name", "设".repeat(129))));

        assertThat(cases).hasSize(50);

        String expectedEmptyText = CanonicalJsonPrinter.printJsonNode(InstStateExporter.emptyState());
        for (InvalidStateCase tc : cases) {
            JsonNode stateNode = MAPPER.readTree(tc.stateJson());
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> InstStateSeeder.seed(
                        sandbox.dataSource(),
                        stateNode,
                        true,
                        InstCapabilities.GET
                ))
                        .as("反例 [" + tc.label() + "] InstStateSeeder.seed 必须抛出 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);

                ObjectNode afterRollback = InstStateExporter.read(sandbox.dataSource());
                assertThat(CanonicalJsonPrinter.printJsonNode(afterRollback))
                        .as("反例 [" + tc.label() + "] 回滚后数据库必须与 emptyState() 逐字节一致零残留")
                        .isEqualTo(expectedEmptyText);
            }

            ObjectNode fullInput = MAPPER.createObjectNode();
            fullInput.set("state", stateNode);
            fullInput.put("instance_id", "r03");
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(InstCapabilities.GET, fullInput))
                    .as("反例 [" + tc.label() + "] 经 DefaultCapabilities 调用必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    @Test
    void postStateExpectationCatchesStateDriftG3R2ViolationsAndKeyOrderMutationsAcrossAllSevenCapabilities()
            throws Exception {
        // 用真实沙盒生成各能力的真实合规 (before, input, response, after) 基线，再逐项做单点篡改
        ObjectNode beforeEmptyRoot;
        ObjectNode createRootIn = (ObjectNode) MAPPER.readTree("""
                {"execution_id": "r01", "materials": ["src/d1"]}
                """);
        JsonNode createRootOk;
        ObjectNode afterCreateRoot;

        ObjectNode createChildIn = (ObjectNode) MAPPER.readTree("""
                {"parent_instance_id": "r01", "field": "single_sub", "type": "def/conc/child@1", "materials": ["src/d1/1~3"]}
                """);
        JsonNode createChildOk;
        ObjectNode afterCreateChild;

        ObjectNode appendMatIn = (ObjectNode) MAPPER.readTree("""
                {"instance_id": "r01", "position": "src/d1/1~2", "source": "回查并入"}
                """);
        JsonNode appendMatOk;
        ObjectNode afterAppendMat;

        ObjectNode putFieldListIn = (ObjectNode) MAPPER.readTree("""
                {
                  "instance_id": "r01",
                  "field": "list_a",
                  "status": "已确认",
                  "items": [
                    {
                      "value_kind": "字面量",
                      "value": "项甲",
                      "source": {
                        "kind": "推断",
                        "basis_positions": ["inst/s1[r01]"],
                        "materials": ["src/d1/1~2"]
                      },
                      "status": "已确认"
                    },
                    {
                      "value_kind": "字面量",
                      "value": "项乙",
                      "source": { "kind": "原文", "materials": ["src/d1/3~4"] },
                      "status": "已确认"
                    }
                  ]
                }
                """);
        JsonNode putFieldListOk;
        ObjectNode afterPutFieldList;

        ObjectNode completeChildIn = (ObjectNode) MAPPER.readTree("{\"instance_id\": \"r02\"}");
        JsonNode completeChildOk;
        ObjectNode afterCompleteChild;

        ObjectNode getIn = (ObjectNode) MAPPER.readTree("{\"instance_id\": \"r01\"}");
        JsonNode getOk;

        ObjectNode beforeVoidRoot;
        ObjectNode voidRootIn = (ObjectNode) MAPPER.readTree("{\"instance_id\": \"r01\", \"reason\": \"顶层重做\"}");
        JsonNode voidRootOk;
        ObjectNode afterVoidRoot;

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            beforeEmptyRoot = InstStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s, %s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/wide@1", "status": "执行中" }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "甲乙丙丁戊己庚辛" }
                              ]
                            }
                            """.formatted(CONC_CHILD_V1, CONC_WIDE_V1)),
                    true,
                    InstCapabilities.CREATE_ROOT
            );

            InstRuntimeService svc = new InstRuntimeService(ds);

            InstanceSnapshot rootSnap = svc.createRoot("r01", List.of("src/d1"));
            createRootOk = MAPPER.createObjectNode().set("ok",
                    MAPPER.createObjectNode().set("instance", InstStateExporter.toInstanceJson(rootSnap)));
            afterCreateRoot = InstStateExporter.read(ds);

            InstanceSnapshot childSnap = svc.createChild("r01", "single_sub", null, "def/conc/child@1", List.of("src/d1/1~3"));
            assertThat(childSnap.instanceId()).isEqualTo("r02");
            createChildOk = MAPPER.createObjectNode().set("ok",
                    MAPPER.createObjectNode().set("instance", InstStateExporter.toInstanceJson(childSnap)));
            afterCreateChild = InstStateExporter.read(ds);

            InstanceSnapshot appendedSnap = svc.appendMaterial("r01", "src/d1/1~2", "回查并入");
            appendMatOk = MAPPER.createObjectNode().set("ok",
                    MAPPER.createObjectNode().set("instance", InstStateExporter.toInstanceJson(appendedSnap)));
            afterAppendMat = InstStateExporter.read(ds);

            InstanceSnapshot putListSnap = svc.putField(new PutFieldInput(
                    "r01",
                    "list_a",
                    FieldStatus.CONFIRMED,
                    null,
                    null,
                    false,
                    null,
                    true,
                    List.of(
                            new ExtractionInput(
                                    ValueKind.LITERAL,
                                    "项甲",
                                    null,
                                    null,
                                    new SourceInput(ValueSourceKind.INFERENCE, List.of("inst/s1[r01]"), List.of("src/d1/1~2")),
                                    FieldStatus.CONFIRMED,
                                    null,
                                    null
                            ),
                            new ExtractionInput(
                                    ValueKind.LITERAL,
                                    "项乙",
                                    null,
                                    null,
                                    new SourceInput(ValueSourceKind.ORIGINAL, null, List.of("src/d1/3~4")),
                                    FieldStatus.CONFIRMED,
                                    null,
                                    null
                            )
                    )
            ));
            putFieldListOk = MAPPER.createObjectNode().set("ok",
                    MAPPER.createObjectNode().set("instance", InstStateExporter.toInstanceJson(putListSnap)));
            afterPutFieldList = InstStateExporter.read(ds);

            InstanceSnapshot completedChild = svc.complete("r02");
            completeChildOk = MAPPER.createObjectNode().set("ok",
                    MAPPER.createObjectNode().set("instance", InstStateExporter.toInstanceJson(completedChild)));
            afterCompleteChild = InstStateExporter.read(ds);

            InstanceSnapshot getSnap = svc.get("r01");
            getOk = MAPPER.createObjectNode().set("ok",
                    MAPPER.createObjectNode().set("instance", InstStateExporter.toInstanceJson(getSnap)));

            // 先局部作废子实例 r02（原因“子项局部作废”），再作废整棵根 r01（原因“顶层重做”），用于核验 R2 保留原已作废后代元数据
            svc.voidSubtree("r02", "子项局部作废", null);
            beforeVoidRoot = InstStateExporter.read(ds);

            VoidSubtreeResult voidRes = svc.voidSubtree("r01", "顶层重做", null);
            voidRootOk = MAPPER.createObjectNode().set("ok", InstStateExporter.toVoidSubtreeJson(voidRes));
            afterVoidRoot = InstStateExporter.read(ds);
        }

        // 基线全部通过
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_ROOT, createRootIn, createRootOk, beforeEmptyRoot, afterCreateRoot)).isEmpty();
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_CHILD, createChildIn, createChildOk, afterCreateRoot, afterCreateChild)).isEmpty();
        assertThat(InstStateExpectation.verify(InstCapabilities.APPEND_MATERIAL, appendMatIn, appendMatOk, afterCreateChild, afterAppendMat)).isEmpty();
        assertThat(InstStateExpectation.verify(InstCapabilities.PUT_FIELD, putFieldListIn, putFieldListOk, afterAppendMat, afterPutFieldList)).isEmpty();
        assertThat(InstStateExpectation.verify(InstCapabilities.COMPLETE, completeChildIn, completeChildOk, afterPutFieldList, afterCompleteChild)).isEmpty();
        assertThat(InstStateExpectation.verify(InstCapabilities.GET, getIn, getOk, afterCompleteChild, afterCompleteChild.deepCopy())).isEmpty();
        assertThat(InstStateExpectation.verify(InstCapabilities.VOID_SUBTREE, voidRootIn, voidRootOk, beforeVoidRoot, afterVoidRoot)).isEmpty();

        // 1. 篡改 library / executions / material_docs
        ObjectNode libTampered = afterCreateRoot.deepCopy();
        ((ArrayNode) libTampered.path("library").path("designs"))
                .add(MAPPER.readTree("{\"name\":\"偷改设计\",\"status\":\"进行中\"}"));
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_ROOT, createRootIn, createRootOk, beforeEmptyRoot, libTampered)).isPresent();

        ObjectNode execTampered = afterCreateRoot.deepCopy();
        ((ObjectNode) execTampered.path("executions").get(0)).put("status", "已结束");
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_ROOT, createRootIn, createRootOk, beforeEmptyRoot, execTampered)).isPresent();

        ObjectNode docTampered = afterCreateRoot.deepCopy();
        ((ObjectNode) docTampered.path("material_docs").get(0)).put("content", "被篡改原文");
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_ROOT, createRootIn, createRootOk, beforeEmptyRoot, docTampered)).isPresent();

        // 2. inst.get 只读或任意报错响应后状态漂移
        assertThat(InstStateExpectation.verify(InstCapabilities.GET, getIn, getOk, afterCompleteChild, afterVoidRoot)).isPresent();
        ObjectNode errResp = (ObjectNode) MAPPER.readTree("{\"error\":\"INSTANCE_IMMUTABLE\"}");
        assertThat(InstStateExpectation.verify(InstCapabilities.PUT_FIELD, putFieldListIn, errResp, afterCompleteChild, afterVoidRoot)).isPresent();

        // 3. create_root 篡改 allocated_ids 或漏记新实例
        ObjectNode createRootDupAlloc = afterCreateRoot.deepCopy();
        ((ArrayNode) createRootDupAlloc.get("allocated_ids")).add("r01");
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_ROOT, createRootIn, createRootOk, beforeEmptyRoot, createRootDupAlloc)).isPresent();

        ObjectNode createRootMissingInst = afterCreateRoot.deepCopy();
        ((ArrayNode) createRootMissingInst.get("instances")).removeAll();
        assertThat(InstStateExpectation.verify(InstCapabilities.CREATE_ROOT, createRootIn, createRootOk, beforeEmptyRoot, createRootMissingInst)).isPresent();

        // 4. create_child 复用已分配标识违反 G3，或漏记 allocated_ids
        ObjectNode reusedChildOk = createChildOk.deepCopy();
        ((ObjectNode) reusedChildOk.path("ok").path("instance")).put("instance_id", "r01");
        Optional<Mismatch> mChildG3 = InstStateExpectation.verify(
                InstCapabilities.CREATE_CHILD, createChildIn, reusedChildOk, afterCreateRoot, afterCreateChild);
        assertThat(mChildG3).isPresent();
        assertThat(mChildG3.get().summary()).contains("G3");

        ObjectNode childMissingAlloc = afterCreateChild.deepCopy();
        ((ArrayNode) childMissingAlloc.get("allocated_ids")).remove(1);
        assertThat(InstStateExpectation.verify(
                InstCapabilities.CREATE_CHILD, createChildIn, createChildOk, afterCreateRoot, childMissingAlloc)).isPresent();

        // 5. append_material 篡改原有素材前缀
        ObjectNode appendPrefixTampered = appendMatOk.deepCopy();
        ((ObjectNode) appendPrefixTampered.path("ok").path("instance").path("materials").get(0)).put("source", "用户补充");
        ObjectNode afterAppendPrefixTampered = afterAppendMat.deepCopy();
        ((ObjectNode) afterAppendPrefixTampered.path("instances").get(0).path("materials").get(0)).put("source", "用户补充");
        assertThat(InstStateExpectation.verify(
                InstCapabilities.APPEND_MATERIAL, appendMatIn, appendPrefixTampered, afterCreateChild, afterAppendPrefixTampered)).isPresent();

        // 6. put_field 篡改兄弟字段，或列表项复用已有 allocated_ids 违反 G3
        ObjectNode putSiblingTampered = putFieldListOk.deepCopy();
        ((ObjectNode) putSiblingTampered.path("ok").path("instance").path("fields").get(0)).put("status", "待引导");
        ObjectNode afterPutSiblingTampered = afterPutFieldList.deepCopy();
        ((ObjectNode) afterPutSiblingTampered.path("instances").get(0).path("fields").get(0)).put("status", "待引导");
        assertThat(InstStateExpectation.verify(
                InstCapabilities.PUT_FIELD, putFieldListIn, putSiblingTampered, afterAppendMat, afterPutSiblingTampered)).isPresent();

        ObjectNode putReusedLeafOk = putFieldListOk.deepCopy();
        ((ObjectNode) putReusedLeafOk.path("ok").path("instance").path("fields").get(8).path("items").get(0))
                .put("item_id", "r01");
        Optional<Mismatch> mPutG3 = InstStateExpectation.verify(
                InstCapabilities.PUT_FIELD, putFieldListIn, putReusedLeafOk, afterAppendMat, afterPutFieldList);
        assertThat(mPutG3).isPresent();
        assertThat(mPutG3.get().summary()).contains("G3");

        // 7. complete 偷偷修改了非 status 属性
        ObjectNode completeTamperedOk = completeChildOk.deepCopy();
        ((ArrayNode) completeTamperedOk.path("ok").path("instance").path("materials")).removeAll();
        ObjectNode afterCompleteTampered = afterCompleteChild.deepCopy();
        ((ArrayNode) afterCompleteTampered.path("instances").get(1).path("materials")).removeAll();
        assertThat(InstStateExpectation.verify(
                InstCapabilities.COMPLETE, completeChildIn, completeTamperedOk, afterPutFieldList, afterCompleteTampered)).isPresent();

        // 8. void_subtree 遗漏 LIST_ITEM_LEAF 标识，或覆写此前已作废后代 r02 的原 void_reason 违反 R2
        ObjectNode voidMissingLeafOk = voidRootOk.deepCopy();
        ArrayNode onlyRootArr = MAPPER.createArrayNode().add("r01");
        ((ObjectNode) voidMissingLeafOk.path("ok")).set("voided_ids", onlyRootArr);
        assertThat(InstStateExpectation.verify(
                InstCapabilities.VOID_SUBTREE, voidRootIn, voidMissingLeafOk, beforeVoidRoot, afterVoidRoot)).isPresent();

        ObjectNode afterVoidR2Violated = afterVoidRoot.deepCopy();
        ((ObjectNode) afterVoidR2Violated.path("instances").get(1)).put("void_reason", "顶层重做");
        assertThat(InstStateExpectation.verify(
                InstCapabilities.VOID_SUBTREE, voidRootIn, voidRootOk, beforeVoidRoot, afterVoidR2Violated)).isPresent();

        // 9. 值完全相等但打乱 InstanceSnapshot / ListExtractionResult / source / void_subtree 响应键序
        ObjectNode scrambledVoidTopOk = MAPPER.createObjectNode();
        ObjectNode scrambledVoidInner = MAPPER.createObjectNode();
        scrambledVoidInner.set("root_voided", voidRootOk.path("ok").path("root_voided").deepCopy());
        scrambledVoidInner.set("voided_ids", voidRootOk.path("ok").path("voided_ids").deepCopy());
        scrambledVoidTopOk.set("ok", scrambledVoidInner);
        assertThat(InstStateExpectation.verify(
                InstCapabilities.VOID_SUBTREE, voidRootIn, scrambledVoidTopOk, beforeVoidRoot, afterVoidRoot)).isPresent();

        ObjectNode scrambledGetOk = MAPPER.createObjectNode();
        ObjectNode origGetInst = (ObjectNode) getOk.path("ok").path("instance");
        ObjectNode reorderedInst = MAPPER.createObjectNode();
        reorderedInst.put("execution_id", origGetInst.get("execution_id").textValue());
        reorderedInst.put("instance_id", origGetInst.get("instance_id").textValue());
        origGetInst.properties().forEach(e -> {
            if (!"execution_id".equals(e.getKey()) && !"instance_id".equals(e.getKey())) {
                reorderedInst.set(e.getKey(), e.getValue().deepCopy());
            }
        });
        scrambledGetOk.putObject("ok").set("instance", reorderedInst);
        assertThat(InstStateExpectation.verify(
                InstCapabilities.GET, getIn, scrambledGetOk, afterCompleteChild, afterCompleteChild.deepCopy())).isPresent();

        ObjectNode scrambledSourcePutOk = putFieldListOk.deepCopy();
        ObjectNode item0 = (ObjectNode) scrambledSourcePutOk.path("ok").path("instance").path("fields").get(8).path("items").get(0);
        ObjectNode origSrc = (ObjectNode) item0.get("source");
        ObjectNode badOrderSrc = MAPPER.createObjectNode();
        badOrderSrc.set("materials", origSrc.get("materials").deepCopy());
        badOrderSrc.put("kind", origSrc.get("kind").textValue());
        badOrderSrc.set("basis_positions", origSrc.get("basis_positions").deepCopy());
        item0.set("source", badOrderSrc);
        assertThat(InstStateExpectation.verify(
                InstCapabilities.PUT_FIELD, putFieldListIn, scrambledSourcePutOk, afterAppendMat, afterPutFieldList)).isPresent();
    }

    @Test
    void concurrentScenariosABCAndIdentOverflowTranslationPassOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = verifyThreeConcurrentScenarios(sandbox.dataSource(), "H2");
            assertThat(summary).contains("三场景并发写与标识列宽回滚核对全部通过");
        }
    }

    @Test
    void langKernelCompilesCleanlyWithSystemJavaCompilerAndJacksonJarsOnly(@TempDir Path tempDir) throws Exception {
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
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/inst/InstRuntimeService.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/cases/InstCapabilities.class"))).isTrue();
    }

    // =========================================================================
    // 双端共享（H2 & MySQL InnoDB）三场景并发写与标识列宽回滚验证
    // =========================================================================

    static String verifyThreeConcurrentScenarios(DataSource dataSource, String engineLabel) throws Exception {
        Throwable primary = null;
        try {
            verifyScenarioAColdStartCrossExecAllocAndOverflowTranslation(dataSource, engineLabel);
            verifyScenarioBSameSlotContentionZeroExtraIdentConsumed(dataSource, engineLabel);
            verifyScenarioCSameInstanceAppendMaterialAndPutFieldZeroStaleTearing(dataSource, engineLabel);
            return engineLabel + " 三场景并发写与标识列宽回滚核对全部通过";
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

    private static void verifyScenarioAColdStartCrossExecAllocAndOverflowTranslation(
            DataSource dataSource,
            String engineLabel
    ) throws Exception {
        // A1. 空表冷启动多线程并发分配 run_ident（零唯一键冲突、零间隙锁死锁）
        resetWithBuiltins(dataSource);
        int coldThreads = 12;
        int perThreadIds = 2;
        LinkRuntimeService linkService = new LinkRuntimeService(dataSource);
        ExecutorService coldPool = Executors.newFixedThreadPool(coldThreads);
        try {
            CountDownLatch ready = new CountDownLatch(coldThreads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<List<String>>> futures = new ArrayList<>(coldThreads);
            for (int i = 0; i < coldThreads; i++) {
                futures.add(coldPool.submit(() -> {
                    ready.countDown();
                    if (!start.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("等待空表冷启动并发信号超时");
                    }
                    return linkService.allocateIds(perThreadIds);
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Set<String> coldAllocated = new TreeSet<>();
            for (Future<List<String>> f : futures) {
                List<String> ids = f.get(30, TimeUnit.SECONDS);
                assertThat(ids).hasSize(perThreadIds);
                for (String id : ids) {
                    assertThat(coldAllocated.add(id))
                            .as(engineLabel + " 空表冷启动并发分配不得重号: " + id)
                            .isTrue();
                }
            }
            int expectedColdTotal = coldThreads * perThreadIds;
            Set<String> expectedColdSet = new TreeSet<>();
            for (int seq = 1; seq <= expectedColdTotal; seq++) {
                expectedColdSet.add(seq < 10 ? "r0" + seq : "r" + seq);
            }
            assertThat(coldAllocated).isEqualTo(expectedColdSet);
        } finally {
            shutdownAndAwait(coldPool);
        }

        // A2. 跨双执行 r01 / r02 并发 createChild 与 putField 批量分配 LIST_ITEM_LEAF
        resetWithBuiltins(dataSource);
        InstStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01", "r02"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/wide@1", "status": "执行中" },
                            { "execution_id": "r02", "stage": "s2", "entry_type": "def/conc/wide@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "执行一并发测试原文共十二字" },
                            { "execution_id": "r02", "doc": "src/d1", "source": "原始数据", "content": "执行二并发测试原文共十二字" }
                          ]
                        }
                        """.formatted(CONC_CHILD_V1, CONC_WIDE_V1)),
                true,
                InstCapabilities.CREATE_ROOT
        );

        InstRuntimeService service = new InstRuntimeService(dataSource);
        service.createRoot("r01", List.of("src/d1"));
        service.createRoot("r02", List.of("src/d1"));

        // r01: 4 个 createChild(sub_list, 1..4) + 2 个 putField(list_a/list_b 各 3 项 LIST_ITEM_LEAF)
        // r02: 4 个 createChild(sub_list, 1..4) + 2 个 putField(list_a/list_b 各 3 项 LIST_ITEM_LEAF)
        int taskCount = 12;
        ExecutorService crossPool = Executors.newFixedThreadPool(taskCount);
        try {
            CountDownLatch ready = new CountDownLatch(taskCount);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>(taskCount);
            for (String execRootId : List.of("r01", "r02")) {
                for (int seq = 1; seq <= 4; seq++) {
                    final int itemSeq = seq;
                    futures.add(crossPool.submit(() -> {
                        ready.countDown();
                        if (!start.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("等待跨执行并发起跑超时");
                        }
                        service.createChild(execRootId, "sub_list", itemSeq, "def/conc/child@1", List.of("src/d1/1~4"));
                        return null;
                    }));
                }
                for (String listField : List.of("list_a", "list_b")) {
                    futures.add(crossPool.submit(() -> {
                        ready.countDown();
                        if (!start.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("等待跨执行并发起跑超时");
                        }
                        List<ExtractionInput> items = List.of(
                                literalItem("项一", "src/d1/1~2"),
                                literalItem("项二", "src/d1/3~4"),
                                literalItem("项三", "src/d1/5~6")
                        );
                        service.putField(new PutFieldInput(
                                execRootId,
                                listField,
                                FieldStatus.CONFIRMED,
                                null,
                                null,
                                false,
                                null,
                                true,
                                items
                        ));
                        return null;
                    }));
                }
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }

            // 初始 2 个 (r01, r02) + 8 个子实例 + 12 个 LIST_ITEM_LEAF = 22 个连续唯一全局标识 r01..r22
            ObjectNode exported = InstStateExporter.read(dataSource);
            List<String> expected22 = new ArrayList<>(22);
            for (int seq = 1; seq <= 22; seq++) {
                expected22.add(seq < 10 ? "r0" + seq : "r" + seq);
            }
            List<String> actualAlloc = new ArrayList<>();
            exported.path("allocated_ids").forEach(n -> actualAlloc.add(n.asText()));
            assertThat(actualAlloc).containsExactlyElementsOf(expected22);
            assertThat(exported.path("instances")).hasSize(10); // 2 roots + 8 composite children
        } finally {
            shutdownAndAwait(crossPool);
        }

        // A3. 候选 ident 超出 run_ident 列宽时 LinkException(STORAGE_CONFLICT) -> InstException(STORAGE_CONFLICT)
        //     及 InstCapabilities 返回 {"error": "STORAGE_CONFLICT"} 整事务回滚核对（覆盖 createRoot 重建、createChild、putField 三处调用点）
        AtomicBoolean simulateIdentOverflow = new AtomicBoolean(false);
        DataSource proxiedDs = wrapDataSourceSimulatingIdentTooLong(dataSource, simulateIdentOverflow);

        resetWithBuiltins(dataSource);
        InstStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01", "r02"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/wide@1", "status": "执行中" },
                            { "execution_id": "r02", "stage": "s2", "entry_type": "def/conc/wide@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "列宽转换核对原文" },
                            { "execution_id": "r02", "doc": "src/d1", "source": "原始数据", "content": "列宽转换核对二" }
                          ],
                          "instances": [
                            {
                              "instance_id": "r01",
                              "execution_id": "r01",
                              "type": "def/conc/wide@1",
                              "voided": true,
                              "void_reason": "旧根已作废触发新标识分配"
                            },
                            {
                              "instance_id": "r02",
                              "execution_id": "r02",
                              "type": "def/conc/wide@1"
                            }
                          ]
                        }
                        """.formatted(CONC_CHILD_V1, CONC_WIDE_V1)),
                true,
                InstCapabilities.CREATE_ROOT
        );

        ObjectNode snapshotBeforeOverflow = InstStateExporter.read(dataSource);
        simulateIdentOverflow.set(true);
        InstRuntimeService overflowSvc = new InstRuntimeService(proxiedDs);

        assertThatThrownBy(() -> overflowSvc.createRoot("r01", List.of("src/d1")))
                .isInstanceOf(InstException.class)
                .extracting(e -> ((InstException) e).code())
                .isEqualTo(InstErrorCode.STORAGE_CONFLICT);
        assertThatThrownBy(() -> overflowSvc.createChild("r02", "single_sub", null, "def/conc/child@1", List.of("src/d1")))
                .isInstanceOf(InstException.class)
                .extracting(e -> ((InstException) e).code())
                .isEqualTo(InstErrorCode.STORAGE_CONFLICT);
        assertThatThrownBy(() -> overflowSvc.putField(new PutFieldInput(
                "r02",
                "list_a",
                FieldStatus.CONFIRMED,
                null,
                null,
                false,
                null,
                true,
                List.of(literalItem("列表项", "src/d1"))
        )))
                .isInstanceOf(InstException.class)
                .extracting(e -> ((InstException) e).code())
                .isEqualTo(InstErrorCode.STORAGE_CONFLICT);

        assertThat(CanonicalJsonPrinter.printJsonNode(InstStateExporter.read(dataSource)))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(snapshotBeforeOverflow));

        // 经 InstCapabilities 调用同样返回 {"error": "STORAGE_CONFLICT"} 无未捕获异常逃逸且后状态守恒
        CapabilityRegistry.Builder capBuilder = CapabilityRegistry.builder();
        InstCapabilities.registerAll(capBuilder, seedBuiltins -> {
            simulateIdentOverflow.set(false);
            resetWithBuiltins(dataSource);
            DataSource wrapped = wrapDataSourceSimulatingIdentTooLongAfterSeed(dataSource, 2);
            return new SandboxSession() {
                @Override
                public DataSource dataSource() {
                    return wrapped;
                }

                @Override
                public void close() {
                }
            };
        });
        CapabilityRegistry overflowRegistry = capBuilder.build();
        JsonNode capRes = overflowRegistry.newCallContext().call(
                InstCapabilities.CREATE_CHILD,
                MAPPER.readTree("""
                        {
                          "state": {
                            "finalized": [%s, %s],
                            "allocated_ids": ["r01"],
                            "executions": [
                              { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/wide@1", "status": "执行中" }
                            ],
                            "material_docs": [
                              { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "能力层转换测试" }
                            ],
                            "instances": [
                              { "instance_id": "r01", "execution_id": "r01", "type": "def/conc/wide@1" }
                            ]
                          },
                          "parent_instance_id": "r01",
                          "field": "single_sub",
                          "type": "def/conc/child@1"
                        }
                        """.formatted(CONC_CHILD_V1, CONC_WIDE_V1))
        );
        assertThat(capRes).isEqualTo(MAPPER.readTree("{\"error\": \"STORAGE_CONFLICT\"}"));
    }

    private static void verifyScenarioBSameSlotContentionZeroExtraIdentConsumed(
            DataSource dataSource,
            String engineLabel
    ) throws Exception {
        resetWithBuiltins(dataSource);
        InstStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/wide@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "同槽位竞争核对原文" }
                          ]
                        }
                        """.formatted(CONC_CHILD_V1, CONC_WIDE_V1)),
                true,
                InstCapabilities.CREATE_ROOT
        );
        InstRuntimeService service = new InstRuntimeService(dataSource);
        service.createRoot("r01", List.of("src/d1"));
        assertThat(countRows(dataSource, "run_ident")).isEqualTo(1);

        // B1. 同一非列表复合字段 single_sub 8 线程竞争：恰好 1 成功、7 STORAGE_CONFLICT、run_ident 仅增 1 行（r02）
        runSlotContentionWave(service, "r01", "single_sub", null, 8, engineLabel);
        assertThat(countRows(dataSource, "run_ident"))
                .as(engineLabel + ": 非列表复合槽位竞争失败线程不得消耗任何额外 run_ident")
                .isEqualTo(2);

        // B2. 同一复合列表 sub_list item_seq=1 槽位 8 线程竞争：恰好 1 成功、7 STORAGE_CONFLICT、run_ident 仅再增 1 行（r03）
        runSlotContentionWave(service, "r01", "sub_list", 1, 8, engineLabel);
        assertThat(countRows(dataSource, "run_ident"))
                .as(engineLabel + ": 列表 item_seq 槽位竞争失败线程不得消耗任何额外 run_ident")
                .isEqualTo(3);
    }

    private static void runSlotContentionWave(
            InstRuntimeService service,
            String parentId,
            String field,
            Integer itemSeq,
            int threads,
            String engineLabel
    ) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger successCount = new AtomicInteger();
            AtomicInteger conflictCount = new AtomicInteger();
            List<Future<Void>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("等待同槽位并发竞争信号超时");
                    }
                    try {
                        InstanceSnapshot child = service.createChild(
                                parentId,
                                field,
                                itemSeq,
                                "def/conc/child@1",
                                List.of("src/d1/1~3")
                        );
                        assertThat(child.parentInstanceId()).isEqualTo(parentId);
                        assertThat(child.parentField()).isEqualTo(field);
                        assertThat(child.itemSeq()).isEqualTo(itemSeq);
                        successCount.incrementAndGet();
                    } catch (InstException ex) {
                        if (ex.code() == InstErrorCode.STORAGE_CONFLICT) {
                            conflictCount.incrementAndGet();
                        } else {
                            throw ex;
                        }
                    }
                    return null;
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            assertThat(successCount.get())
                    .as(engineLabel + ": 同一槽位 (" + field + ", itemSeq=" + itemSeq + ") 必须恰好 1 个线程创建成功")
                    .isEqualTo(1);
            assertThat(conflictCount.get())
                    .as(engineLabel + ": 其余竞争线程必须全部报 STORAGE_CONFLICT")
                    .isEqualTo(threads - 1);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    private static void verifyScenarioCSameInstanceAppendMaterialAndPutFieldZeroStaleTearing(
            DataSource dataSource,
            String engineLabel
    ) throws Exception {
        resetWithBuiltins(dataSource);
        InstStateSeeder.seed(
                dataSource,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/conc/wide@1", "status": "执行中" }
                          ],
                          "material_docs": [
                            { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "一二三四五六七八九十甲乙丙丁戊己庚辛壬癸" }
                          ]
                        }
                        """.formatted(CONC_CHILD_V1, CONC_WIDE_V1)),
                true,
                InstCapabilities.CREATE_ROOT
        );
        InstRuntimeService service = new InstRuntimeService(dataSource);
        service.createRoot("r01", List.of("src/d1"));

        int matThreads = 8;
        int fieldThreads = 8;
        int totalThreads = matThreads + fieldThreads;
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        try {
            CountDownLatch ready = new CountDownLatch(totalThreads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<InstanceSnapshot>> matFutures = new ArrayList<>(matThreads);
            List<Future<InstanceSnapshot>> fieldFutures = new ArrayList<>(fieldThreads);

            for (int i = 0; i < matThreads; i++) {
                final int idx = i + 1;
                final String pos = "src/d1/" + idx + "~" + (idx + 1);
                final String srcLabel = (idx % 2 == 0) ? "用户补充" : "回查并入";
                matFutures.add(pool.submit(timedTask(ready, start, () -> service.appendMaterial("r01", pos, srcLabel))));
            }
            for (int j = 0; j < fieldThreads; j++) {
                final int fNo = j + 1;
                final String fieldName = "f" + fNo;
                final String val = "并发值" + fNo;
                final String pos = "src/d1/" + fNo + "~" + (fNo + 2);
                fieldFutures.add(pool.submit(timedTask(ready, start, () -> service.putField(new PutFieldInput(
                        "r01",
                        fieldName,
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        literalItem(val, pos),
                        false,
                        null
                )))));
            }

            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Set<Integer> observedProgressSteps = new TreeSet<>();
            for (int i = 0; i < matThreads; i++) {
                int idx = i + 1;
                String expectedPos = "src/d1/" + idx + "~" + (idx + 1);
                InstanceSnapshot snap = matFutures.get(i).get(30, TimeUnit.SECONDS);
                assertThat(snap.materials())
                        .extracting(InstanceMaterialEntry::position)
                        .contains(expectedPos);
                observedProgressSteps.add(computeCommittedProgressCount(snap));
            }
            for (int j = 0; j < fieldThreads; j++) {
                int fNo = j + 1;
                String fieldName = "f" + fNo;
                String expectedVal = "并发值" + fNo;
                InstanceSnapshot snap = fieldFutures.get(j).get(30, TimeUnit.SECONDS);
                FieldStateSnapshot fSnap = snap.fields().stream()
                        .filter(f -> f.field().equals(fieldName))
                        .findFirst()
                        .orElseThrow();
                assertThat(fSnap.status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(fSnap.result()).isNotNull();
                assertThat(fSnap.result().literalValue()).isEqualTo(expectedVal);
                observedProgressSteps.add(computeCommittedProgressCount(snap));
            }

            // 16 笔写事务均在开启事务首条语句获取 run_execution FOR UPDATE，无陈旧 MVCC ReadView 撕裂时，
            // 16 个返回快照观察到的已提交变更总数必须与 {1..16} 构成严格双射
            Set<Integer> expectedSteps = new TreeSet<>();
            for (int step = 1; step <= totalThreads; step++) {
                expectedSteps.add(step);
            }
            assertThat(observedProgressSteps)
                    .as(engineLabel + ": 16 个并发写事务返回的 InstanceSnapshot 必须严格单调可见前序已提交变更、零陈旧快照撕裂")
                    .isEqualTo(expectedSteps);

            InstanceSnapshot finalSnap = service.get("r01");
            assertThat(finalSnap.materials()).hasSize(1 + matThreads);
            for (int j = 1; j <= fieldThreads; j++) {
                String fn = "f" + j;
                FieldStateSnapshot fs = finalSnap.fields().stream()
                        .filter(f -> f.field().equals(fn))
                        .findFirst()
                        .orElseThrow();
                assertThat(fs.status()).isEqualTo(FieldStatus.CONFIRMED);
                assertThat(fs.result().literalValue()).isEqualTo("并发值" + j);
            }

            // 数据库物理表核对 run_instance_material.seq 严格连续为 1..9
            List<Integer> dbMatSeqs = new ArrayList<>();
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT seq FROM run_instance_material ORDER BY seq ASC");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    dbMatSeqs.add(rs.getInt(1));
                }
            }
            assertThat(dbMatSeqs).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    private static void shutdownAndAwait(ExecutorService pool) {
        pool.shutdownNow();
        try {
            pool.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static int computeCommittedProgressCount(InstanceSnapshot snap) {
        int addedMaterials = snap.materials().size() - 1;
        int confirmedFields = (int) snap.fields().stream()
                .filter(f -> f.status() == FieldStatus.CONFIRMED)
                .count();
        return addedMaterials + confirmedFields;
    }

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

    private static void resetWithBuiltins(DataSource dataSource) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);
        }
        new JdbcTypeCatalog(dataSource).storeBuiltinPackage(BuiltinTypes.packageDef());
    }

    private static int countRows(DataSource dataSource, String table) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static DataSource wrapDataSourceSimulatingIdentTooLong(DataSource delegate, AtomicBoolean active) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName()) && (args == null || args.length == 0)) {
                        Connection rawConn = delegate.getConnection();
                        return wrapConnectionForIdentTooLong(rawConn, active::get);
                    }
                    return invokeUnwrapping(delegate, method, args);
                }
        );
    }

    private static DataSource wrapDataSourceSimulatingIdentTooLongAfterSeed(DataSource delegate, int maxAllowedSeq) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName()) && (args == null || args.length == 0)) {
                        Connection rawConn = delegate.getConnection();
                        return wrapConnectionForIdentTooLongSeqThreshold(rawConn, maxAllowedSeq);
                    }
                    return invokeUnwrapping(delegate, method, args);
                }
        );
    }

    private static Connection wrapConnectionForIdentTooLong(Connection rawConn, java.util.function.BooleanSupplier shouldFail) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && args != null
                            && args.length >= 1
                            && args[0] instanceof String sql
                            && sql.startsWith("INSERT INTO run_ident")) {
                        PreparedStatement rawPs = (PreparedStatement) invokeUnwrapping(rawConn, method, args);
                        return wrapPreparedStatementFailingExecuteUpdate(rawPs, shouldFail);
                    }
                    return invokeUnwrapping(rawConn, method, args);
                }
        );
    }

    private static Connection wrapConnectionForIdentTooLongSeqThreshold(Connection rawConn, int maxAllowedSeq) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && args != null
                            && args.length >= 1
                            && args[0] instanceof String sql
                            && sql.startsWith("INSERT INTO run_ident")) {
                        PreparedStatement rawPs = (PreparedStatement) invokeUnwrapping(rawConn, method, args);
                        AtomicInteger boundSeq = new AtomicInteger(0);
                        return (PreparedStatement) Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[]{PreparedStatement.class},
                                (psProxy, psMethod, psArgs) -> {
                                    if ("setLong".equals(psMethod.getName())
                                            && psArgs != null
                                            && psArgs.length == 2
                                            && Integer.valueOf(1).equals(psArgs[0])) {
                                        boundSeq.set(((Number) psArgs[1]).intValue());
                                    }
                                    if ("executeUpdate".equals(psMethod.getName()) && boundSeq.get() >= maxAllowedSeq) {
                                        throw new SQLException(
                                                "Data truncation: Data too long for column 'ident' at row 1",
                                                "22001",
                                                1406
                                        );
                                    }
                                    return invokeUnwrapping(rawPs, psMethod, psArgs);
                                }
                        );
                    }
                    return invokeUnwrapping(rawConn, method, args);
                }
        );
    }

    private static PreparedStatement wrapPreparedStatementFailingExecuteUpdate(
            PreparedStatement rawPs,
            java.util.function.BooleanSupplier shouldFail
    ) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeUpdate".equals(method.getName()) && shouldFail.getAsBoolean()) {
                        throw new SQLException(
                                "Data truncation: Data too long for column 'ident' at row 1",
                                "22001",
                                1406
                        );
                    }
                    return invokeUnwrapping(rawPs, method, args);
                }
        );
    }

    private static Object invokeUnwrapping(Object target, java.lang.reflect.Method method, Object[] args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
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
