package me.mzj.baton.lang.run;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.PostStateVerifier.PostStateMismatch;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.RunCapabilities;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.InstErrorCode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.inst.PutFieldInput;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.link.LinkRuntimeService.StoredPlanSnapshotRow;
import me.mzj.baton.lang.link.PrepareExecutionResult;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.prob.ProbErrorCode;
import me.mzj.baton.lang.prob.ProbRuntimeService;
import me.mzj.baton.lang.run.BoundParam.ValData;
import me.mzj.baton.lang.run.DependencyPredicates.ParamBindingException;
import me.mzj.baton.lang.run.PlanSnapshotIndex.DependencyEdge;
import me.mzj.baton.lang.run.PlanSnapshotIndex.FieldPlanEntry;
import me.mzj.baton.lang.run.PlanSnapshotIndex.TypePlanEntry;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExporter;
import me.mzj.baton.lang.run.state.RunStateSeeder;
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
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.1 执行器骨架与字段依赖调度 H2 单元与反例防线测试矩阵（方案第六章第 1 节）：
 * <ol>
 *   <li>通过 {@link CaseRunner#createDefault()} 运行 {@code /lang/TC-RUN-EXEC.json} 全量 61 条用例并核对规范 JSON 键序逐字节一致；</li>
 *   <li>纯内核独立编译检查：仅挂载 Jackson 三核心 JAR（零 Spring / Web 类路径）用系统 {@link JavaCompiler}
 *       独立编译 {@code me.mzj.baton.lang.*}（含 {@code me.mzj.baton.lang.run} 与 {@code me.mzj.baton.lang.run.state}）；</li>
 *   <li>反例 1 · 整单回滚防线测试：{@code STEP_SCRIPT_NO_MATCH}、{@code STORAGE_CONFLICT}（4001 字符字面量与 2001 字符 {@code reason}）、
 *       脚本素材 {@code src/d99} 不存在与码点越界 {@code STEP_SCRIPT_INVALID}，严格断言 {@code after == before} 且零 {@code run_ident} 消耗；</li>
 *   <li>反例 2 · 前置状态单点不合规拒绝测试：阶段 5 跨表一致性违规（{@code "已创建"}/{@code "已就绪"} 执行预置实例）及各类损坏前置状态精确抛
 *       {@link CapabilityInputException}；</li>
 *   <li>反例 3 · {@link RunCapabilities#verifyPostState}（{@link RunStateExpectation}）对 {@code docs/tests/README.md}
 *       不变量 2、3、4、5、6、7、8、9（及不变量 1）的单点篡改逐项检出；</li>
 *   <li>反例 4 · 错误码白名单守卫测试：非白名单错误码与内部异常码一律抛 {@link IllegalStateException}，绝不默认透传放行；</li>
 *   <li>反例 5 · {@link DependencyPredicates} 正反例单元测试：按引用 vs 按值（字段与参数）、可选单值复合/引用置空短路、
 *       跨子实例多段路径完结检查、R6 内置 {@code def/core/value_type_def} 的 {@code {base}} 依赖；</li>
 *   <li>骨架完成判定未结问题/接替豁免（{@link ExecutionCompletionPolicy#SKELETON_FIXED}）与宿主实例素材为空
 *       （{@code STEP_SCRIPT_INVALID} 整单回滚）防线测试。</li>
 * </ol>
 */
class RunRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String ROLLBACK_LEAF_V1 = """
            {
              "identifier": "def/runtest/leaf",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "回滚子项",
              "sentence": "子标签：{label}，子备注：{memo}。",
              "fields": [
                { "identifier": "label", "name": "子标签", "quantity": "必填", "type": "def/core/text", "description": "子标签文本" },
                { "identifier": "memo", "name": "子备注", "quantity": "必填", "type": "def/core/text", "description": "子备注文本" }
              ]
            }
            """;

    private static final String ROLLBACK_ROOT_V1 = """
            {
              "identifier": "def/runtest/root",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "回滚根项",
              "sentence": "标题：{title}，子项：{child}，总结：{summary}。",
              "fields": [
                { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "根标题" },
                { "identifier": "child", "name": "子项", "quantity": "必填", "type": "def/runtest/leaf@1", "description": "单个子实例" },
                { "identifier": "summary", "name": "总结", "quantity": "必填", "type": "def/core/text", "description": "根总结" }
              ]
            }
            """;

    private static final String DEP_MEMBER_V1 = """
            {
              "identifier": "def/dep/member",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "成员",
              "sentence": "{m_name}（岗位：{role}）。",
              "fields": [
                { "identifier": "m_name", "name": "姓名", "quantity": "必填", "type": "def/core/text", "description": "成员姓名" },
                { "identifier": "role", "name": "岗位", "quantity": "必填", "type": "def/core/text", "description": "成员岗位" }
              ]
            }
            """;

    private static final String DEP_REF_CONSUMER_V1 = """
            {
              "identifier": "def/dep/ref_consumer",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "按引用消费子项",
              "params": [
                { "identifier": "pool", "name": "候选池", "quantity": "列表", "type": "def/dep/member@1" }
              ],
              "sentence": "[选定：{picked} | 未选定]。",
              "fields": [
                { "identifier": "picked", "name": "选定成员", "quantity": "可选", "ref_target": "$pool", "description": "按引用选择成员" }
              ]
            }
            """;

    private static final String DEP_VAL_CONSUMER_V1 = """
            {
              "identifier": "def/dep/val_consumer",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "按值消费子项",
              "params": [
                { "identifier": "pool", "name": "快照池", "quantity": "列表", "type": "def/dep/member@1" }
              ],
              "sentence": "说明：{note}。",
              "fields": [
                { "identifier": "note", "name": "说明", "quantity": "必填", "type": "def/core/text", "description": "按值消费说明" }
              ],
              "type_checks": [
                { "scope": "本身", "form": "表达式", "content": "{$pool} 不为空" }
              ]
            }
            """;

    private static final String DEP_RELAY_V1 = """
            {
              "identifier": "def/dep/relay",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "参数转交中继",
              "params": [
                { "identifier": "pool", "name": "中转池", "quantity": "列表", "type": "def/dep/member@1" }
              ],
              "sentence": "[直选：{direct_pick} | 无直选][，按引用转交：{forward_by_ref} | ，无引用转交][，按值转交：{forward_by_val} | ，无按值转交]。",
              "fields": [
                { "identifier": "direct_pick", "name": "直选", "quantity": "可选", "ref_target": "$pool", "description": "使 pool 成为按引用列表参数" },
                {
                  "identifier": "forward_by_ref",
                  "name": "按引用转交",
                  "quantity": "可选",
                  "type": "def/dep/ref_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{$pool}" }
                  ]
                },
                {
                  "identifier": "forward_by_val",
                  "name": "按值转交",
                  "quantity": "可选",
                  "type": "def/dep/val_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{$pool}" }
                  ]
                }
              ]
            }
            """;

    private static final String DEP_BOX_V1 = """
            {
              "identifier": "def/dep/box",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "容器",
              "sentence": "[条目：{items} | 无条目]。",
              "fields": [
                {
                  "identifier": "items",
                  "name": "条目列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/dep/member@1",
                  "description": "容器内成员列表"
                }
              ]
            }
            """;

    private static final String DEP_DYN_HOLDER_V1 = """
            {
              "identifier": "def/dep/dyn_holder",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "动态定义持有器",
              "sentence": "定义：{vdef}。",
              "fields": [
                { "identifier": "vdef", "name": "值定义", "quantity": "必填", "type": "def/core/value_type_def", "description": "内嵌值类型定义" }
              ]
            }
            """;

    private static final String DEP_HOST_V1 = """
            {
              "identifier": "def/dep/host",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "依赖谓词测试宿主",
              "sentence": "[成员：{members} | 无成员][，组长：{leader} | ，无组长][，按引用子项：{use_members_ref} | ，无引用子项][，按值子项：{use_members_val} | ，无按值子项][，中继：{relay_node} | ，无中继][，容器组：{boxes} | ，无容器组][，选定容器：{picked_box} | ，无选定容器][，可选容器：{opt_box} | ，无可选容器][，路径按引用：{via_opt_box_ref} | ，无路径按引用][，路径按值：{via_opt_box_val} | ，无路径按值][，引用路径按值：{via_ref_box_val} | ，无引用路径按值]，必选定义盒：{req_dyn_holder}[，动态值：{dyn_val} | ，无动态值]。",
              "fields": [
                {
                  "identifier": "members",
                  "name": "成员列表",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/dep/member@1",
                  "description": "团队成员列表"
                },
                {
                  "identifier": "leader",
                  "name": "组长",
                  "quantity": "可选",
                  "ref_target": "members",
                  "description": "引用成员列表"
                },
                {
                  "identifier": "use_members_ref",
                  "name": "按引用子项",
                  "quantity": "可选",
                  "type": "def/dep/ref_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{members}" }
                  ]
                },
                {
                  "identifier": "use_members_val",
                  "name": "按值子项",
                  "quantity": "可选",
                  "type": "def/dep/val_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{members}" }
                  ]
                },
                {
                  "identifier": "relay_node",
                  "name": "中继子项",
                  "quantity": "可选",
                  "type": "def/dep/relay@1",
                  "arguments": [
                    { "param": "pool", "value": "{members}" }
                  ]
                },
                {
                  "identifier": "boxes",
                  "name": "容器组",
                  "quantity": "列表",
                  "list_spec": { "min_items": 0 },
                  "type": "def/dep/box@1",
                  "description": "候选容器列表"
                },
                {
                  "identifier": "picked_box",
                  "name": "选定容器",
                  "quantity": "可选",
                  "ref_target": "boxes",
                  "description": "可选单值引用容器"
                },
                {
                  "identifier": "opt_box",
                  "name": "可选容器",
                  "quantity": "可选",
                  "type": "def/dep/box@1",
                  "description": "可选单值复合容器"
                },
                {
                  "identifier": "via_opt_box_ref",
                  "name": "路径按引用",
                  "quantity": "可选",
                  "type": "def/dep/ref_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{opt_box.items}" }
                  ]
                },
                {
                  "identifier": "via_opt_box_val",
                  "name": "路径按值",
                  "quantity": "可选",
                  "type": "def/dep/val_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{opt_box.items}" }
                  ]
                },
                {
                  "identifier": "via_ref_box_val",
                  "name": "引用路径按值",
                  "quantity": "可选",
                  "type": "def/dep/val_consumer@1",
                  "arguments": [
                    { "param": "pool", "value": "{picked_box.items}" }
                  ]
                },
                {
                  "identifier": "req_dyn_holder",
                  "name": "必选定义盒",
                  "quantity": "必填",
                  "type": "def/dep/dyn_holder@1",
                  "description": "跨子实例动态定义盒"
                },
                {
                  "identifier": "dyn_val",
                  "name": "动态值",
                  "quantity": "可选",
                  "type": "{req_dyn_holder.vdef}",
                  "description": "按跨子实例定义填写的动态值"
                }
              ]
            }
            """;

    // =========================================================================
    // 0. TC-RUN-EXEC 全量 61 条用例运行与顶层非对象输入守恒验证
    // =========================================================================

    @Test
    void tcRunExecAll61CasesPassAndMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = RunRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-EXEC.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-RUN-EXEC.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-EXEC");
        assertThat(group.cases()).hasSize(61);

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

        for (String cap : List.of(
                RunCapabilities.START_SKELETON,
                RunCapabilities.RESUME_SKELETON,
                RunCapabilities.GET_STATE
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
    // 1. 纯内核独立编译检查（无 Spring / Web 类路径）
    // =========================================================================

    @Test
    void langKernelWithRunAndRunStatePackagesCompilesCleanlyWithoutSpringOrWebClasspath(@TempDir Path tempDir)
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
                .as("me.mzj.baton.lang.*（含 run 与 run.state）仅挂载 Jackson 三 JAR 独立编译失败:\n"
                        + errOut.toString(StandardCharsets.UTF_8))
                .isEqualTo(0);

        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/RunRuntimeService.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/ExecutionEngine.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/DependencyPredicates.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/StepScriptDriver.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/StepScriptValidator.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/state/RunStateSeeder.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/state/RunStateExporter.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/run/state/RunStateExpectation.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/cases/RunCapabilities.class"))).isTrue();
    }

    // =========================================================================
    // 2. 反例 1 · 整单回滚防线测试（after == before，零 run_ident 消耗）
    // =========================================================================

    @Test
    void midExecutionFailuresRollbackWholeTransactionWithZeroIdentConsumptionAndExactBeforeState() throws Exception {
        String over4000Literal = "字".repeat(4001);
        String over2000Reason = "因".repeat(2001);

        // ① start_skeleton 传入 2 份 raw_docs，前序推进 title + 创建子实例 child + 推进 child#label 后，child#memo 触发 STEP_SCRIPT_NO_MATCH
        assertStartRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "根标题" },
                    { "match": { "field": "child" }, "action": "confirm_composite", "materials": ["src/d1", "src/d2"] },
                    { "match": { "field": "label" }, "action": "confirm_literal", "value": "子标签已写" }
                  ]
                }
                """,
                RunErrorCode.STEP_SCRIPT_NO_MATCH
        );

        // ②-a 推进中途 confirm_literal 字面值长度 4001（超过 VARCHAR(4000)）触发 STORAGE_CONFLICT 整单回滚
        assertStartRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "根标题" },
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    { "match": { "field": "label" }, "action": "confirm_literal", "value": "子标签已写" },
                    { "match": { "field": "memo" }, "action": "confirm_literal", "value": "%s" }
                  ]
                }
                """.formatted(over4000Literal),
                RunErrorCode.STORAGE_CONFLICT
        );

        // ②-b 推进中途 fail_problem 的 reason 长度 2001（超过 VARCHAR(2000)）触发 STORAGE_CONFLICT 整单回滚
        assertStartRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "根标题" },
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    { "match": { "field": "label" }, "action": "confirm_literal", "value": "子标签已写" },
                    {
                      "match": { "field": "memo" },
                      "action": "fail_problem",
                      "problem_kind": "不清楚",
                      "reason": "%s"
                    }
                  ]
                }
                """.formatted(over2000Reason),
                RunErrorCode.STORAGE_CONFLICT
        );

        // ③-a 推进中途脚本步骤引用不存在文档 src/d99 触发 STEP_SCRIPT_INVALID 整单回滚
        assertStartRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "根标题" },
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    {
                      "match": { "field": "label" },
                      "action": "confirm_literal",
                      "value": "坏出处",
                      "materials": ["src/d99"]
                    }
                  ]
                }
                """,
                RunErrorCode.STEP_SCRIPT_INVALID
        );

        // ③-b 推进中途脚本步骤引用码点越界 src/d1/1~9999 触发 STEP_SCRIPT_INVALID 整单回滚
        assertStartRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "title" }, "action": "confirm_literal", "value": "根标题" },
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    {
                      "match": { "field": "label" },
                      "action": "confirm_literal",
                      "value": "越界出处",
                      "materials": ["src/d1/1~9999"]
                    }
                  ]
                }
                """,
                RunErrorCode.STEP_SCRIPT_INVALID
        );

        // 同时核对验证台能力入口 RunCapabilities 对中途报错同样挂载 after == before 并通过 verifyPostState
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            ObjectNode preState = prepareRollbackPlannedStateJson(ds);
            ObjectNode capInput = MAPPER.createObjectNode();
            capInput.set("state", preState);
            capInput.put("execution_id", "r01");
            ArrayNode rawDocs = capInput.putArray("raw_docs");
            rawDocs.add("第一份新登记原始数据文档");
            rawDocs.add(MAPPER.readTree("{\"source\": \"用户补充\", \"content\": \"第二份用户补充文档\"}"));
            capInput.set("step_script", MAPPER.readTree("""
                    {
                      "format": "baton-step-script/1",
                      "steps": [
                        { "match": { "field": "title" }, "action": "confirm_literal", "value": "根标题" },
                        { "match": { "field": "child" }, "action": "confirm_composite" }
                      ]
                    }
                    """));

            CapabilityRegistry reg = DefaultCapabilities.registry();
            CallContext ctx = reg.newCallContext();
            JsonNode resp = ctx.call(RunCapabilities.START_SKELETON, capInput);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\": \"STEP_SCRIPT_NO_MATCH\"}"));
            assertThat(RunCapabilities.verifyPostState(
                    RunCapabilities.START_SKELETON,
                    capInput,
                    resp,
                    ctx.attachments()
            )).isEmpty();
        }

        // ④ resume_skeleton 推进中途报错（创建子实例后触发 STEP_SCRIPT_NO_MATCH / STORAGE_CONFLICT / STEP_SCRIPT_INVALID）同样整单回滚
        assertResumeRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    { "match": { "field": "label" }, "action": "confirm_literal", "value": "续跑子标签" }
                  ]
                }
                """,
                RunErrorCode.STEP_SCRIPT_NO_MATCH
        );
        assertResumeRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    { "match": { "field": "label" }, "action": "confirm_literal", "value": "%s" }
                  ]
                }
                """.formatted(over4000Literal),
                RunErrorCode.STORAGE_CONFLICT
        );
        assertResumeRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    {
                      "match": { "field": "label" },
                      "action": "fail_problem",
                      "problem_kind": "不清楚",
                      "reason": "%s"
                    }
                  ]
                }
                """.formatted(over2000Reason),
                RunErrorCode.STORAGE_CONFLICT
        );
        assertResumeRollbackToExactBeforeState(
                """
                {
                  "format": "baton-step-script/1",
                  "steps": [
                    { "match": { "field": "child" }, "action": "confirm_composite" },
                    {
                      "match": { "field": "label" },
                      "action": "confirm_literal",
                      "value": "无效素材",
                      "materials": ["src/d99"]
                    }
                  ]
                }
                """,
                RunErrorCode.STEP_SCRIPT_INVALID
        );
    }

    private static void assertResumeRollbackToExactBeforeState(
            String resumeStepScriptJson,
            RunErrorCode expectedError
    ) throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            seedRollbackTypesAndPreparePlannedExecution(ds);
            ObjectNode plan = new LinkRuntimeService(ds).getPlan("r01").plan();

            try (H2SandboxDatabase resumeSandbox = H2SandboxDatabase.open(true)) {
                DataSource rds = resumeSandbox.dataSource();
                RunStateSeeder.seed(
                        rds,
                        MAPPER.readTree("""
                                {
                                  "finalized": [%s, %s],
                                  "allocated_ids": ["r01"],
                                  "executions": [
                                    {
                                      "execution_id": "r01",
                                      "stage": "s1",
                                      "entry_type": "def/runtest/root@1",
                                      "status": "执行中",
                                      "plan": %s
                                    }
                                  ],
                                  "material_docs": [
                                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "续跑回滚测试素材原文" }
                                  ],
                                  "instances": [
                                    {
                                      "instance_id": "r01",
                                      "execution_id": "r01",
                                      "type": "def/runtest/root@1",
                                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                                      "fields": [
                                        {
                                          "field": "title",
                                          "status": "已确认",
                                          "result": {
                                            "value_kind": "字面量",
                                            "value": "已确认根标题",
                                            "source": { "kind": "原文", "materials": ["src/d1"] },
                                            "status": "已确认"
                                          }
                                        }
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(
                                ROLLBACK_LEAF_V1,
                                ROLLBACK_ROOT_V1,
                                CanonicalJsonPrinter.printJsonNode(plan)
                        )),
                        true,
                        RunCapabilities.RESUME_SKELETON
                );
                ObjectNode before = RunStateExporter.read(rds);
                StepScript script = StepScriptValidator.validate(MAPPER.readTree(resumeStepScriptJson));
                RunRuntimeService runService = new RunRuntimeService(rds);

                assertThatThrownBy(() -> runService.resumeSkeleton("r01", script))
                        .isInstanceOf(RunException.class)
                        .extracting(ex -> ((RunException) ex).errorCode())
                        .isEqualTo(expectedError);

                ObjectNode after = RunStateExporter.read(rds);
                assertThat(CanonicalJsonPrinter.printJsonNode(after))
                        .as("resumeSkeleton 触发 " + expectedError + " 后整库必须与调用前逐字节一致（零 run_ident 消耗）")
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));
            }
        }
    }

    private static void assertStartRollbackToExactBeforeState(
            String stepScriptJson,
            RunErrorCode expectedError
    ) throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            seedRollbackTypesAndPreparePlannedExecution(ds);

            ObjectNode before = RunStateExporter.read(ds);
            assertThat(before.path("allocated_ids")).hasSize(1);
            assertThat(before.path("allocated_ids").get(0).asText()).isEqualTo("r01");
            assertThat(before.path("material_docs")).isEmpty();
            assertThat(before.path("instances")).isEmpty();
            assertThat(before.path("problems")).isEmpty();
            assertThat(before.path("executions").get(0).path("status").asText()).isEqualTo("已就绪");

            StepScript script = StepScriptValidator.validate(MAPPER.readTree(stepScriptJson));
            RunRuntimeService runService = new RunRuntimeService(ds);

            assertThatThrownBy(() -> runService.startSkeletonWithRawDocs(
                    "r01",
                    List.of(
                            RawDocInput.of("第一份原始文档内容共十个字符"),
                            RawDocInput.of("用户补充", "第二份补充文档内容")
                    ),
                    script
            ))
                    .isInstanceOf(RunException.class)
                    .extracting(ex -> ((RunException) ex).errorCode())
                    .isEqualTo(expectedError);

            ObjectNode after = RunStateExporter.read(ds);
            assertThat(CanonicalJsonPrinter.printJsonNode(after))
                    .as("触发 " + expectedError + " 后整库状态与键序必须与调用前逐字节一致（零 run_ident 消耗）")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));
        }
    }

    private static void seedRollbackTypesAndPreparePlannedExecution(DataSource ds) throws Exception {
        RunStateSeeder.seed(
                ds,
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s]
                        }
                        """.formatted(ROLLBACK_LEAF_V1, ROLLBACK_ROOT_V1)),
                true,
                RunCapabilities.START_SKELETON
        );
        PrepareExecutionResult prep = new LinkRuntimeService(ds).prepareExecution("s1", "def/runtest/root@1");
        assertThat(prep.execution().executionId()).isEqualTo("r01");
    }

    private static ObjectNode prepareRollbackPlannedStateJson(DataSource ds) throws Exception {
        seedRollbackTypesAndPreparePlannedExecution(ds);
        ObjectNode exported = RunStateExporter.read(ds);
        ObjectNode preState = MAPPER.createObjectNode();
        preState.set("finalized", exported.path("library").path("finalized"));
        preState.set("allocated_ids", exported.path("allocated_ids"));
        preState.set("executions", exported.path("executions"));
        return preState;
    }

    // =========================================================================
    // 3. 反例 2 · 前置状态单点不合规精确抛 CapabilityInputException
    // =========================================================================

    @Test
    void invalidPreStatesThrowCapabilityInputExceptionAcrossAllThreeCapabilities() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 正向边界："state": {} 空对象合法放行；!stateKeyPresent 脏库抛 IllegalStateException
        try (H2SandboxDatabase cleanSandbox = H2SandboxDatabase.open(true)) {
            ObjectNode seededEmpty = RunStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    MAPPER.createObjectNode(),
                    true,
                    RunCapabilities.GET_STATE
            );
            assertThat(CanonicalJsonPrinter.printJsonNode(seededEmpty))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(RunStateExporter.emptyState()));

            try (Connection conn = cleanSandbox.dataSource().getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO run_ident (seq, ident, allocated_for) VALUES (1, 'r01', 'EXECUTION')");
            }
            assertThatThrownBy(() -> RunStateSeeder.seed(
                    cleanSandbox.dataSource(),
                    null,
                    false,
                    RunCapabilities.GET_STATE
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未清理残留数据");
        }

        ObjectNode validPlan;
        try (H2SandboxDatabase planSandbox = H2SandboxDatabase.open(true)) {
            seedRollbackTypesAndPreparePlannedExecution(planSandbox.dataSource());
            validPlan = new LinkRuntimeService(planSandbox.dataSource()).getPlan("r01").plan();
        }
        String validPlanJson = CanonicalJsonPrinter.printJsonNode(validPlan);

        List<JsonNode> invalidStates = List.of(
                // ①-a 阶段 5 跨表一致性违规："已创建" 执行名下预置复合实例
                MAPPER.readTree("""
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/runtest/leaf@1", "status": "已创建" }
                          ],
                          "instances": [
                            { "instance_id": "r01", "execution_id": "r01", "type": "def/runtest/leaf@1" }
                          ]
                        }
                        """.formatted(ROLLBACK_LEAF_V1)),
                // ①-b 阶段 5 跨表一致性违规："已就绪" 执行名下预置复合实例
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            {
                              "execution_id": "r01",
                              "stage": "s1",
                              "entry_type": "def/runtest/root@1",
                              "status": "已就绪",
                              "plan": %s
                            }
                          ],
                          "instances": [
                            { "instance_id": "r01", "execution_id": "r01", "type": "def/runtest/root@1" }
                          ]
                        }
                        """.formatted(ROLLBACK_LEAF_V1, ROLLBACK_ROOT_V1, validPlanJson)),
                // ①-c 阶段 5 跨表一致性违规："已就绪" 执行名下即使仅预置已作废实例亦严禁放行
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            {
                              "execution_id": "r01",
                              "stage": "s1",
                              "entry_type": "def/runtest/root@1",
                              "status": "已就绪",
                              "plan": %s
                            }
                          ],
                          "instances": [
                            {
                              "instance_id": "r01",
                              "execution_id": "r01",
                              "type": "def/runtest/root@1",
                              "voided": true,
                              "void_reason": "旧作废残留"
                            }
                          ]
                        }
                        """.formatted(ROLLBACK_LEAF_V1, ROLLBACK_ROOT_V1, validPlanJson)),
                // ②-a state 为 null
                MAPPER.nullNode(),
                // ②-b state 为数组
                MAPPER.readTree("[1]"),
                // ②-c state 含第 A 级未允许的顶层键（如第 B/C 级的 model_instances 或 unassigned）
                MAPPER.readTree("{\"model_instances\": []}"),
                MAPPER.readTree("{\"unassigned\": []}"),
                // ②-d "已创建" 执行违规携带 plan
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            {
                              "execution_id": "r01",
                              "stage": "s1",
                              "entry_type": "def/runtest/root@1",
                              "status": "已创建",
                              "plan": %s
                            }
                          ]
                        }
                        """.formatted(ROLLBACK_LEAF_V1, ROLLBACK_ROOT_V1, validPlanJson)),
                // ②-e 损坏的 baton-plan/1（format 非法）
                MAPPER.readTree("""
                        {
                          "finalized": [%s, %s],
                          "allocated_ids": ["r01"],
                          "executions": [
                            {
                              "execution_id": "r01",
                              "stage": "s1",
                              "entry_type": "def/runtest/root@1",
                              "status": "已就绪",
                              "plan": { "format": "baton-plan/999" }
                            }
                          ]
                        }
                        """.formatted(ROLLBACK_LEAF_V1, ROLLBACK_ROOT_V1))
        );

        Map<String, ObjectNode> minimalPayloads = Map.of(
                RunCapabilities.START_SKELETON,
                (ObjectNode) MAPPER.readTree("""
                        {
                          "execution_id": "r01",
                          "raw_docs": ["素材"],
                          "step_script": { "format": "baton-step-script/1", "steps": [] }
                        }
                        """),
                RunCapabilities.RESUME_SKELETON,
                (ObjectNode) MAPPER.readTree("""
                        {
                          "execution_id": "r01",
                          "step_script": { "format": "baton-step-script/1", "steps": [] }
                        }
                        """),
                RunCapabilities.GET_STATE,
                (ObjectNode) MAPPER.readTree("""
                        {
                          "execution_id": "r01"
                        }
                        """)
        );

        for (JsonNode badState : invalidStates) {
            try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> RunStateSeeder.seed(
                        sb.dataSource(),
                        badState.deepCopy(),
                        true,
                        RunCapabilities.START_SKELETON
                )).isInstanceOf(StateRejectedException.class);
                assertThat(CanonicalJsonPrinter.printJsonNode(RunStateExporter.read(sb.dataSource())))
                        .as("前置 state 装入失败回滚后库表必须保持空状态: " + badState)
                        .isEqualTo(CanonicalJsonPrinter.printJsonNode(RunStateExporter.emptyState()));
            }
            for (Map.Entry<String, ObjectNode> entry : minimalPayloads.entrySet()) {
                ObjectNode req = entry.getValue().deepCopy();
                req.set("state", badState.deepCopy());
                assertThatThrownBy(() -> registry.newCallContext().call(entry.getKey(), req))
                        .as("能力 " + entry.getKey() + " 面对不合规前置 state 必须精确抛 CapabilityInputException: " + badState)
                        .isInstanceOf(CapabilityInputException.class);
            }
        }
    }

    // =========================================================================
    // 4. 反例 3 · RunCapabilities.verifyPostState 不变量 2–9 单点篡改逐项检出
    // =========================================================================

    @Test
    void verifyPostStateDetectsSinglePointTamperingAcrossInvariants2Through9() throws Exception {
        CapabilityRegistry reg = DefaultCapabilities.registry();

        // 构造一套多覆盖真实基线（含既有素材 d1、既有已完成子实例、已作废旧历史实例、列表、引用、问题记录）
        CaseGroupFile group;
        try (InputStream in = RunRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-EXEC.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
        for (CaseGroupFile.CaseItem c : group.cases()) {
            byId.put(c.id(), c);
        }

        // 基线 A：TC-RUN-EXEC-020（resume_skeleton：既有已完成子实例 r04、既有素材 d1、推进到全部完成 已结束/完成）
        ExecutedBaseline baseResumeComplete = executeBaseline(reg, byId.get("TC-RUN-EXEC-020"));
        // 基线 B：TC-RUN-EXEC-010（start_skeleton：team#members 触发“重复”p1 置受阻，leader/deputies 待处理，保持执行中）
        ExecutedBaseline baseBlockedList = executeBaseline(reg, byId.get("TC-RUN-EXEC-010"));
        // 基线 C：TC-RUN-EXEC-003（start_skeleton：含引用字段、复合列表与子实例完成）
        ExecutedBaseline baseCompositeRef = executeBaseline(reg, byId.get("TC-RUN-EXEC-003"));
        // 基线 D：TC-RUN-EXEC-008（get_state：含已作废旧根 r01 与新存活根 r03）
        ExecutedBaseline baseGetStateWithVoided = executeBaseline(reg, byId.get("TC-RUN-EXEC-008"));
        // 基线 E：TC-RUN-EXEC-007（get_state：原根已作废且无存活根，省略 root_instance_id）
        ExecutedBaseline baseGetStateNoRoot = executeBaseline(reg, byId.get("TC-RUN-EXEC-007"));
        // 基线 F：TC-RUN-EXEC-038（start_skeleton：中途 STEP_SCRIPT_NO_MATCH 报错回滚）
        ExecutedBaseline baseErrorRollback = executeBaseline(reg, byId.get("TC-RUN-EXEC-038"));
        // 基线 G：自建含既有问题 p1 的 resume_skeleton 基线（用于不变量 3 既有问题篡改与不变量 4 既有作废实例篡改）
        ExecutedBaseline baseWithPreExistingProblemAndVoided = buildResumeBaselineWithExistingProblemAndVoided(reg);

        // 顺带验证不变量 1：篡改 after.library
        assertTamperDetected(baseResumeComplete, "不变量 1 违反", m ->
                ((ArrayNode) m.after.path("library").path("designs")).add(MAPPER.createObjectNode().put("name", "脏设计")));

        // ---------- 不变量 2：报错返回与只读能力零副作用 ----------
        // 2a. 错误返回 STEP_SCRIPT_NO_MATCH 但 after.allocated_ids 多出 r02
        assertTamperDetected(baseErrorRollback, "不变量 2 违反", m ->
                ((ArrayNode) m.after.get("allocated_ids")).add("r02"));
        // 2b. run.get_state 成功返回但 after.allocated_ids 多出 r99
        assertTamperDetected(baseGetStateWithVoided, "不变量 2 违反", m ->
                ((ArrayNode) m.after.get("allocated_ids")).add("r99"));

        // ---------- 不变量 3：单调追加与不可篡改守恒 ----------
        // 3a. 篡改 after.allocated_ids 原有前缀
        assertTamperDetected(baseResumeComplete, "不变量 3 违反", m ->
                ((ArrayNode) m.after.get("allocated_ids")).set(0, MAPPER.getNodeFactory().textNode("r99")));
        // 3b. 篡改既有 after.material_docs[0].content
        assertTamperDetected(baseResumeComplete, "不变量 3 违反", m ->
                ((ObjectNode) m.after.path("material_docs").get(0)).put("content", "被篡改的既有素材原文"));
        // 3c. 篡改既有 after.problems[0].judgment.reason（同时保持 ProblemSnapshot 自身结构合法）
        assertTamperDetected(baseWithPreExistingProblemAndVoided, "不变量 3 违反", m ->
                ((ObjectNode) m.after.path("problems").get(0).path("judgment")).put("reason", "被篡改的既有问题理由"));

        // ---------- 不变量 4：G4 不可变与作废留痕守恒 ----------
        // 4a. 篡改 before 中已处于“已完成”的既有子实例 r04 在 after.instances 中的字段值
        assertTamperDetected(baseResumeComplete, "不变量 4 违反", m -> {
            ObjectNode r04 = findInstanceInArray((ArrayNode) m.after.get("instances"), "r04");
            ObjectNode titleField = findFieldInInst(r04, "title");
            ((ObjectNode) titleField.get("result")).put("value", "被篡改的已完成实例字段");
        });
        // 4b. 篡改 before 中已作废实例在 after.instances 中的 void_reason
        assertTamperDetected(baseWithPreExistingProblemAndVoided, "不变量 4 违反", m -> {
            ObjectNode voidedInst = findInstanceInArray((ArrayNode) m.after.get("instances"), "r02");
            voidedInst.put("void_reason", "被篡改的既有作废原因");
        });

        // ---------- 不变量 5：G1 未落地列表零脏项与无孤儿活跃子实例 ----------
        // 5a. 向“受阻”列表字段 members 注入合法结构与键序的非空 items
        assertTamperDetected(baseBlockedList, "不变量 5 违反", m -> {
            ObjectNode r01 = findInstanceInArray((ArrayNode) m.after.get("instances"), "r01");
            ObjectNode membersField = findFieldInInst(r01, "members");
            ObjectNode dirtyItem = MAPPER.createObjectNode();
            dirtyItem.put("item_seq", 1);
            dirtyItem.put("item_id", "r88");
            dirtyItem.put("item_position", "inst/team_s1[r01]/members[r88]");
            dirtyItem.put("value_kind", "字面量");
            dirtyItem.put("value", "脏落地项");
            ObjectNode src = MAPPER.createObjectNode();
            src.put("kind", "原文");
            src.putArray("materials").add("src/d1");
            dirtyItem.set("source", src);
            dirtyItem.put("status", "受阻");
            dirtyItem.put("blocked_by_problem", "p1");
            ((ArrayNode) membersField.get("items")).add(dirtyItem);
        });
        // 5b. 活跃子实例未绑定在父实例字段中（清空父字段 items 产生孤儿活跃子实例）
        assertTamperDetected(baseCompositeRef, "不变量 5 违反", m -> {
            ObjectNode root = (ObjectNode) m.after.path("instances").get(0);
            for (JsonNode f : root.get("fields")) {
                if ("列表".equals(f.path("quantity").asText())
                        && f.path("items").size() > 0
                        && "下层实例".equals(f.path("items").get(0).path("value_kind").asText())) {
                    ((ArrayNode) f.get("items")).removeAll();
                    return;
                }
            }
            throw new IllegalStateException("基线 TC-RUN-EXEC-003 未找到复合列表字段");
        });

        // ---------- 不变量 6：G2 零作废引用与零作废子绑定 ----------
        // 6a. 将未作废父实例单值/列表下层实例的 child_instance_id 指向不存在/已作废的 r99（针对单值复合）
        assertTamperDetected(baseResumeComplete, "不变量 6 违反", m -> {
            ObjectNode r01 = findInstanceInArray((ArrayNode) m.after.get("instances"), "r01");
            ObjectNode optBox = findFieldInInst(r01, "opt_box");
            ((ObjectNode) optBox.get("result")).put("child_instance_id", "r99");
            // 同步移除原 r02 的 parent 绑定以避免先触发不变量 5 的孤儿活跃子实例检查，精准直达不变量 6
            ArrayNode insts = (ArrayNode) m.after.get("instances");
            for (int i = insts.size() - 1; i >= 0; i--) {
                String id = insts.get(i).path("instance_id").asText();
                if (!"r01".equals(id)) {
                    ObjectNode child = (ObjectNode) insts.get(i);
                    replaceCompletedOrProcessingWithVoidedInPlace(child);
                }
            }
            // 将 before.instances 设为空以跳过不变量 4 对预置实例的比对，纯粹测试不变量 6 的 child_instance_id 悬空
            ((ArrayNode) m.before.get("instances")).removeAll();
        });
        // 6b. 将未作废实例引用字段的 ref_target_id 篡改为不存在/已作废的 r99
        assertTamperDetected(baseCompositeRef, "不变量 6 违反", m -> {
            for (JsonNode inst : m.after.get("instances")) {
                for (JsonNode f : inst.get("fields")) {
                    if (f.has("result") && "引用".equals(f.path("result").path("value_kind").asText())) {
                        ((ObjectNode) f.get("result")).put("ref_target_id", "r99");
                        return;
                    }
                    if (f.has("items")) {
                        for (JsonNode it : f.get("items")) {
                            if ("引用".equals(it.path("value_kind").asText())) {
                                ((ObjectNode) it).put("ref_target_id", "r99");
                                return;
                            }
                        }
                    }
                }
            }
            throw new IllegalStateException("基线 TC-RUN-EXEC-003 未找到引用提取结果");
        });

        // ---------- 不变量 7：实例完成与祖先联动守恒 ----------
        // 7a. 含非“已确认”字段（受阻/待处理）的新根实例被篡改为“已完成”
        assertTamperDetected(baseBlockedList, "不变量 7 违反", m -> {
            ObjectNode r01 = findInstanceInArray((ArrayNode) m.after.get("instances"), "r01");
            r01.put("status", "已完成");
        });
        // 7b. 子实例仍为“处理中”，活跃父实例却在本次被新置为“已完成”
        assertTamperDetected(baseCompositeRef, "不变量 7 违反", m -> {
            ArrayNode insts = (ArrayNode) m.after.get("instances");
            assertThat(insts.size()).isGreaterThanOrEqualTo(2);
            ObjectNode child = (ObjectNode) insts.get(1);
            child.put("status", "处理中");
        });

        // ---------- 不变量 8：执行状态机对齐 ----------
        // 8a. 活跃根实例已是“已完成”且无未结问题，但 ok.execution 与 after.executions[0] 仍停在“执行中”
        assertTamperDetected(baseResumeComplete, "不变量 8 违反", m -> {
            ObjectNode afterEx = (ObjectNode) m.after.path("executions").get(0);
            afterEx.put("status", "执行中");
            afterEx.remove("outcome");
            ObjectNode okEx = (ObjectNode) m.response.path("ok").path("execution");
            okEx.put("status", "执行中");
            okEx.remove("outcome");
        });
        // 8b. 根实例仍“处理中”（未完成），却将 ok.execution 与 after.executions[0] 篡改为“已结束 / 完成”
        assertTamperDetected(baseBlockedList, "不变量 8 违反", m -> {
            setExecutionEndedCompletedInCanonicalOrder((ObjectNode) m.after.path("executions").get(0));
            setExecutionEndedCompletedInCanonicalOrder((ObjectNode) m.response.path("ok").path("execution"));
        });

        // ---------- 不变量 9：输出与库表同源及递归键序 ----------
        // 9a. ok.instances 与 after.instances 不一致
        assertTamperDetected(baseResumeComplete, "不变量 9 违反", m ->
                ((ArrayNode) m.response.path("ok").get("instances")).remove(0));
        // 9b. 在 ok.advanced_fields 中注入 before 已确认字段的幻影推进记录（position 与 r04 真实位置一致，精准命中 beforeConfirmedFields）
        assertTamperDetected(baseResumeComplete, "重复推进了 before 中已为 '已确认' 的字段", m -> {
            ObjectNode phantom = MAPPER.createObjectNode();
            phantom.put("instance_id", "r04");
            phantom.put("field", "memo");
            phantom.put("position", "inst/pb_deep[r01]/opt_box[r02]/items[r04]/memo");
            phantom.put("action", "confirm_literal");
            phantom.put("after_status", "已确认");
            ((ArrayNode) m.response.path("ok").get("advanced_fields")).add(phantom);
        });
        // 9c. 篡改顶层 ok.root_instance_id 与存活根不一致
        assertTamperDetected(baseResumeComplete, "不变量 9 违反", m ->
                ((ObjectNode) m.response.get("ok")).put("root_instance_id", "r99"));
        // 9d. 在无存活根的 run.get_state 响应中违规塞入 root_instance_id
        assertTamperDetected(baseGetStateNoRoot, "不变量 9 违反", m -> {
            ObjectNode oldOk = (ObjectNode) m.response.get("ok");
            ObjectNode badOk = MAPPER.createObjectNode();
            badOk.set("execution", oldOk.get("execution"));
            badOk.put("root_instance_id", "r01");
            badOk.set("instances", oldOk.get("instances"));
            badOk.set("problems", oldOk.get("problems"));
            m.response.set("ok", badOk);
        });
        // 9e. 打乱 ok 顶层或 advanced_fields[0] 的键序
        assertTamperDetected(baseResumeComplete, "不变量 9 违反", m -> {
            ArrayNode advArr = (ArrayNode) m.response.path("ok").get("advanced_fields");
            ObjectNode first = (ObjectNode) advArr.get(0);
            ObjectNode reordered = MAPPER.createObjectNode();
            reordered.put("field", first.get("field").textValue());
            reordered.put("instance_id", first.get("instance_id").textValue());
            reordered.put("position", first.get("position").textValue());
            reordered.put("action", first.get("action").textValue());
            reordered.put("after_status", first.get("after_status").textValue());
            advArr.set(0, reordered);
        });
    }

    // =========================================================================
    // 5. 反例 4 · 错误码白名单关闭默认放行测试（抛 IllegalStateException）
    // =========================================================================

    @Test
    void errorCodeWhitelistGuardsThrowIllegalStateExceptionOnDisallowedCodes() throws Exception {
        // 1. RunErrorCode.requireAllowed / allowedForCapability 白名单校验
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunCapabilities.GET_STATE, RunErrorCode.PLAN_NOT_FOUND))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PLAN_NOT_FOUND");
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunCapabilities.GET_STATE, RunErrorCode.STEP_SCRIPT_INVALID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STEP_SCRIPT_INVALID");
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(
                RunCapabilities.RESUME_SKELETON, RunErrorCode.ENTRY_PARAMS_UNBOUND
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ENTRY_PARAMS_UNBOUND");
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(
                RunCapabilities.RESUME_SKELETON, RunErrorCode.MATERIAL_DOC_NOT_FOUND
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MATERIAL_DOC_NOT_FOUND");
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(
                RunCapabilities.START_SKELETON, RunErrorCode.ROOT_INSTANCE_NOT_FOUND
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ROOT_INSTANCE_NOT_FOUND");
        assertThatThrownBy(() -> RunErrorCode.requireAllowed(RunCapabilities.START_SKELETON, null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RunErrorCode.allowedForCapability("run.unknown_cap"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RunErrorCode.allowedForCapability(null))
                .isInstanceOf(IllegalStateException.class);

        // 2. StepScriptDriver.mapStepActionInstError 拒绝全部 6 个未列入白名单的内部状态 InstErrorCode
        for (InstErrorCode disallowedInstCode : List.of(
                InstErrorCode.EXECUTION_ID_INVALID,
                InstErrorCode.EXECUTION_NOT_FOUND,
                InstErrorCode.ROOT_INSTANCE_ALREADY_EXISTS,
                InstErrorCode.INSTANCE_NOT_FOUND,
                InstErrorCode.INSTANCE_IMMUTABLE,
                InstErrorCode.INSTANCE_ALREADY_VOIDED
        )) {
            assertThatThrownBy(() -> StepScriptDriver.mapStepActionInstError(disallowedInstCode))
                    .as("InstErrorCode." + disallowedInstCode + " 不得被归并为 STEP_SCRIPT_INVALID，必须抛 IllegalStateException")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(disallowedInstCode.name());
        }

        // 3. StepScriptDriver.mapFailProblemProbError 拒绝除 STORAGE_CONFLICT 之外的全部 20 个 ProbErrorCode
        assertThat(StepScriptDriver.mapFailProblemProbError(ProbErrorCode.STORAGE_CONFLICT))
                .isEqualTo(RunErrorCode.STORAGE_CONFLICT);
        for (ProbErrorCode probCode : ProbErrorCode.values()) {
            if (probCode == ProbErrorCode.STORAGE_CONFLICT) {
                continue;
            }
            assertThatThrownBy(() -> StepScriptDriver.mapFailProblemProbError(probCode))
                    .as("ProbErrorCode." + probCode + " 在 fail_problem 映射器中必须抛 IllegalStateException")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(probCode.name());
        }

        // 4. 构造自定义 FieldAdvanceDriver 桩注入非白名单 RunErrorCode（在 resume 路径抛出 ENTRY_PARAMS_UNBOUND），
        //    经 RunRuntimeService.resumeSkeleton 包级重载触发产品代码 catch 中的白名单守卫并整单回滚
        try (H2SandboxDatabase planSb = H2SandboxDatabase.open(true);
             H2SandboxDatabase resumeSb = H2SandboxDatabase.open(true)) {
            seedRollbackTypesAndPreparePlannedExecution(planSb.dataSource());
            ObjectNode plan = new LinkRuntimeService(planSb.dataSource()).getPlan("r01").plan();

            DataSource rds = resumeSb.dataSource();
            RunStateSeeder.seed(
                    rds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s, %s],
                              "allocated_ids": ["r01"],
                              "executions": [
                                {
                                  "execution_id": "r01",
                                  "stage": "s1",
                                  "entry_type": "def/runtest/root@1",
                                  "status": "执行中",
                                  "plan": %s
                                }
                              ],
                              "material_docs": [
                                { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "白名单桩测试素材" }
                              ],
                              "instances": [
                                {
                                  "instance_id": "r01",
                                  "execution_id": "r01",
                                  "type": "def/runtest/root@1",
                                  "materials": [{ "position": "src/d1", "source": "上层传下" }],
                                  "fields": [
                                    {
                                      "field": "title",
                                      "status": "已确认",
                                      "result": {
                                        "value_kind": "字面量",
                                        "value": "已确认根标题",
                                        "source": { "kind": "原文", "materials": ["src/d1"] },
                                        "status": "已确认"
                                      }
                                    }
                                  ]
                                }
                              ]
                            }
                            """.formatted(
                            ROLLBACK_LEAF_V1,
                            ROLLBACK_ROOT_V1,
                            CanonicalJsonPrinter.printJsonNode(plan)
                    )),
                    true,
                    RunCapabilities.RESUME_SKELETON
            );
            ObjectNode before = RunStateExporter.read(rds);
            StepScript emptyScript = StepScriptValidator.validate(
                    MAPPER.readTree("{\"format\": \"baton-step-script/1\", \"steps\": []}")
            );
            RunRuntimeService runService = new RunRuntimeService(rds);
            FieldAdvanceDriver disallowedDriver = (c, inst, td, fi, fd, tp, fp, bp) -> {
                throw new RunException(RunErrorCode.ENTRY_PARAMS_UNBOUND, "桩注入非 resume 白名单错误码");
            };

            assertThatThrownBy(() -> runService.resumeSkeleton("r01", emptyScript, disallowedDriver))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ENTRY_PARAMS_UNBOUND");
            assertThat(CanonicalJsonPrinter.printJsonNode(RunStateExporter.read(rds)))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));

            // 在连接上下文上对已完成实例再次调 completeInstanceOnConnection，触发内部 InstErrorCode.INSTANCE_IMMUTABLE -> IllegalStateException
            JdbcTransactions.executeAndRollback(rds, conn -> {
                Long execRowId = LinkRuntimeService.findExecutionRowIdByIdent(conn, "r01");
                assertThat(execRowId).isNotNull();
                StoredPlanSnapshotRow stored = LinkRuntimeService.queryStoredPlanSnapshotByIdent(conn, "r01");
                ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                        conn,
                        execRowId,
                        stored.executionMeta().record(),
                        PlanSnapshotIndex.fromPlan(stored.plan()),
                        new SrcRuntimeService(rds),
                        new InstRuntimeService(rds),
                        new ProbRuntimeService(rds)
                );
                ctx.completeInstanceOnConnection("r01");
                assertThatThrownBy(() -> ctx.completeInstanceOnConnection("r01"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("INSTANCE_IMMUTABLE");
                return null;
            });
        }
    }

    // =========================================================================
    // 6. 反例 5 · DependencyPredicates 独立正反例单元测试
    // =========================================================================

    @Test
    void dependencyPredicatesCoverByRefVsByValueEmptyShortCircuitMultiHopPathAndR6ValueTypeDefBase()
            throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            RunStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [
                                %s, %s, %s, %s, %s, %s, %s
                              ]
                            }
                            """.formatted(
                            DEP_MEMBER_V1,
                            DEP_REF_CONSUMER_V1,
                            DEP_VAL_CONSUMER_V1,
                            DEP_RELAY_V1,
                            DEP_BOX_V1,
                            DEP_DYN_HOLDER_V1,
                            DEP_HOST_V1
                    )),
                    true,
                    RunCapabilities.START_SKELETON
            );

            LinkRuntimeService linkService = new LinkRuntimeService(ds);
            PrepareExecutionResult prep = linkService.prepareExecution("s1", "def/dep/host@1");
            assertThat(prep.execution().executionId()).isEqualTo("r01");
            PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(prep.plan());
            TypePlanEntry hostTp = planIndex.typePlan("def/dep/host@1");
            TypePlanEntry relayTp = planIndex.typePlan("def/dep/relay@1");
            assertThat(hostTp).isNotNull();
            assertThat(relayTp).isNotNull();

            SrcRuntimeService srcService = new SrcRuntimeService(ds);
            InstRuntimeService instService = new InstRuntimeService(ds);
            ProbRuntimeService probService = new ProbRuntimeService(ds);

            JdbcTransactions.executeAndRollback(ds, conn -> {
                long execRowId = LinkRuntimeService.findExecutionRowIdByIdent(conn, "r01");
                LinkRuntimeService.lockExecutionMetadataById(conn, execRowId);
                srcService.registerDocOnConnection(conn, execRowId, "r01", "原始数据", "依赖谓词全分支测试素材原文", null);
                var runningExec = LinkRuntimeService.markExecutionRunningOnConnection(conn, execRowId, "r01");
                instService.createRootOnConnection(conn, execRowId, "r01", List.of("src/d1"));

                ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                        conn, execRowId, runningExec, planIndex, srcService, instService, probService
                );

                // -------------------- 初始全“待处理”反例 --------------------
                InstanceSnapshot root0 = ctx.findComposite("r01");
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "leader", Map.of()))
                        .isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "use_members_ref", Map.of()))
                        .isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "use_members_val", Map.of()))
                        .isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "via_opt_box_ref", Map.of()))
                        .isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "via_opt_box_val", Map.of()))
                        .isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "via_ref_box_val", Map.of()))
                        .isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(ctx, root0, hostTp, "dyn_val", Map.of()))
                        .isFalse();

                // -------------------- ① 按引用 vs 按值（字段与参数） --------------------
                // 落地复合列表 members = [m1, m2]，其中 m2 全部字段确认，m1 的 role 字段仍处于“待处理”
                InstanceSnapshot m1 = ctx.createChildOnConnection("r01", "members", 1, "def/dep/member@1", List.of("src/d1"));
                InstanceSnapshot m2 = ctx.createChildOnConnection("r01", "members", 2, "def/dep/member@1", List.of("src/d1"));
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "members",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(
                                compositeItem(m1.instanceId(), "src/d1"),
                                compositeItem(m2.instanceId(), "src/d1")
                        )
                ));
                confirmLiteralField(ctx, m1.instanceId(), "m_name", "张三", ValueSourceKind.ORIGINAL);
                confirmLiteralField(ctx, m2.instanceId(), "m_name", "李四", ValueSourceKind.ORIGINAL);
                confirmLiteralField(ctx, m2.instanceId(), "role", "架构师", ValueSourceKind.ORIGINAL);
                // 注意：m1#role 保持“待处理”

                InstanceSnapshot rootAfterMembersLanded = ctx.findComposite("r01");
                assertThat(DependencyPredicates.isCompositeSubtreeDataReady(ctx, ctx.findComposite(m2.instanceId())))
                        .isTrue();
                assertThat(DependencyPredicates.isCompositeSubtreeDataReady(ctx, ctx.findComposite(m1.instanceId())))
                        .isFalse();
                assertThat(DependencyPredicates.isFieldValueReady(ctx, rootAfterMembersLanded, "members"))
                        .isFalse();

                // 按引用边（"引用" leader、按引用 "传参" use_members_ref）：列表自身已确认即解锁 -> true（正例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterMembersLanded, hostTp, "leader", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterMembersLanded, hostTp, "use_members_ref", Map.of()
                )).isTrue();
                // 按值传参边（use_members_val）：m1 仍有未确认字段 -> false（反例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterMembersLanded, hostTp, "use_members_val", Map.of()
                )).isFalse();

                // 参数级 isParamValueReady 及参数转交边（relay_node）正反例
                BoundParam byValParam = BoundParam.byValue(
                        "val_p",
                        "按值参数",
                        Quantity.REQUIRED,
                        "def/core/text",
                        new ValData.LiteralVal("def/core/text", "恒就绪"),
                        MAPPER.createObjectNode().put("kind", "value").put("value", "恒就绪")
                );
                assertThat(DependencyPredicates.isParamValueReady(ctx, byValParam)).isTrue();

                ObjectNode refSnap = MAPPER.createObjectNode();
                refSnap.put("kind", "ref_list");
                refSnap.putArray("item_ids").add(m1.instanceId()).add(m2.instanceId());
                BoundParam byRefParam = BoundParam.byRef(
                        "pool",
                        "中转池",
                        "def/dep/member@1",
                        List.of(m1.instanceId(), m2.instanceId()),
                        refSnap
                );
                // m1 未完结时，按引用参数自身 isParamValueReady 为 false（反例）
                assertThat(DependencyPredicates.isParamValueReady(ctx, byRefParam)).isFalse();

                InstanceSnapshot relayInst = ctx.createChildOnConnection(
                        "r01", "relay_node", null, "def/dep/relay@1", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "relay_node",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        compositeItem(relayInst.instanceId(), "src/d1"),
                        false,
                        null
                ));
                Map<String, BoundParam> derivedRelayParams = DependencyPredicates.deriveBoundParamsAlongAncestors(
                        ctx, ctx.findComposite(relayInst.instanceId())
                );
                assertThat(derivedRelayParams).containsKey("pool");
                // 在 relay 子实例内：按引用转交 {$pool} -> true（正例）；按值转交 {$pool} -> false（反例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, ctx.findComposite(relayInst.instanceId()), relayTp, "forward_by_ref", derivedRelayParams
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, ctx.findComposite(relayInst.instanceId()), relayTp, "forward_by_val", derivedRelayParams
                )).isFalse();

                // 补齐 m1#role 确认后，子树完结：按值字段边、按引用参数 isParamValueReady、按值转交参数边全部变为 true（正例）
                confirmLiteralField(ctx, m1.instanceId(), "role", "研发", ValueSourceKind.ORIGINAL);
                InstanceSnapshot rootAfterM1Done = ctx.findComposite("r01");
                assertThat(DependencyPredicates.isFieldValueReady(ctx, rootAfterM1Done, "members")).isTrue();
                assertThat(DependencyPredicates.isParamValueReady(ctx, byRefParam)).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterM1Done, hostTp, "use_members_val", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, ctx.findComposite(relayInst.instanceId()), relayTp, "forward_by_val", derivedRelayParams
                )).isTrue();

                // -------------------- ② 可选单值复合 / 可选单值引用置空短路 --------------------
                // 将可选单值复合 opt_box 与可选单值引用 picked_box 均确认为空（result == null）
                confirmEmptyOptionalField(ctx, "r01", "opt_box");
                confirmEmptyOptionalField(ctx, "r01", "picked_box");
                InstanceSnapshot rootAfterEmptyOpt = ctx.findComposite("r01");

                // 按引用与按值路径入边均立即置空短路返回 true（正例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterEmptyOpt, hostTp, "via_opt_box_ref", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterEmptyOpt, hostTp, "via_opt_box_val", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterEmptyOpt, hostTp, "via_ref_box_val", Map.of()
                )).isTrue();

                // 动态类型边（allowEmptyShortCircuit = false）遇到空中间段返回 false（反例）
                assertThat(DependencyPredicates.checkPathConfirmedToEnd(
                        ctx, rootAfterEmptyOpt, List.of("opt_box", "items"), false, false
                )).isFalse();
                assertThat(DependencyPredicates.checkPathConfirmedToEnd(
                        ctx, rootAfterEmptyOpt, List.of("picked_box", "items"), false, false
                )).isFalse();
                TypePlanEntry syntheticDynEdgeTp = new TypePlanEntry(
                        "def/dep/host@1",
                        "def/dep/host",
                        1,
                        "合成动态边校验",
                        List.of(),
                        List.of("opt_box", "dyn_val"),
                        List.of(new FieldPlanEntry(
                                "dyn_val", Quantity.OPTIONAL, "值或引用", "动态值类型", "{opt_box.vdef}",
                                "def/dep/dyn_holder@1#vdef", "运行时确定"
                        )),
                        List.of(new DependencyEdge(
                                "动态类型", "字段", "opt_box", null, List.of("opt_box", "vdef"),
                                "dyn_val", null, "def/dep/dyn_holder@1#vdef"
                        ))
                );
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootAfterEmptyOpt, syntheticDynEdgeTp, "dyn_val", Map.of()
                )).isFalse();

                // -------------------- ③ 跨子实例多段路径（含复合列表完结检查） --------------------
                // 在另一新箱子实例路径 boxes -> picked_box -> items 上测试非空多段路径（opt_box 亦用独立子实例对比）
                InstanceSnapshot box1 = ctx.createChildOnConnection("r01", "boxes", 1, "def/dep/box@1", List.of("src/d1"));
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "boxes",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(compositeItem(box1.instanceId(), "src/d1"))
                ));
                // 将 picked_box 改为指向 box1（单值引用字段可覆写）
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "picked_box",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        new ExtractionInput(
                                ValueKind.REF,
                                null,
                                null,
                                box1.instanceId(),
                                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of("src/d1")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ),
                        false,
                        null
                ));
                // 同时为 opt_box 创建真实子实例 boxOpt，内部 items 落地 2 个子实例 itemA（已完结）与 itemB（尚有待处理字段）
                InstanceSnapshot boxOpt = ctx.createChildOnConnection("r01", "opt_box", null, "def/dep/box@1", List.of("src/d1"));
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "opt_box",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        compositeItem(boxOpt.instanceId(), "src/d1"),
                        false,
                        null
                ));
                InstanceSnapshot itemA = ctx.createChildOnConnection(
                        boxOpt.instanceId(), "items", 1, "def/dep/member@1", List.of("src/d1")
                );
                InstanceSnapshot itemB = ctx.createChildOnConnection(
                        boxOpt.instanceId(), "items", 2, "def/dep/member@1", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        boxOpt.instanceId(),
                        "items",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(
                                compositeItem(itemA.instanceId(), "src/d1"),
                                compositeItem(itemB.instanceId(), "src/d1")
                        )
                ));
                confirmLiteralField(ctx, itemA.instanceId(), "m_name", "甲", ValueSourceKind.ORIGINAL);
                confirmLiteralField(ctx, itemA.instanceId(), "role", "主程", ValueSourceKind.ORIGINAL);
                confirmLiteralField(ctx, itemB.instanceId(), "m_name", "乙", ValueSourceKind.ORIGINAL);
                // itemB#role 仍处于“待处理”

                InstanceSnapshot rootWithBoxOpt = ctx.findComposite("r01");
                // 多段路径 ["opt_box", "items"]：按引用边立即返回 true（正例）；按值边因 itemB 未完结返回 false（反例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootWithBoxOpt, hostTp, "via_opt_box_ref", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootWithBoxOpt, hostTp, "via_opt_box_val", Map.of()
                )).isFalse();
                // picked_box 指向的 box1#items 尚为“待处理”，引用多段路径返回 false（反例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootWithBoxOpt, hostTp, "via_ref_box_val", Map.of()
                )).isFalse();

                // 补齐 itemB#role 与 box1#items 空列表确认后，两条按值多段路径均变为 true（正例）
                confirmLiteralField(ctx, itemB.instanceId(), "role", "测试", ValueSourceKind.ORIGINAL);
                ctx.putFieldOnConnection(new PutFieldInput(
                        box1.instanceId(), "items", FieldStatus.CONFIRMED, null, null, false, null, true, List.of()
                ));
                InstanceSnapshot rootWithAllBoxesDone = ctx.findComposite("r01");
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootWithAllBoxesDone, hostTp, "via_opt_box_val", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, rootWithAllBoxesDone, hostTp, "via_ref_box_val", Map.of()
                )).isTrue();

                // -------------------- ④ R6 内置 def/core/value_type_def 的 {base} 依赖与跨子实例动态类型边 --------------------
                InstanceSnapshot holder = ctx.createChildOnConnection(
                        "r01", "req_dyn_holder", null, "def/dep/dyn_holder@1", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "req_dyn_holder",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        compositeItem(holder.instanceId(), "src/d1"),
                        false,
                        null
                ));
                // holder#vdef 尚处“待处理”，跨子实例动态类型边 {req_dyn_holder.vdef} 未解锁 -> false（反例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, ctx.findComposite("r01"), hostTp, "dyn_val", Map.of()
                )).isFalse();

                // 创建 R6 内置定义数据实例 def/core/value_type_def 并确认绑定到 holder#vdef
                InstanceSnapshot vdefInst = ctx.createChildOnConnection(
                        holder.instanceId(), "vdef", null, "def/core/value_type_def", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        holder.instanceId(),
                        "vdef",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        new ExtractionInput(
                                ValueKind.DEF_DATA,
                                null,
                                vdefInst.instanceId(),
                                null,
                                new SourceInput(ValueSourceKind.DEFINITION, null, List.of("src/d1")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ),
                        false,
                        null
                ));

                // 此时 holder#vdef 字段自身已确认，动态类型边 {req_dyn_holder.vdef} 解锁为 true（正例）
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, ctx.findComposite("r01"), hostTp, "dyn_val", Map.of()
                )).isTrue();

                // 检查 R6 内置 def/core/value_type_def 内部字段依赖：base 为“待处理”时
                InstanceSnapshot vdefPendingBase = ctx.findComposite(vdefInst.instanceId());
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefPendingBase, null, "base", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefPendingBase, null, "options_ordered", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefPendingBase, null, "options", Map.of()
                )).isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefPendingBase, null, "min_value", Map.of()
                )).isFalse();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefPendingBase, null, "max_value", Map.of()
                )).isFalse();

                // base 确认为 "def/core/number"（出处 "定义"）后，options / min_value / max_value 全部解锁为 true（正例）
                confirmLiteralField(ctx, vdefInst.instanceId(), "base", "def/core/number", ValueSourceKind.DEFINITION);
                InstanceSnapshot vdefConfirmedBase = ctx.findComposite(vdefInst.instanceId());
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefConfirmedBase, null, "options", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefConfirmedBase, null, "min_value", Map.of()
                )).isTrue();
                assertThat(DependencyPredicates.areFieldDependenciesReady(
                        ctx, vdefConfirmedBase, null, "max_value", Map.of()
                )).isTrue();
                return null;
            });
        }
    }

    @Test
    void ultimateListItemElementTypeAndParamBindingLayer3ReuseInstRuntimeServiceAcrossAllFourKinds()
            throws Exception {
        String textRefConsumerV1 = """
                {
                  "identifier": "def/dep/text_ref_consumer",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "文本按引用消费子项",
                  "params": [
                    { "identifier": "pool", "name": "文本候选池", "quantity": "列表", "type": "def/core/text" }
                  ],
                  "sentence": "[选定文本：{picked} | 未选定文本]。",
                  "fields": [
                    {
                      "identifier": "picked",
                      "name": "选定文本",
                      "quantity": "可选",
                      "ref_target": "$pool",
                      "description": "从文本候选池按引用选择"
                    }
                  ]
                }
                """;
        String numRefConsumerV1 = """
                {
                  "identifier": "def/dep/num_ref_consumer",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "数值按引用消费子项",
                  "params": [
                    { "identifier": "pool", "name": "数值候选池", "quantity": "列表", "type": "def/core/number" }
                  ],
                  "sentence": "[选定数值：{picked} | 未选定数值]。",
                  "fields": [
                    {
                      "identifier": "picked",
                      "name": "选定数值",
                      "quantity": "可选",
                      "ref_target": "$pool",
                      "description": "从数值候选池按引用选择"
                    }
                  ]
                }
                """;
        String listTypeHostV1 = """
                {
                  "identifier": "def/dep/list_type_host",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "列表元素类型解析测试宿主",
                  "sentence": "[标签：{tags} | 无标签][，数值：{nums} | ，无数值][，成员：{members} | ，无成员]，定义盒：{holder}[，动态项：{dyn_opts} | ，无动态项][，引用动态项：{ref_dyn_opts} | ，无引用动态项][，成员消费：{c_member} | ，无成员消费][，文本消费：{c_text} | ，无文本消费][，数值消费：{c_num} | ，无数值消费]。",
                  "fields": [
                    {
                      "identifier": "tags",
                      "name": "标签列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "def/core/text",
                      "description": "内置文本列表"
                    },
                    {
                      "identifier": "nums",
                      "name": "数值列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "def/core/number",
                      "description": "内置数值列表"
                    },
                    {
                      "identifier": "members",
                      "name": "成员列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "def/dep/member@1",
                      "description": "复合成员列表"
                    },
                    {
                      "identifier": "holder",
                      "name": "定义盒",
                      "quantity": "必填",
                      "type": "def/dep/dyn_holder@1",
                      "description": "持有 value_type_def 的复合字段"
                    },
                    {
                      "identifier": "dyn_opts",
                      "name": "动态值列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "{holder.vdef}",
                      "description": "沿 S16 路径解析元素类型的动态值列表"
                    },
                    {
                      "identifier": "ref_dyn_opts",
                      "name": "引用动态值列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "ref_target": "dyn_opts",
                      "description": "指向动态值列表项的引用列表"
                    },
                    {
                      "identifier": "c_member",
                      "name": "成员消费",
                      "quantity": "可选",
                      "type": "def/dep/ref_consumer@1",
                      "arguments": [
                        { "param": "pool", "value": "{members}" }
                      ]
                    },
                    {
                      "identifier": "c_text",
                      "name": "文本消费",
                      "quantity": "可选",
                      "type": "def/dep/text_ref_consumer@1",
                      "arguments": [
                        { "param": "pool", "value": "{tags}" }
                      ]
                    },
                    {
                      "identifier": "c_num",
                      "name": "数值消费",
                      "quantity": "可选",
                      "type": "def/dep/num_ref_consumer@1",
                      "arguments": [
                        { "param": "pool", "value": "{nums}" }
                      ]
                    }
                  ]
                }
                """;

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            RunStateSeeder.seed(
                    ds,
                    MAPPER.readTree("""
                            {
                              "finalized": [%s, %s, %s, %s, %s, %s]
                            }
                            """.formatted(
                            DEP_MEMBER_V1,
                            DEP_REF_CONSUMER_V1,
                            textRefConsumerV1,
                            numRefConsumerV1,
                            DEP_DYN_HOLDER_V1,
                            listTypeHostV1
                    )),
                    true,
                    RunCapabilities.START_SKELETON
            );

            LinkRuntimeService linkService = new LinkRuntimeService(ds);
            PrepareExecutionResult prep = linkService.prepareExecution("s1", "def/dep/list_type_host@1");
            PlanSnapshotIndex planIndex = PlanSnapshotIndex.fromPlan(prep.plan());
            TypePlanEntry textConsumerTp = planIndex.typePlan("def/dep/text_ref_consumer@1");
            TypePlanEntry numConsumerTp = planIndex.typePlan("def/dep/num_ref_consumer@1");
            TypePlanEntry memberConsumerTp = planIndex.typePlan("def/dep/ref_consumer@1");
            assertThat(textConsumerTp).isNotNull();
            assertThat(numConsumerTp).isNotNull();
            assertThat(memberConsumerTp).isNotNull();

            SrcRuntimeService srcService = new SrcRuntimeService(ds);
            InstRuntimeService instService = new InstRuntimeService(ds);
            ProbRuntimeService probService = new ProbRuntimeService(ds);

            JdbcTransactions.executeAndRollback(ds, conn -> {
                long execRowId = LinkRuntimeService.findExecutionRowIdByIdent(conn, "r01");
                LinkRuntimeService.lockExecutionMetadataById(conn, execRowId);
                srcService.registerDocOnConnection(conn, execRowId, "r01", "原始数据", "列表元素类型统一解析测试素材", null);
                var runningExec = LinkRuntimeService.markExecutionRunningOnConnection(conn, execRowId, "r01");
                instService.createRootOnConnection(conn, execRowId, "r01", List.of("src/d1"));

                ExecutionScheduleContext ctx = new ExecutionScheduleContext(
                        conn, execRowId, runningExec, planIndex, srcService, instService, probService
                );
                CompositeTypeDef textConsumerDef = ctx.requireCompositeTypeDef("def/dep/text_ref_consumer@1");
                CompositeTypeDef numConsumerDef = ctx.requireCompositeTypeDef("def/dep/num_ref_consumer@1");
                CompositeTypeDef memberConsumerDef = ctx.requireCompositeTypeDef("def/dep/ref_consumer@1");

                // 1. 落地内置值类型列表 tags（def/core/text）
                InstanceSnapshot afterTags = ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "tags",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(new ExtractionInput(
                                ValueKind.LITERAL,
                                "核心标签",
                                null,
                                null,
                                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of("src/d1")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ))
                ));
                String tagItemId = findFieldStateInSnapshot(afterTags, "tags").items().get(0).itemId();

                // 2. 落地复合列表 members（def/dep/member@1）
                InstanceSnapshot m1 = ctx.createChildOnConnection(
                        "r01", "members", 1, "def/dep/member@1", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "members",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(compositeItem(m1.instanceId(), "src/d1"))
                ));

                // 3. 创建 holder -> value_type_def，将 base 设为 def/core/text 并落地 options（{base} 列表字段）
                InstanceSnapshot holderInst = ctx.createChildOnConnection(
                        "r01", "holder", null, "def/dep/dyn_holder@1", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "holder",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        compositeItem(holderInst.instanceId(), "src/d1"),
                        false,
                        null
                ));
                InstanceSnapshot vdefInst = ctx.createChildOnConnection(
                        holderInst.instanceId(), "vdef", null, "def/core/value_type_def", List.of("src/d1")
                );
                ctx.putFieldOnConnection(new PutFieldInput(
                        holderInst.instanceId(),
                        "vdef",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        true,
                        new ExtractionInput(
                                ValueKind.DEF_DATA,
                                null,
                                vdefInst.instanceId(),
                                null,
                                new SourceInput(ValueSourceKind.DEFINITION, null, List.of("src/d1")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ),
                        false,
                        null
                ));
                confirmLiteralField(ctx, vdefInst.instanceId(), "base", "def/core/text", ValueSourceKind.DEFINITION);
                InstanceSnapshot vdefAfterOptions = ctx.putFieldOnConnection(new PutFieldInput(
                        vdefInst.instanceId(),
                        "options",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(
                                new ExtractionInput(
                                        ValueKind.LITERAL,
                                        "高",
                                        null,
                                        null,
                                        new SourceInput(ValueSourceKind.DEFINITION, null, List.of("src/d1")),
                                        FieldStatus.CONFIRMED,
                                        null,
                                        null
                                ),
                                new ExtractionInput(
                                        ValueKind.LITERAL,
                                        "低",
                                        null,
                                        null,
                                        new SourceInput(ValueSourceKind.DEFINITION, null, List.of("src/d1")),
                                        FieldStatus.CONFIRMED,
                                        null,
                                        null
                                )
                        )
                ));
                String vdefOpt1Id = findFieldStateInSnapshot(vdefAfterOptions, "options").items().get(0).itemId();
                String vdefOpt2Id = findFieldStateInSnapshot(vdefAfterOptions, "options").items().get(1).itemId();

                // 4. 落地沿 S16 路径 {holder.vdef} 定义的动态值类型列表 dyn_opts 及指向它的引用列表 ref_dyn_opts
                InstanceSnapshot afterDynOpts = ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "dyn_opts",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(new ExtractionInput(
                                ValueKind.LITERAL,
                                "高",
                                null,
                                null,
                                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of("src/d1")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ))
                ));
                String dynOpt1Id = findFieldStateInSnapshot(afterDynOpts, "dyn_opts").items().get(0).itemId();

                InstanceSnapshot afterRefDynOpts = ctx.putFieldOnConnection(new PutFieldInput(
                        "r01",
                        "ref_dyn_opts",
                        FieldStatus.CONFIRMED,
                        null,
                        null,
                        false,
                        null,
                        true,
                        List.of(new ExtractionInput(
                                ValueKind.REF,
                                null,
                                null,
                                dynOpt1Id,
                                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of("src/d1")),
                                FieldStatus.CONFIRMED,
                                null,
                                null
                        ))
                ));
                String refDynOpt1Id = findFieldStateInSnapshot(afterRefDynOpts, "ref_dyn_opts").items().get(0).itemId();

                // (a) 按引用列表参数（类型 def/core/text）绑定到 value_type_def 中 base 为 def/core/text 的 options 列表项，成功
                assertThat(ctx.resolveUltimateActiveListItemType(vdefOpt1Id)).isEqualTo("def/core/text");
                assertThat(ctx.resolveUltimateActiveListItemType(vdefOpt2Id)).isEqualTo("def/core/text");
                Map<String, BoundParam> boundOptionsToText = DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        textConsumerDef,
                        textConsumerTp,
                        buildRefListParamObject("pool", vdefOpt1Id, vdefOpt2Id)
                );
                assertThat(boundOptionsToText).containsKey("pool");
                assertThat(boundOptionsToText.get("pool").passingMode()).isEqualTo(BoundParam.PASSING_BY_REF);
                assertThat(boundOptionsToText.get("pool").type()).isEqualTo("def/core/text");
                assertThat(boundOptionsToText.get("pool").itemIds()).containsExactly(vdefOpt1Id, vdefOpt2Id);

                // (b) 同一 {base} 列表项绑定到类型为 def/core/number 的按引用参数，报参数绑定失败（PARAM_BINDING_INVALID）
                assertThatThrownBy(() -> DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        numConsumerDef,
                        numConsumerTp,
                        buildRefListParamObject("pool", vdefOpt1Id)
                ))
                        .isInstanceOf(ParamBindingException.class);

                // (c) 内置类型列表项与复合列表项的元素类型按原样返回，且参数绑定正反例一致
                assertThat(ctx.resolveUltimateActiveListItemType(tagItemId)).isEqualTo("def/core/text");
                assertThat(ctx.resolveUltimateActiveListItemType(m1.instanceId())).isEqualTo("def/dep/member@1");

                Map<String, BoundParam> boundBuiltinText = DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        textConsumerDef,
                        textConsumerTp,
                        buildRefListParamObject("pool", tagItemId)
                );
                assertThat(boundBuiltinText.get("pool").itemIds()).containsExactly(tagItemId);
                assertThatThrownBy(() -> DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        numConsumerDef,
                        numConsumerTp,
                        buildRefListParamObject("pool", tagItemId)
                ))
                        .isInstanceOf(ParamBindingException.class);

                Map<String, BoundParam> boundCompositeMember = DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        memberConsumerDef,
                        memberConsumerTp,
                        buildRefListParamObject("pool", m1.instanceId())
                );
                assertThat(boundCompositeMember.get("pool").itemIds()).containsExactly(m1.instanceId());
                assertThatThrownBy(() -> DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        textConsumerDef,
                        textConsumerTp,
                        buildRefListParamObject("pool", m1.instanceId())
                ))
                        .isInstanceOf(ParamBindingException.class);

                // (d) 动态值类型 {…} 列表项（及链式引用它的列表项）沿 S16 路径解析出 value_type_def 的 base，绑定行为一致
                assertThat(ctx.resolveUltimateActiveListItemType(dynOpt1Id)).isEqualTo("def/core/text");
                assertThat(ctx.resolveUltimateActiveListItemType(refDynOpt1Id)).isEqualTo("def/core/text");
                Map<String, BoundParam> boundDynToText = DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        textConsumerDef,
                        textConsumerTp,
                        buildRefListParamObject("pool", dynOpt1Id, refDynOpt1Id)
                );
                assertThat(boundDynToText.get("pool").itemIds()).containsExactly(dynOpt1Id, refDynOpt1Id);
                assertThatThrownBy(() -> DependencyPredicates.validateAndBindParamsLayer3(
                        ctx,
                        numConsumerDef,
                        numConsumerTp,
                        buildRefListParamObject("pool", dynOpt1Id)
                ))
                        .isInstanceOf(ParamBindingException.class);

                // 非列表项复合实例、不存在标识与 null 输入均返回 null
                assertThat(ctx.resolveUltimateActiveListItemType("r01")).isNull();
                assertThat(ctx.resolveUltimateActiveListItemType("r999")).isNull();
                assertThat(ctx.resolveUltimateActiveListItemType(null)).isNull();
                return null;
            });
        }
    }

    private static FieldStateSnapshot findFieldStateInSnapshot(
            InstanceSnapshot snapshot,
            String fieldIdent
    ) {
        for (FieldStateSnapshot f : snapshot.fields()) {
            if (f.field().equals(fieldIdent)) {
                return f;
            }
        }
        throw new IllegalArgumentException("未找到字段快照: " + fieldIdent);
    }

    private static ObjectNode buildRefListParamObject(String paramIdent, String... itemIds) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode pNode = root.putObject(paramIdent);
        pNode.put("kind", "ref_list");
        ArrayNode arr = pNode.putArray("item_ids");
        for (String id : itemIds) {
            arr.add(id);
        }
        return root;
    }

    // =========================================================================
    // 7. 骨架完成判定未结问题/接替豁免（SKELETON_FIXED）与宿主实例素材为空防线测试
    // =========================================================================

    @Test
    void resumeSkeletonKeepsExecutionRunningWhenAllInstancesCompleteButUnresolvedProblemRemains() throws Exception {
        ObjectNode req = loadTcRunExecCaseInputCopy("TC-RUN-EXEC-019");
        rewriteTc019P1AsUnresolvedHandedToUser((ObjectNode) req.path("state").path("problems").get(0));

        CapabilityRegistry reg = DefaultCapabilities.registry();
        CallContext ctx = reg.newCallContext();
        JsonNode resp = ctx.call(RunCapabilities.RESUME_SKELETON, req);

        assertThat(resp.has("ok")).as("返回必须为 ok: " + resp).isTrue();
        JsonNode ok = resp.get("ok");
        JsonNode instances = ok.get("instances");
        assertThat(instances).hasSize(3);
        for (JsonNode inst : instances) {
            assertThat(inst.path("status").asText())
                    .as("实例 " + inst.path("instance_id").asText() + " 应为已完成")
                    .isEqualTo("已完成");
        }
        JsonNode exec = ok.get("execution");
        assertThat(exec.path("status").asText()).isEqualTo("执行中");
        assertThat(exec.has("outcome")).isFalse();
        assertThat(RunCapabilities.verifyPostState(
                RunCapabilities.RESUME_SKELETON,
                req,
                resp,
                ctx.attachments()
        )).isEmpty();
    }

    @Test
    void resumeSkeletonCompletesExecutionWhenUnresolvedProblemIsSupersededByResolvedSuccessor() throws Exception {
        ObjectNode req = loadTcRunExecCaseInputCopy("TC-RUN-EXEC-019");
        ArrayNode problems = (ArrayNode) req.path("state").get("problems");
        ObjectNode origP1 = ((ObjectNode) problems.get(0)).deepCopy();

        rewriteTc019P1AsUnresolvedHandedToUser((ObjectNode) problems.get(0));

        ObjectNode p2 = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> prop : origP1.properties()) {
            String key = prop.getKey();
            if ("problem_id".equals(key)) {
                p2.put("problem_id", "p2");
            } else if ("steps".equals(key)) {
                p2.put("cause_problem_id", "p1");
                p2.set("steps", prop.getValue().deepCopy());
            } else if ("outcome".equals(key)) {
                p2.put("outcome", "已解决（用户补充）");
            } else {
                p2.set(key, prop.getValue().deepCopy());
            }
        }
        problems.add(p2);

        CapabilityRegistry reg = DefaultCapabilities.registry();
        CallContext ctx = reg.newCallContext();
        JsonNode resp = ctx.call(RunCapabilities.RESUME_SKELETON, req);

        assertThat(resp.has("ok")).as("返回必须为 ok: " + resp).isTrue();
        JsonNode ok = resp.get("ok");
        JsonNode instances = ok.get("instances");
        assertThat(instances).hasSize(3);
        for (JsonNode inst : instances) {
            assertThat(inst.path("status").asText())
                    .as("实例 " + inst.path("instance_id").asText() + " 应为已完成")
                    .isEqualTo("已完成");
        }
        JsonNode exec = ok.get("execution");
        assertThat(exec.path("status").asText()).isEqualTo("已结束");
        assertThat(exec.path("outcome").asText()).isEqualTo("完成");
        assertThat(RunCapabilities.verifyPostState(
                RunCapabilities.RESUME_SKELETON,
                req,
                resp,
                ctx.attachments()
        )).isEmpty();
    }

    @Test
    void resumeSkeletonRejectsEmptyHostInstanceMaterialsWithStepScriptInvalidAndExactRollback() throws Exception {
        ObjectNode req = loadTcRunExecCaseInputCopy("TC-RUN-EXEC-019");
        for (JsonNode instNode : req.path("state").path("instances")) {
            ((ObjectNode) instNode).remove("materials");
        }

        CapabilityRegistry reg = DefaultCapabilities.registry();
        CallContext ctx = reg.newCallContext();
        JsonNode resp = ctx.call(RunCapabilities.RESUME_SKELETON, req);

        assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"STEP_SCRIPT_INVALID\"}"));
        JsonNode states = ctx.attachments().get(RunCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        JsonNode before = states.get("before");
        JsonNode after = states.get("after");
        assertThat(after).isEqualTo(before);
        assertThat(CanonicalJsonPrinter.printJsonNode(after))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));
        assertThat(RunCapabilities.verifyPostState(
                RunCapabilities.RESUME_SKELETON,
                req,
                resp,
                ctx.attachments()
        )).isEmpty();
    }

    private static ObjectNode loadTcRunExecCaseInputCopy(String caseId) throws Exception {
        CaseGroupFile group;
        try (InputStream in = RunRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-EXEC.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-RUN-EXEC.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        for (CaseGroupFile.CaseItem item : group.cases()) {
            if (caseId.equals(item.id())) {
                return ((ObjectNode) item.input()).deepCopy();
            }
        }
        throw new IllegalArgumentException("未在 TC-RUN-EXEC.json 中找到用例: " + caseId);
    }

    private static void rewriteTc019P1AsUnresolvedHandedToUser(ObjectNode p1) {
        p1.remove("outcome");
        ArrayNode steps = MAPPER.createArrayNode();
        steps.add(MAPPER.createObjectNode()
                .put("action", "交给用户")
                .put("result", "转交用户"));
        p1.set("steps", steps);
        p1.put("hand_to", "用户");
    }

    // =========================================================================
    // 内部测试辅助结构与方法
    // =========================================================================

    private record ExecutedBaseline(
            String capability,
            ObjectNode input,
            ObjectNode response,
            ObjectNode before,
            ObjectNode after
    ) {
    }

    private static final class MutableVerificationCopy {
        final String capability;
        final ObjectNode input;
        final ObjectNode response;
        final ObjectNode before;
        final ObjectNode after;

        MutableVerificationCopy(ExecutedBaseline base) {
            this.capability = base.capability;
            this.input = base.input.deepCopy();
            this.response = base.response.deepCopy();
            this.before = base.before.deepCopy();
            this.after = base.after.deepCopy();
        }
    }

    private static ExecutedBaseline executeBaseline(CapabilityRegistry reg, CaseGroupFile.CaseItem item) {
        assertThat(item).isNotNull();
        CallContext ctx = reg.newCallContext();
        JsonNode resp = ctx.call(item.capability(), item.input());
        Optional<PostStateMismatch> baselineCheck = RunCapabilities.verifyPostState(
                item.capability(),
                item.input(),
                resp,
                ctx.attachments()
        );
        assertThat(baselineCheck)
                .as("基线用例 " + item.id() + " 自身必须通过 verifyPostState")
                .isEmpty();
        JsonNode states = ctx.attachments().get(RunCapabilities.STATE_ATTACHMENT);
        return new ExecutedBaseline(
                item.capability(),
                (ObjectNode) item.input().deepCopy(),
                (ObjectNode) resp.deepCopy(),
                (ObjectNode) states.get("before").deepCopy(),
                (ObjectNode) states.get("after").deepCopy()
        );
    }

    private static ExecutedBaseline buildResumeBaselineWithExistingProblemAndVoided(CapabilityRegistry reg)
            throws Exception {
        ObjectNode plan;
        try (H2SandboxDatabase sb = H2SandboxDatabase.open(true)) {
            RunStateSeeder.seed(
                    sb.dataSource(),
                    MAPPER.readTree("{\"finalized\": [" + ROLLBACK_LEAF_V1 + "]}"),
                    true,
                    RunCapabilities.START_SKELETON
            );
            plan = new LinkRuntimeService(sb.dataSource()).prepareExecution("s1", "def/runtest/leaf@1").plan();
        }
        ObjectNode req = (ObjectNode) MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [%s],
                    "allocated_ids": ["r01", "r02"],
                    "executions": [
                      {
                        "execution_id": "r01",
                        "stage": "s1",
                        "entry_type": "def/runtest/leaf@1",
                        "status": "执行中",
                        "plan": %s
                      }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "预置问题与作废实例基线原文" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/runtest/leaf@1",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          { "field": "label", "status": "待引导" },
                          { "field": "memo", "status": "待处理" }
                        ]
                      },
                      {
                        "instance_id": "r02",
                        "execution_id": "r01",
                        "type": "def/runtest/leaf@1",
                        "parent_instance_id": "r01",
                        "parent_field": "label",
                        "voided": true,
                        "void_reason": "历史作废节点"
                      }
                    ],
                    "problems": [
                      {
                        "problem_id": "p1",
                        "execution_id": "r01",
                        "kind": "不清楚",
                        "position": "inst/s1[r01]/label",
                        "found_at": { "kind": "核验", "name": "抽取查找" },
                        "judgment": { "kind": "判断", "conclusion": "不通过", "reason": "初始未明理由" },
                        "steps": [
                          { "action": "交给用户", "result": "骨架步骤脚本标记未解决并交出" }
                        ],
                        "hand_to": "用户"
                      }
                    ]
                  },
                  "execution_id": "r01",
                  "step_script": {
                    "format": "baton-step-script/1",
                    "steps": [
                      { "match": { "field": "memo" }, "action": "confirm_literal", "value": "续跑确认备注" }
                    ]
                  }
                }
                """.formatted(ROLLBACK_LEAF_V1, CanonicalJsonPrinter.printJsonNode(plan)));
        // 修正 r02 为合法历史已作废旧根实例（parent_instance_id 省略），使其通过 InstStateSeeder 的字段类别校验
        ObjectNode r02Node = (ObjectNode) req.path("state").path("instances").get(1);
        r02Node.remove("parent_instance_id");
        r02Node.remove("parent_field");

        CallContext ctx = reg.newCallContext();
        JsonNode resp = ctx.call(RunCapabilities.RESUME_SKELETON, req);
        assertThat(resp.has("ok")).as("预置问题与作废实例基线必须成功返回 ok: " + resp).isTrue();
        assertThat(RunCapabilities.verifyPostState(
                RunCapabilities.RESUME_SKELETON, req, resp, ctx.attachments()
        )).isEmpty();
        JsonNode states = ctx.attachments().get(RunCapabilities.STATE_ATTACHMENT);
        return new ExecutedBaseline(
                RunCapabilities.RESUME_SKELETON,
                req,
                (ObjectNode) resp.deepCopy(),
                (ObjectNode) states.get("before").deepCopy(),
                (ObjectNode) states.get("after").deepCopy()
        );
    }

    private static void assertTamperDetected(
            ExecutedBaseline baseline,
            String expectedSummarySubstring,
            Consumer<MutableVerificationCopy> mutator
    ) {
        MutableVerificationCopy copy = new MutableVerificationCopy(baseline);
        mutator.accept(copy);
        Optional<PostStateMismatch> mismatch = RunCapabilities.verifyPostState(
                copy.capability,
                copy.input,
                copy.response,
                copy.before,
                copy.after
        );
        assertThat(mismatch)
                .as("单点篡改必须被 RunCapabilities.verifyPostState 检出（期望命中: " + expectedSummarySubstring + "）")
                .isPresent();
        assertThat(mismatch.get().summary())
                .as("检出原因必须精确命中目标不变量: " + expectedSummarySubstring)
                .contains(expectedSummarySubstring);
    }

    private static ObjectNode findInstanceInArray(ArrayNode instances, String instanceId) {
        for (JsonNode n : instances) {
            if (instanceId.equals(n.path("instance_id").asText())) {
                return (ObjectNode) n;
            }
        }
        throw new IllegalArgumentException("未找到实例: " + instanceId);
    }

    private static ObjectNode findFieldInInst(ObjectNode inst, String fieldName) {
        for (JsonNode f : inst.get("fields")) {
            if (fieldName.equals(f.path("field").asText())) {
                return (ObjectNode) f;
            }
        }
        throw new IllegalArgumentException("实例 " + inst.path("instance_id").asText() + " 中未找到字段: " + fieldName);
    }

    private static void replaceCompletedOrProcessingWithVoidedInPlace(ObjectNode inst) {
        ObjectNode rebuilt = MAPPER.createObjectNode();
        for (String key : List.of(
                "instance_id", "execution_id", "position", "node_kind", "type_kind", "type",
                "parent_instance_id", "parent_field", "item_seq", "status"
        )) {
            if (inst.has(key)) {
                rebuilt.set(key, inst.get(key));
            }
        }
        rebuilt.put("voided", true);
        rebuilt.put("void_reason", "测试隔离作废");
        rebuilt.set("materials", inst.get("materials"));
        rebuilt.set("fields", inst.get("fields"));
        inst.removeAll();
        inst.setAll(rebuilt);
    }

    private static void setExecutionEndedCompletedInCanonicalOrder(ObjectNode ex) {
        boolean hasPlan = ex.has("plan");
        JsonNode planNode = ex.get("plan");
        ObjectNode rebuilt = MAPPER.createObjectNode();
        rebuilt.put("execution_id", ex.get("execution_id").textValue());
        rebuilt.put("root_instance_id", ex.get("root_instance_id").textValue());
        rebuilt.put("stage", ex.get("stage").textValue());
        rebuilt.put("entry_type", ex.get("entry_type").textValue());
        rebuilt.put("status", "已结束");
        rebuilt.put("outcome", "完成");
        if (ex.has("superseded_by")) {
            rebuilt.set("superseded_by", ex.get("superseded_by"));
        }
        if (hasPlan) {
            rebuilt.set("plan", planNode);
        }
        ex.removeAll();
        ex.setAll(rebuilt);
    }

    private static ExtractionInput compositeItem(String childId, String matPos) {
        return new ExtractionInput(
                ValueKind.COMPOSITE,
                null,
                childId,
                null,
                new SourceInput(ValueSourceKind.ORIGINAL, null, List.of(matPos)),
                FieldStatus.CONFIRMED,
                null,
                null
        );
    }

    private static void confirmLiteralField(
            ExecutionScheduleContext ctx,
            String instanceId,
            String fieldIdent,
            String literalValue,
            ValueSourceKind srcKind
    ) {
        ctx.putFieldOnConnection(new PutFieldInput(
                instanceId,
                fieldIdent,
                FieldStatus.CONFIRMED,
                null,
                null,
                true,
                new ExtractionInput(
                        ValueKind.LITERAL,
                        literalValue,
                        null,
                        null,
                        new SourceInput(srcKind, null, List.of("src/d1")),
                        FieldStatus.CONFIRMED,
                        null,
                        null
                ),
                false,
                null
        ));
    }

    private static void confirmEmptyOptionalField(
            ExecutionScheduleContext ctx,
            String instanceId,
            String fieldIdent
    ) {
        ctx.putFieldOnConnection(new PutFieldInput(
                instanceId,
                fieldIdent,
                FieldStatus.CONFIRMED,
                null,
                null,
                false,
                null,
                false,
                null
        ));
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
}
