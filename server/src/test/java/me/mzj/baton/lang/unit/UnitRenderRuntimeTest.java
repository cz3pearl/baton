package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.DependencyTreeResolver;
import me.mzj.baton.lang.link.LinkCheckResult;
import me.mzj.baton.lang.link.LinkProblem;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.run.state.RunStateExporter;
import me.mzj.baton.lang.run.state.RunStateSeeder;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.7（子目标 2/3）{@code unit.render} H2 全量封板用例、第 A 级前置状态隔离、第 0–3 层反例优先级、
 * 无 {@code run_plan} / 跨分支 {@code L2} 独立性、{@code value_type_def#base} 防环与 {@link UnitStateExpectation}
 * 单点篡改负向证明力矩阵单元测试。
 */
class UnitRenderRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<UnitErrorCode> EXPECTED_RENDER_WHITELIST = EnumSet.of(
            UnitErrorCode.FORMAT_STRUCTURE_INVALID,
            UnitErrorCode.FORMAT_KEY_UNKNOWN,
            UnitErrorCode.FORMAT_KEY_MISSING,
            UnitErrorCode.INSTANCE_ID_INVALID,
            UnitErrorCode.INSTANCE_NOT_FOUND
    );

    // =========================================================================
    // 1. TC-RENDER.json 全量 37 条封板用例与逐字节键序、第 A 级 6 键附件核对
    // =========================================================================

    @Test
    void tcRenderAll37CasesPassWithExactCanonicalKeyOrderAndLevelASixKeyStateConservation() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitRenderRuntimeTest.class.getResourceAsStream("/lang/TC-RENDER.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RENDER");
        assertThat(group.cases()).hasSize(37);

        CapabilityRegistry registry = DefaultCapabilities.registry();
        CaseRunner runner = new CaseRunner(registry);
        int okCount = 0;
        int errorCount = 0;

        for (CaseGroupFile.CaseItem item : group.cases()) {
            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " 失败: " + result.failureReason())
                    .isTrue();
            if (item.expect().has("ok")) {
                okCount++;
            } else {
                errorCount++;
            }
            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出规范 JSON 须与 expect 逐字节相等")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            CallContext ctx = registry.newCallContext();
            JsonNode directActual = ctx.call(item.capability(), item.input());
            assertThat(CanonicalJsonPrinter.printJsonNode(directActual))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            JsonNode stateAttachment = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(stateAttachment).as("用例 " + item.id() + " 必须挂载 unit.state 附件").isNotNull();
            JsonNode before = stateAttachment.get("before");
            JsonNode after = stateAttachment.get("after");
            assertThat(RunStateExpectation.actualFieldNames(before))
                    .isEqualTo(UnitStateExpectation.LEVEL_A_TOP_STATE_KEYS);
            assertThat(RunStateExpectation.actualFieldNames(after))
                    .isEqualTo(UnitStateExpectation.LEVEL_A_TOP_STATE_KEYS);
            assertThat(CanonicalJsonPrinter.printJsonNode(after))
                    .as("用例 " + item.id() + " 执行前后第 A 级 6 键快照须逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(before));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.RENDER)
                    .verify(item.input(), directActual, ctx.attachments())).isEmpty();
        }

        assertThat(okCount).isEqualTo(29);
        assertThat(errorCount).isEqualTo(8);
    }

    // =========================================================================
    // 2. UnitErrorCode 5 项白名单双向守卫测试
    // =========================================================================

    @Test
    void unitErrorCodeWhitelistForRenderContainsExactFiveCodesAndRejectsRemainingTwentyAndNull() {
        Set<UnitErrorCode> allowed = UnitErrorCode.allowedForCapability(UnitErrorCode.CAP_RENDER);
        assertThat(allowed).hasSize(5).isEqualTo(EXPECTED_RENDER_WHITELIST);
        assertThat(UnitErrorCode.values()).hasSize(30);

        int allowedChecked = 0;
        int forbiddenChecked = 0;
        for (UnitErrorCode code : UnitErrorCode.values()) {
            if (EXPECTED_RENDER_WHITELIST.contains(code)) {
                assertThat(UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RENDER, code)).isSameAs(code);
                allowedChecked++;
            } else {
                assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RENDER, code))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(UnitErrorCode.CAP_RENDER)
                        .hasMessageContaining(code.name());
                forbiddenChecked++;
            }
        }
        assertThat(allowedChecked).isEqualTo(5);
        assertThat(forbiddenChecked).isEqualTo(25);

        assertThatThrownBy(() -> UnitErrorCode.requireAllowed(UnitErrorCode.CAP_RENDER, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(UnitErrorCode.CAP_RENDER);
    }

    // =========================================================================
    // 3. 第 0–3 层边界、单点反例与多错优先级矩阵（非空第 A 级库零副作用核对）
    // =========================================================================

    @Test
    void layersZeroToThreeNegativeBoundariesAndErrorPrioritiesPreserveNonEmptyLevelAStateByteForByte()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        PostStateVerifier verifier = UnitStateExpectation.forCapability(UnitCapabilities.RENDER);
        String emptyCanonical = CanonicalJsonPrinter.printJsonNode(RunStateExporter.emptyState());

        // 3.1 第 0 层：顶层非 JSON 对象（Java null、JSON null、[]、"r01"、42、true）挂第 A 级 6 键空快照
        List<JsonNode> nonObjectInputs = new ArrayList<>();
        nonObjectInputs.add(null);
        nonObjectInputs.add(NF.nullNode());
        nonObjectInputs.add(NF.arrayNode());
        nonObjectInputs.add(NF.textNode("r01"));
        nonObjectInputs.add(NF.numberNode(42));
        nonObjectInputs.add(NF.booleanNode(true));

        for (JsonNode badInput : nonObjectInputs) {
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.RENDER, badInput);
            assertErrorCodeAndLevelAConservation(
                    verifier,
                    badInput,
                    resp,
                    ctx,
                    UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                    true,
                    emptyCanonical
            );
        }

        // 无 state 空对象 {} -> 第 1 层 ① FORMAT_STRUCTURE_INVALID
        ObjectNode emptyObj = NF.objectNode();
        CallContext emptyCtx = registry.newCallContext();
        JsonNode emptyResp = emptyCtx.call(UnitCapabilities.RENDER, emptyObj);
        assertErrorCodeAndLevelAConservation(
                verifier,
                emptyObj,
                emptyResp,
                emptyCtx,
                UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                true,
                emptyCanonical
        );

        // 在非空第 A 级 H2 库上直接调 UnitRuntimeService.renderFromJson，验证第 0/1 层异常零写库副作用
        ObjectNode richState = buildRichNonEmptyLevelAState();
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            RunStateSeeder.seed(ds, richState, true, UnitCapabilities.RENDER);
            String seededCanonical = CanonicalJsonPrinter.printJsonNode(RunStateExporter.read(ds));
            UnitRuntimeService service = new UnitRuntimeService(ds);

            for (JsonNode badRaw : List.of(
                    NF.nullNode(),
                    NF.arrayNode(),
                    NF.textNode("r01"),
                    NF.numberNode(42),
                    NF.booleanNode(true),
                    NF.objectNode()
            )) {
                assertThatThrownBy(() -> service.renderFromJson(badRaw, false))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.FORMAT_STRUCTURE_INVALID));
                assertThat(CanonicalJsonPrinter.printJsonNode(RunStateExporter.read(ds)))
                        .isEqualTo(seededCanonical);
            }
        }

        // 3.2 第 1 层（带非空第 A 级 6 切片 state）
        Map<String, ObjectNode> layer1StructureInvalid = new LinkedHashMap<>();
        layer1StructureInvalid.put("instance_id=null", reqWithState(richState, b -> b.putNull("instance_id")));
        layer1StructureInvalid.put("instance_id={}", reqWithState(richState, b -> b.putObject("instance_id")));
        layer1StructureInvalid.put("instance_id=[]", reqWithState(richState, b -> b.putArray("instance_id")));
        layer1StructureInvalid.put(
                "extra=null 优先于 FORMAT_KEY_UNKNOWN",
                reqWithState(richState, b -> {
                    b.put("instance_id", "r01");
                    b.putNull("extra");
                })
        );
        layer1StructureInvalid.put(
                "extra={} 优先于 FORMAT_KEY_UNKNOWN",
                reqWithState(richState, b -> {
                    b.put("instance_id", "r01");
                    b.putObject("extra");
                })
        );
        layer1StructureInvalid.put(
                "extra=[] 优先于 FORMAT_KEY_UNKNOWN",
                reqWithState(richState, b -> {
                    b.put("instance_id", "r01");
                    b.putArray("extra");
                })
        );
        for (Map.Entry<String, ObjectNode> entry : layer1StructureInvalid.entrySet()) {
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.RENDER, entry.getValue());
            assertErrorCodeAndLevelAConservation(
                    verifier,
                    entry.getValue(),
                    resp,
                    ctx,
                    UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                    false,
                    null
            );
        }

        // 第 1 层 ② FORMAT_KEY_UNKNOWN 优先于第 2 层 INSTANCE_ID_INVALID 及第 1 层 ③ FORMAT_KEY_MISSING
        ObjectNode unknownOverBadId = reqWithState(richState, b -> {
            b.put("instance_id", "BAD!");
            b.put("extra", 1);
        });
        CallContext uCtx1 = registry.newCallContext();
        assertErrorCodeAndLevelAConservation(
                verifier,
                unknownOverBadId,
                uCtx1.call(UnitCapabilities.RENDER, unknownOverBadId),
                uCtx1,
                UnitErrorCode.FORMAT_KEY_UNKNOWN,
                false,
                null
        );

        ObjectNode unknownOverMissing = reqWithState(richState, b -> b.put("extra", 1));
        CallContext uCtx2 = registry.newCallContext();
        assertErrorCodeAndLevelAConservation(
                verifier,
                unknownOverMissing,
                uCtx2.call(UnitCapabilities.RENDER, unknownOverMissing),
                uCtx2,
                UnitErrorCode.FORMAT_KEY_UNKNOWN,
                false,
                null
        );

        // 第 1 层 ③ 仅 {"state": {...}} 报 FORMAT_KEY_MISSING
        ObjectNode stateOnly = reqWithState(richState, b -> {
        });
        CallContext mCtx = registry.newCallContext();
        assertErrorCodeAndLevelAConservation(
                verifier,
                stateOnly,
                mCtx.call(UnitCapabilities.RENDER, stateOnly),
                mCtx,
                UnitErrorCode.FORMAT_KEY_MISSING,
                false,
                null
        );

        // 3.3 第 2 层：非字符串与词法非法 instance_id -> INSTANCE_ID_INVALID（优先于第 3 层不存在）
        List<JsonNode> invalidInstanceIdNodes = List.of(
                NF.textNode(""),
                NF.numberNode(0),
                NF.booleanNode(false),
                NF.arrayNode().add("r01"),
                NF.objectNode().put("id", "r01"),
                NF.textNode("R01"),
                NF.textNode("r_1"),
                NF.textNode("1abc")
        );
        for (JsonNode badIdNode : invalidInstanceIdNodes) {
            ObjectNode req = reqWithState(richState, b -> b.set("instance_id", badIdNode));
            CallContext ctx = registry.newCallContext();
            assertErrorCodeAndLevelAConservation(
                    verifier,
                    req,
                    ctx.call(UnitCapabilities.RENDER, req),
                    ctx,
                    UnitErrorCode.INSTANCE_ID_INVALID,
                    false,
                    null
            );
        }

        // 3.4 第 3 层：33 字符词法合法超长标识、不存在标识 r99、值列表叶子项 r02、引用列表叶子项 r03 -> INSTANCE_NOT_FOUND
        String overlong33 = "r" + "0".repeat(32);
        assertThat(overlong33).hasSize(33);
        for (String notFoundId : List.of(overlong33, "r99", "r02", "r03")) {
            ObjectNode req = reqWithState(richState, b -> b.put("instance_id", notFoundId));
            CallContext ctx = registry.newCallContext();
            assertErrorCodeAndLevelAConservation(
                    verifier,
                    req,
                    ctx.call(UnitCapabilities.RENDER, req),
                    ctx,
                    UnitErrorCode.INSTANCE_NOT_FOUND,
                    false,
                    null
            );
        }
    }

    // =========================================================================
    // 4. 第 A 级前置 state 隔离边界测试
    // =========================================================================

    @Test
    void levelAStateIsolationRejectsLevelBLevelCCorruptedUnknownNonObjectAndNonRunningExecInstances()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        ObjectNode validLevelAState = buildRichNonEmptyLevelAState();

        // 4.1 单点注入第 B 级、第 C 级、corrupted_finalized 与未知顶层键
        for (String forbiddenKey : List.of(
                "model_instances",
                "ai_cache",
                "ai_call_logs",
                "unassigned",
                "corrupted_finalized",
                "foo"
        )) {
            ObjectNode badState = validLevelAState.deepCopy();
            badState.putArray(forbiddenKey);
            ObjectNode req = NF.objectNode();
            req.set("state", badState);
            req.put("instance_id", "r01");

            assertStateRejectedInputException(registry, req, forbiddenKey);
        }

        // 4.2 state 为 null 或数组（非 JSON 对象）
        for (JsonNode nonObjectState : List.of(NF.nullNode(), NF.arrayNode())) {
            ObjectNode req = NF.objectNode();
            req.set("state", nonObjectState);
            req.put("instance_id", "r01");

            assertStateRejectedInputException(registry, req, "nonObjectState=" + nonObjectState);
        }

        // 4.3 阶段 5 跨表前置一致性硬约束："已创建" 与 "已就绪" 执行在 state.instances 中存在归属实例记录
        for (String nonRunningStatus : List.of("已创建", "已就绪")) {
            JsonNode badCrossTableReq = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [
                          {
                            "identifier": "def/render_iso/simple",
                            "version": 1,
                            "upgrade_reason": "自身修改",
                            "name": "隔离测试项",
                            "sentence": "标题{title}。",
                            "fields": [
                              {
                                "identifier": "title",
                                "name": "标题",
                                "quantity": "必填",
                                "type": "def/core/text",
                                "description": "标题文本"
                              }
                            ]
                          }
                        ],
                        "allocated_ids": ["r01"],
                        "executions": [
                          {
                            "execution_id": "r01",
                            "stage": "s1",
                            "entry_type": "def/render_iso/simple@1",
                            "status": "%s"
                          }
                        ],
                        "material_docs": [
                          {
                            "execution_id": "r01",
                            "doc": "src/d1",
                            "source": "原始数据",
                            "content": "测试正文。"
                          }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/render_iso/simple@1",
                            "status": "处理中",
                            "voided": false,
                            "materials": [{ "position": "src/d1", "source": "上层传下" }],
                            "fields": [
                              { "field": "title", "quantity": "必填", "status": "待处理" }
                            ]
                          }
                        ]
                      },
                      "instance_id": "r01"
                    }
                    """.formatted(nonRunningStatus));

            assertStateRejectedInputException(registry, badCrossTableReq, "status=" + nonRunningStatus);
        }
    }

    // =========================================================================
    // 5. 无 run_plan 独立性、跨分支 L2 容忍性、value_type_def#base 防环与编程式 API 测试
    // =========================================================================

    @Test
    void rendersWithoutRunPlanUnderCrossBranchL2ConflictAndHandlesValueTypeDefCyclesRefPathsAndProgrammaticApis()
            throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        PostStateVerifier verifier = UnitStateExpectation.forCapability(UnitCapabilities.RENDER);

        // 5.1 无 run_plan（0 行）且入口 def/test/pair@1 两分支分别引用 def/test/leaf@1 与 def/test/leaf@2（L2 情形）
        JsonNode l2State = MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/test/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "叶子一版",
                      "sentence": "旧版叶子（{val}）。",
                      "fields": [
                        { "identifier": "val", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "一版值" }
                      ]
                    },
                    {
                      "identifier": "def/test/leaf",
                      "version": 2,
                      "upgrade_reason": "自身修改",
                      "name": "叶子二版",
                      "sentence": "新版叶子【{val}】！",
                      "fields": [
                        { "identifier": "val", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "二版值" }
                      ]
                    },
                    {
                      "identifier": "def/test/pair",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "双分支宿主",
                      "sentence": "左分支：{left}；右分支：{right}。",
                      "fields": [
                        { "identifier": "left", "name": "左分支", "quantity": "必填", "type": "def/test/leaf@1" },
                        { "identifier": "right", "name": "右分支", "quantity": "必填", "type": "def/test/leaf@2" }
                      ]
                    }
                  ],
                  "allocated_ids": ["r01", "r02", "r03"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/test/pair@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "甲与乙双分支数据。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/test/pair@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "left", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/1~1"] }, "status": "已确认" }
                        },
                        {
                          "field": "right", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "r03", "source": { "kind": "原文", "materials": ["src/d1/3~3"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r01",
                      "type": "def/test/leaf@1",
                      "parent_instance_id": "r01",
                      "parent_field": "left",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1/1~1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "val", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "甲", "source": { "kind": "原文", "materials": ["src/d1/1~1"] }, "status": "已确认" }
                        }
                      ]
                    },
                    {
                      "instance_id": "r03",
                      "execution_id": "r01",
                      "type": "def/test/leaf@2",
                      "parent_instance_id": "r01",
                      "parent_field": "right",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1/3~3", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "val", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "乙", "source": { "kind": "原文", "materials": ["src/d1/3~3"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """);

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            RunStateSeeder.seed(ds, l2State, true, UnitCapabilities.RENDER);
            JdbcTransactions.read(ds, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM run_plan");
                     ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).as("run_plan 表必须为 0 行").isZero();
                }
                LinkCheckResult linkRes = DependencyTreeResolver.resolveAndCheck(
                        JdbcTypeCatalog.onConnection(conn).withoutDrafts(),
                        new StaticTypeRef("def/test/pair", 1)
                );
                assertThat(linkRes.linked()).isFalse();
                assertThat(linkRes.problems())
                        .anyMatch(prob -> LinkProblem.RULE_L2.equals(prob.rule()));
                return null;
            });

            RenderResult programmaticL2 = new UnitRuntimeService(ds).render("r01");
            assertThat(programmaticL2)
                    .isEqualTo(new RenderResult(
                            "r01",
                            "inst/s1[r01]",
                            "def/test/pair@1",
                            "左分支：旧版叶子（甲）；右分支：新版叶子【乙】。"
                    ));
        }

        ObjectNode l2Req = NF.objectNode();
        l2Req.set("state", l2State);
        l2Req.put("instance_id", "r01");
        CallContext l2Ctx = registry.newCallContext();
        JsonNode l2Resp = l2Ctx.call(UnitCapabilities.RENDER, l2Req);
        assertThat(l2Resp.path("ok").path("rendered").asText())
                .isEqualTo("左分支：旧版叶子（甲）；右分支：新版叶子【乙】。");
        assertThat(verifier.verify(l2Req, l2Resp, l2Ctx.attachments())).isEmpty();

        // 5.2 & 5.3 value_type_def#base 防环（dyn/ 自指与互指、{} 自指与互指）、{picked_member.score_form} 引用路径递归、
        // 未知静态类型原样回退、已定稿静态类型中文名，以及编程式 API（活跃/已完成/已作废复合实例、7 种 R6 内置复合实例与错误分支）
        JsonNode advState = buildAdvancedVtdAndAllSevenR6State();
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            DataSource ds = sandbox.dataSource();
            RunStateSeeder.seed(ds, advState, true, UnitCapabilities.RENDER);
            String beforeText = CanonicalJsonPrinter.printJsonNode(RunStateExporter.read(ds));
            UnitRuntimeService service = new UnitRuntimeService(ds);

            // (a) dyn/... 互指与自指防环：确定性回退，不抛 StackOverflowError
            assertThat(service.render("r02").rendered()).isEqualTo("dyn/s1[r01]/dyn_a");
            assertThat(service.render("r03").rendered()).isEqualTo("dyn/s1[r01]/dyn_b");
            assertThat(service.render("r04").rendered()).isEqualTo("dyn/s1[r01]/dyn_self");

            // (b) {...} 路径互指与自指防环：确定性回退，不抛 StackOverflowError
            assertThat(service.render("r05").rendered()).isEqualTo("{path_a}");
            assertThat(service.render("r06").rendered()).isEqualTo("{path_b}");
            assertThat(service.render("r07").rendered()).isEqualTo("{path_self}");

            // (c) 经单值活跃引用两段路径 {picked_member.score_form} 递归渲染
            assertThat(service.render("r10").rendered()).isEqualTo("10 ~ 95");

            // (d) 未知静态类型原样回退 vs 已定稿静态类型取中文 name
            assertThat(service.render("r11").rendered()).isEqualTo("def/unknown/t@9");
            assertThat(service.render("r12").rendered()).isEqualTo("评分成员");

            // (e) 活跃根实例、已完成子实例、已作废历史快照实例（含回溯已作废列表项引用）
            RenderResult activeRoot = service.render("r01");
            assertThat(activeRoot.instanceId()).isEqualTo("r01");
            assertThat(activeRoot.position()).isEqualTo("inst/s1[r01]");
            assertThat(activeRoot.type()).isEqualTo("def/adv/host@1");
            assertThat(activeRoot.rendered())
                    .isEqualTo("活跃宿主：成员林工（分值域10 ~ 95），选中成员林工（分值域10 ~ 95），"
                            + "动态互指Adyn/s1[r01]/dyn_a，动态互指Bdyn/s1[r01]/dyn_b，动态自指dyn/s1[r01]/dyn_self，"
                            + "路径互指A{path_a}，路径互指B{path_b}，路径自指{path_self}，"
                            + "引用派生10 ~ 95，未知静态def/unknown/t@9，定稿静态评分成员，扩展结构评审动态表，无标签。");

            RenderResult completedMember = service.render("r08");
            assertThat(completedMember)
                    .isEqualTo(new RenderResult(
                            "r08",
                            "inst/s1[r01]/members[r08]",
                            "def/adv/member@1",
                            "成员林工（分值域10 ~ 95）。"
                    ));

            RenderResult voidedMember = service.render("r19");
            assertThat(voidedMember)
                    .isEqualTo(new RenderResult(
                            "r19",
                            "inst/s1[r01]/members[r19]",
                            "def/adv/member@1",
                            "成员旧版赵工（分值域60，0 ~ 60）。"
                    ));
            for (RenderResult expectedStatic : List.of(activeRoot, completedMember, voidedMember)) {
                RenderResult staticOnConn = JdbcTransactions.readConsistentSnapshot(
                        ds,
                        conn -> service.renderOnConnection(conn, expectedStatic.instanceId())
                );
                assertThat(staticOnConn).isEqualTo(expectedStatic);
            }

            // (f) 全部 7 种 R6 内置定义与部件复合实例（render 与 renderOnConnection 双入口逐一验证）
            Map<String, RenderResult> expectedSevenR6 = Map.of(
                    "r09", new RenderResult(
                            "r09",
                            "inst/s1[r01]/members[r08]/score_form[r09]",
                            "def/core/value_type_def",
                            "10 ~ 95"
                    ),
                    "r13", new RenderResult(
                            "r13",
                            "inst/s1[r01]/ext_struct[r13]",
                            "def/core/composite_type_def",
                            "评审动态表"
                    ),
                    "r14", new RenderResult(
                            "r14",
                            "inst/s1[r01]/ext_struct[r13]/params[r14]",
                            "def/core/param",
                            "参数基线（p_base）：必填，类型为def/core/number。"
                    ),
                    "r15", new RenderResult(
                            "r15",
                            "inst/s1[r01]/ext_struct[r13]/fields[r15]",
                            "def/core/field",
                            "得分列表（scores）：列表，至少1项，最多3项，类型为def/core/number，不是引用，传参p_base = {$p_base}，记录各项得分，无字段校验。"
                    ),
                    "r16", new RenderResult(
                            "r16",
                            "inst/s1[r01]/ext_struct[r13]/fields[r15]/list_spec[r16]",
                            "def/core/list_spec",
                            "至少1项，最多3项。"
                    ),
                    "r17", new RenderResult(
                            "r17",
                            "inst/s1[r01]/ext_struct[r13]/fields[r15]/arguments[r17]",
                            "def/core/argument",
                            "p_base = {$p_base}"
                    ),
                    "r18", new RenderResult(
                            "r18",
                            "inst/s1[r01]/ext_struct[r13]/type_checks[r18]",
                            "def/core/check",
                            "（本身，自然语言）得分列表与基线一致"
                    )
            );
            assertThat(expectedSevenR6).hasSize(7);
            for (Map.Entry<String, RenderResult> e : expectedSevenR6.entrySet()) {
                assertThat(service.render(e.getKey())).isEqualTo(e.getValue());
                RenderResult onConn = JdbcTransactions.readConsistentSnapshot(
                        ds,
                        conn -> service.renderOnConnection(conn, e.getKey())
                );
                assertThat(onConn).isEqualTo(e.getValue());
            }

            // (g) 编程式 API 异常分支：render 与 renderOnConnection 对非法 ID 报 INSTANCE_ID_INVALID，
            // 对 33 字符超长 ID / 不存在 ID / LIST_ITEM_LEAF (r21) 报 INSTANCE_NOT_FOUND
            for (String badLex : java.util.Arrays.asList(null, "", "BAD_ID", "123", "R01")) {
                assertThatThrownBy(() -> service.render(badLex))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.INSTANCE_ID_INVALID));
                assertThatThrownBy(() -> JdbcTransactions.readConsistentSnapshot(
                        ds,
                        conn -> service.renderOnConnection(conn, badLex)
                ))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.INSTANCE_ID_INVALID));
            }
            for (String missingOrLeaf : List.of("r" + "0".repeat(32), "r99", "r21")) {
                assertThatThrownBy(() -> service.render(missingOrLeaf))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.INSTANCE_NOT_FOUND));
                assertThatThrownBy(() -> JdbcTransactions.readConsistentSnapshot(
                        ds,
                        conn -> service.renderOnConnection(conn, missingOrLeaf)
                ))
                        .isInstanceOf(UnitException.class)
                        .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                                .isEqualTo(UnitErrorCode.INSTANCE_NOT_FOUND));
            }

            assertThat(CanonicalJsonPrinter.printJsonNode(RunStateExporter.read(ds))).isEqualTo(beforeText);
        }
    }

    // =========================================================================
    // 6. UnitStateExpectation（CAP_RENDER）单点篡改负向证明力矩阵（Mutation Proof ①–⑧）
    // =========================================================================

    @Test
    void unitStateExpectationMutationProofDetectsEverySinglePointTamperingAcrossItemsOneToEight() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();
        UnitStateExpectation verifier = UnitStateExpectation.forCapability(UnitCapabilities.RENDER);
        ObjectNode richState = buildRichNonEmptyLevelAState();

        // 正例基线（ok）与反例基线（error）
        ObjectNode okInput = reqWithState(richState, b -> b.put("instance_id", "r01"));
        CallContext okCtx = registry.newCallContext();
        JsonNode okResp = okCtx.call(UnitCapabilities.RENDER, okInput);
        assertThat(okResp.has("ok")).isTrue();
        assertThat(verifier.verify(okInput, okResp, okCtx.attachments())).isEmpty();
        ObjectNode okBefore = (ObjectNode) okCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
        ObjectNode okAfter = (ObjectNode) okCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");

        ObjectNode errInput = reqWithState(richState, b -> b.put("instance_id", "r99"));
        CallContext errCtx = registry.newCallContext();
        JsonNode errResp = errCtx.call(UnitCapabilities.RENDER, errInput);
        assertThat(errResp).isEqualTo(MAPPER.readTree("{\"error\":\"INSTANCE_NOT_FOUND\"}"));
        assertThat(verifier.verify(errInput, errResp, errCtx.attachments())).isEmpty();
        ObjectNode errBefore = (ObjectNode) errCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
        ObjectNode errAfter = (ObjectNode) errCtx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");

        // ① 缺失 "unit.state" 附件
        assertThat(verifier.verify(okInput, okResp, null)).isPresent();
        assertThat(verifier.verify(okInput, okResp, Map.of())).isPresent();

        // ② before 或 after 非对象（或缺失）
        assertMismatchPresent("before=null", verifier, okInput, okResp, null, okAfter);
        assertMismatchPresent("before=[]", verifier, okInput, okResp, NF.arrayNode(), okAfter);
        assertMismatchPresent("after=null", verifier, okInput, okResp, okBefore, null);
        assertMismatchPresent("after=[]", verifier, okInput, okResp, okBefore, NF.arrayNode());

        // ③ before/after 变成第 B 级 9 键，或打乱/缺失/多出第 A 级 6 键
        ObjectNode levelBState = okBefore.deepCopy();
        levelBState.putArray("model_instances");
        levelBState.putArray("ai_cache");
        levelBState.putArray("ai_call_logs");
        assertMismatchPresent("level B 9 keys", verifier, okInput, okResp, levelBState, levelBState.deepCopy());

        ObjectNode missingProblems = okBefore.deepCopy();
        missingProblems.remove("problems");
        assertMismatchPresent("missing problems key", verifier, okInput, okResp, missingProblems, missingProblems.deepCopy());

        ObjectNode extraSeventhKey = okBefore.deepCopy();
        extraSeventhKey.putArray("extra");
        assertMismatchPresent("extra 7th key", verifier, okInput, okResp, extraSeventhKey, extraSeventhKey.deepCopy());

        ObjectNode swappedTopKeys = rebuildObjectInOrder(
                okBefore,
                List.of("library", "allocated_ids", "executions", "material_docs", "problems", "instances")
        );
        assertMismatchPresent("swapped top 6 keys", verifier, okInput, okResp, swappedTopKeys, swappedTopKeys.deepCopy());

        // ④ library 改为数组或其余 5 个数组切片改为对象
        ObjectNode libraryAsArray = okBefore.deepCopy();
        libraryAsArray.putArray("library");
        assertMismatchPresent("library as array", verifier, okInput, okResp, libraryAsArray, libraryAsArray.deepCopy());

        for (String arrKey : List.of("allocated_ids", "executions", "material_docs", "instances", "problems")) {
            ObjectNode arrAsObj = okBefore.deepCopy();
            arrAsObj.putObject(arrKey);
            assertMismatchPresent(arrKey + " as object", verifier, okInput, okResp, arrAsObj, arrAsObj.deepCopy());
        }

        // ⑤ ok 下单点篡改 after.library / allocated_ids / executions / material_docs / instances / problems 任一切片
        //    （含仅打乱内部对象键序而值严格相等）
        for (Map.Entry<String, ObjectNode> mutated : buildSixSliceSinglePointMutations(okAfter).entrySet()) {
            assertMismatchPresent(
                    "ok tamper " + mutated.getKey(),
                    verifier,
                    okInput,
                    okResp,
                    okBefore,
                    mutated.getValue()
            );
        }

        ObjectNode keyOrderOnlyAfter = okAfter.deepCopy();
        ObjectNode shuffledLib = rebuildObjectInOrder(
                (ObjectNode) keyOrderOnlyAfter.get("library"),
                List.of("designs", "finalized")
        );
        keyOrderOnlyAfter.set("library", shuffledLib);
        assertThat(JsonResultComparator.equalsStrict(okBefore, keyOrderOnlyAfter))
                .as("仅打乱内部键序时 JSON 值必须保持严格相等")
                .isTrue();
        assertMismatchPresent(
                "ok internal key order shuffled only",
                verifier,
                okInput,
                okResp,
                okBefore,
                keyOrderOnlyAfter
        );

        // ⑥ error 下单点篡改 after 任一切片（含仅打乱内部对象键序）
        for (Map.Entry<String, ObjectNode> mutated : buildSixSliceSinglePointMutations(errAfter).entrySet()) {
            assertMismatchPresent(
                    "error tamper " + mutated.getKey(),
                    verifier,
                    errInput,
                    errResp,
                    errBefore,
                    mutated.getValue()
            );
        }
        ObjectNode errKeyOrderOnlyAfter = errAfter.deepCopy();
        errKeyOrderOnlyAfter.set(
                "library",
                rebuildObjectInOrder((ObjectNode) errKeyOrderOnlyAfter.get("library"), List.of("designs", "finalized"))
        );
        assertThat(JsonResultComparator.equalsStrict(errBefore, errKeyOrderOnlyAfter)).isTrue();
        assertMismatchPresent(
                "error internal key order shuffled only",
                verifier,
                errInput,
                errResp,
                errBefore,
                errKeyOrderOnlyAfter
        );

        // ⑦ error 响应多键、值非字符串、未知枚举字符串，或不在 unit.render 5 码白名单内的禁止错误码
        assertMismatchPresent("response=null", verifier, errInput, null, errBefore, errAfter);
        assertMismatchPresent("response=[]", verifier, errInput, NF.arrayNode(), errBefore, errAfter);
        assertMismatchPresent("response={}", verifier, errInput, NF.objectNode(), errBefore, errAfter);

        ObjectNode errExtraKey = NF.objectNode();
        errExtraKey.put("error", "INSTANCE_NOT_FOUND");
        errExtraKey.put("extra", 1);
        assertMismatchPresent("error extra key", verifier, errInput, errExtraKey, errBefore, errAfter);

        ObjectNode errNonString = NF.objectNode();
        errNonString.put("error", 123);
        assertMismatchPresent("error int value", verifier, errInput, errNonString, errBefore, errAfter);

        ObjectNode errUnknownEnum = NF.objectNode();
        errUnknownEnum.put("error", "UNKNOWN_RENDER_ERROR");
        assertMismatchPresent("error unknown enum", verifier, errInput, errUnknownEnum, errBefore, errAfter);

        for (UnitErrorCode code : UnitErrorCode.values()) {
            if (!EXPECTED_RENDER_WHITELIST.contains(code)) {
                ObjectNode forbiddenErrResp = NF.objectNode();
                forbiddenErrResp.put("error", code.name());
                assertMismatchPresent(
                        "forbidden error code " + code,
                        verifier,
                        errInput,
                        forbiddenErrResp,
                        errBefore,
                        errAfter
                );
            }
        }

        // ⑧ ok 响应 4 键顺序、缺键、多键、类型错误、与 input.instance_id 或 after.instances 目标记录不一致
        ObjectNode okPayload = (ObjectNode) okResp.get("ok");

        ObjectNode swappedOk = wrapOk(rebuildObjectInOrder(
                okPayload,
                List.of("instance_id", "position", "rendered", "type")
        ));
        assertMismatchPresent("ok swapped type & rendered", verifier, okInput, swappedOk, okBefore, okAfter);

        ObjectNode missingPositionOk = okPayload.deepCopy();
        missingPositionOk.remove("position");
        assertMismatchPresent("ok missing position", verifier, okInput, wrapOk(missingPositionOk), okBefore, okAfter);

        ObjectNode extraKeyOk = okPayload.deepCopy();
        extraKeyOk.put("extra", "x");
        assertMismatchPresent("ok extra key", verifier, okInput, wrapOk(extraKeyOk), okBefore, okAfter);

        for (String field : List.of("instance_id", "position", "type", "rendered")) {
            ObjectNode intFieldOk = okPayload.deepCopy();
            intFieldOk.put(field, 99);
            assertMismatchPresent("ok." + field + " int", verifier, okInput, wrapOk(intFieldOk), okBefore, okAfter);
        }

        ObjectNode mismatchedInput = okInput.deepCopy();
        mismatchedInput.put("instance_id", "r04");
        assertMismatchPresent(
                "ok.instance_id != input.instance_id",
                verifier,
                mismatchedInput,
                okResp,
                okBefore,
                okAfter
        );

        ObjectNode nonExistentTargetInput = okInput.deepCopy();
        nonExistentTargetInput.put("instance_id", "r99");
        ObjectNode nonExistentTargetOk = okPayload.deepCopy();
        nonExistentTargetOk.put("instance_id", "r99");
        assertMismatchPresent(
                "ok.instance_id missing in after.instances",
                verifier,
                nonExistentTargetInput,
                wrapOk(nonExistentTargetOk),
                okBefore,
                okAfter
        );

        ObjectNode wrongPosOk = okPayload.deepCopy();
        wrongPosOk.put("position", "inst/s1[r04]");
        assertMismatchPresent(
                "ok.position != targetInst.position",
                verifier,
                okInput,
                wrapOk(wrongPosOk),
                okBefore,
                okAfter
        );

        ObjectNode wrongTypeOk = okPayload.deepCopy();
        wrongTypeOk.put("type", "def/render_mut/other@1");
        assertMismatchPresent(
                "ok.type != targetInst.type",
                verifier,
                okInput,
                wrapOk(wrongTypeOk),
                okBefore,
                okAfter
        );

        ObjectNode invalidLexInstIdInput = okInput.deepCopy();
        invalidLexInstIdInput.put("instance_id", "R01");
        ObjectNode invalidLexInstIdOk = okPayload.deepCopy();
        invalidLexInstIdOk.put("instance_id", "R01");
        assertMismatchPresent(
                "ok.instance_id invalid lex",
                verifier,
                invalidLexInstIdInput,
                wrapOk(invalidLexInstIdOk),
                okBefore,
                okAfter
        );

        ObjectNode leafNodeKindState = okBefore.deepCopy();
        ((ObjectNode) leafNodeKindState.withArray("instances").get(0)).put("node_kind", "LIST_ITEM_LEAF");
        assertMismatchPresent(
                "target record node_kind=LIST_ITEM_LEAF",
                verifier,
                okInput,
                okResp,
                leafNodeKindState,
                leafNodeKindState.deepCopy()
        );
    }

    // =========================================================================
    // 内部测试数据构造与断言辅助方法
    // =========================================================================

    private static void assertErrorCodeAndLevelAConservation(
            PostStateVerifier verifier,
            JsonNode input,
            JsonNode resp,
            CallContext ctx,
            UnitErrorCode expectedCode,
            boolean expectEmptySnapshot,
            String expectedEmptyCanonical
    ) {
        assertThat(resp).isNotNull();
        assertThat(RunStateExpectation.actualFieldNames(resp)).isEqualTo(List.of("error"));
        assertThat(resp.get("error").asText()).isEqualTo(expectedCode.name());

        JsonNode stateAtt = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(stateAtt).isNotNull();
        JsonNode before = stateAtt.get("before");
        JsonNode after = stateAtt.get("after");
        assertThat(RunStateExpectation.actualFieldNames(before))
                .isEqualTo(UnitStateExpectation.LEVEL_A_TOP_STATE_KEYS);
        assertThat(RunStateExpectation.actualFieldNames(after))
                .isEqualTo(UnitStateExpectation.LEVEL_A_TOP_STATE_KEYS);
        String beforeCanonical = CanonicalJsonPrinter.printJsonNode(before);
        String afterCanonical = CanonicalJsonPrinter.printJsonNode(after);
        assertThat(afterCanonical).isEqualTo(beforeCanonical);
        if (expectEmptySnapshot) {
            assertThat(beforeCanonical).isEqualTo(expectedEmptyCanonical);
        } else {
            assertThat(before.get("instances").size()).isGreaterThan(0);
        }
        assertThat(verifier.verify(input, resp, ctx.attachments())).isEmpty();
    }

    private static void assertStateRejectedInputException(
            CapabilityRegistry registry,
            JsonNode req,
            String scenarioLabel
    ) {
        CallContext ctx = registry.newCallContext();
        assertThatThrownBy(() -> ctx.call(UnitCapabilities.RENDER, req))
                .as("场景 [" + scenarioLabel + "] 应被第 A 级前置状态校验拒绝")
                .isInstanceOf(CapabilityInputException.class)
                .hasRootCauseInstanceOf(StateRejectedException.class);
    }

    private static void assertMismatchPresent(
            String label,
            UnitStateExpectation verifier,
            JsonNode input,
            JsonNode response,
            JsonNode before,
            JsonNode after
    ) {
        ObjectNode attNode = NF.objectNode();
        if (before != null) {
            attNode.set("before", before);
        }
        if (after != null) {
            attNode.set("after", after);
        }
        Optional<PostStateVerifier.PostStateMismatch> mismatch = verifier.verify(
                input,
                response,
                Map.of(UnitCapabilities.STATE_ATTACHMENT, attNode)
        );
        assertThat(mismatch)
                .as("单点篡改 [" + label + "] 必须返回非空 Mismatch")
                .isPresent();
    }

    private static ObjectNode wrapOk(ObjectNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode reqWithState(ObjectNode state, Consumer<ObjectNode> bodyPopulator) {
        ObjectNode req = NF.objectNode();
        req.set("state", state.deepCopy());
        bodyPopulator.accept(req);
        return req;
    }

    private static ObjectNode rebuildObjectInOrder(ObjectNode src, List<String> keyOrder) {
        ObjectNode out = NF.objectNode();
        for (String key : keyOrder) {
            if (src.has(key)) {
                out.set(key, src.get(key).deepCopy());
            }
        }
        return out;
    }

    private static Map<String, ObjectNode> buildSixSliceSinglePointMutations(ObjectNode baselineAfter) {
        Map<String, ObjectNode> out = new LinkedHashMap<>();

        ObjectNode modLibrary = baselineAfter.deepCopy();
        ((ObjectNode) modLibrary.withObject("library").withArray("designs").get(0))
                .put("description", "篡改后的设计说明");
        out.put("after.library", modLibrary);

        ObjectNode modAlloc = baselineAfter.deepCopy();
        modAlloc.withArray("allocated_ids").add("r98");
        out.put("after.allocated_ids", modAlloc);

        ObjectNode modExec = baselineAfter.deepCopy();
        ((ObjectNode) modExec.withArray("executions").get(0)).put("stage", "tampered_stage");
        out.put("after.executions", modExec);

        ObjectNode modDocs = baselineAfter.deepCopy();
        ((ObjectNode) modDocs.withArray("material_docs").get(0)).put("content", "篡改后的素材正文。");
        out.put("after.material_docs", modDocs);

        ObjectNode modInstances = baselineAfter.deepCopy();
        ((ObjectNode) modInstances.withArray("instances").get(1)).put("void_reason", "篡改后的历史作废原因");
        out.put("after.instances", modInstances);

        ObjectNode modProblems = baselineAfter.deepCopy();
        ((ObjectNode) modProblems.withArray("problems").get(0).get("judgment")).put("reason", "篡改后的问题理由");
        out.put("after.problems", modProblems);

        assertThat(out).hasSize(6);
        return out;
    }

    /**
     * 构造全 6 个切片（{@code finalized}+{@code designs}、{@code allocated_ids}、{@code executions}、
     * {@code material_docs}、{@code instances}、{@code problems}）均非空的合法第 A 级前置 {@code state}，
     * 同时内含值列表叶子项 {@code r02}、引用列表叶子项 {@code r03} 与已作废复合实例 {@code r04}。
     */
    private static ObjectNode buildRichNonEmptyLevelAState() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/render_mut/card",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "测试卡片",
                      "sentence": "卡片{title}，标签{tags}，精选{picks}[，备注{note} | ，无备注]。",
                      "fields": [
                        { "identifier": "title", "name": "标题", "quantity": "必填", "type": "def/core/text", "description": "标题" },
                        {
                          "identifier": "tags", "name": "标签表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "type": "def/core/text", "description": "标签清单"
                        },
                        {
                          "identifier": "picks", "name": "精选表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "ref_target": "tags", "description": "从标签表选择"
                        },
                        { "identifier": "note", "name": "备注", "quantity": "可选", "type": "def/core/text", "description": "备注文本" }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "进行中草稿设计",
                      "description": "用于充实 library.designs 切片",
                      "status": "进行中",
                      "types": []
                    }
                  ],
                  "allocated_ids": ["r01", "r02", "r03", "r04"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/render_mut/card@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "核心卡片：标签甲，备注待核实。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/render_mut/card@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "title", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "核心卡片", "source": { "kind": "原文", "materials": ["src/d1/1~4"] }, "status": "已确认" }
                        },
                        {
                          "field": "tags", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r02", "value_kind": "字面量", "value": "标签甲", "source": { "kind": "原文", "materials": ["src/d1/6~8"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "picks", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r03", "value_kind": "引用", "ref_target_id": "r02", "source": { "kind": "原文", "materials": ["src/d1/6~8"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "note", "quantity": "可选", "status": "待引导" }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/render_mut/card@1",
                      "status": "处理中",
                      "voided": true,
                      "void_reason": "旧根实例历史快照",
                      "voided_by": "r01",
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        { "field": "title", "quantity": "必填", "status": "待处理" },
                        { "field": "tags", "quantity": "列表", "status": "待处理", "items": [] },
                        { "field": "picks", "quantity": "列表", "status": "待处理", "items": [] },
                        { "field": "note", "quantity": "可选", "status": "已确认" }
                      ]
                    }
                  ],
                  "problems": [
                    {
                      "problem_id": "p1",
                      "execution_id": "r01",
                      "kind": "不清楚",
                      "position": "inst/s1[r01]/note",
                      "found_at": { "kind": "核验", "name": "抽取查找" },
                      "judgment": { "kind": "判断", "conclusion": "不清楚", "reason": "备注表述需用户澄清" },
                      "steps": [
                        { "step_no": 1, "action": "交给用户", "result": "转交用户引导" }
                      ],
                      "hand_to": "用户"
                    }
                  ]
                }
                """);
    }

    /**
     * 构造同时包含 {@code value_type_def#base} 四类循环（{@code dyn/…} 互指与自指、{@code {…}} 互指与自指）、
     * 经单值活跃引用两段路径 {@code {picked_member.score_form}}、未知静态类型回退、已定稿静态类型中文名、
     * 已完成/已作废复合实例、全部 7 种 {@code R6} 内置复合实例及 {@code LIST_ITEM_LEAF}（{@code r21}）的前置状态。
     */
    private static JsonNode buildAdvancedVtdAndAllSevenR6State() throws Exception {
        return MAPPER.readTree("""
                {
                  "finalized": [
                    {
                      "identifier": "def/adv/member",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "评分成员",
                      "sentence": "成员{mname}（分值域{score_form}）。",
                      "fields": [
                        { "identifier": "mname", "name": "姓名", "quantity": "必填", "type": "def/core/text", "description": "成员姓名" },
                        { "identifier": "score_form", "name": "分值域", "quantity": "必填", "type": "def/core/value_type_def", "description": "成员分值范围定义" }
                      ]
                    },
                    {
                      "identifier": "def/adv/host",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "高级渲染宿主",
                      "sentence": "活跃宿主：{members}，选中{picked_member}，动态互指A{dyn_a}，动态互指B{dyn_b}，动态自指{dyn_self}，路径互指A{path_a}，路径互指B{path_b}，路径自指{path_self}，引用派生{via_ref_vtd}，未知静态{unknown_static_vtd}，定稿静态{known_static_vtd}，扩展结构{ext_struct}[，标签{tags} | ，无标签]。",
                      "fields": [
                        {
                          "identifier": "members", "name": "成员表", "quantity": "列表",
                          "list_spec": { "min_items": 1 }, "type": "def/adv/member@1"
                        },
                        {
                          "identifier": "picked_member", "name": "选中成员", "quantity": "必填",
                          "ref_target": "members", "description": "选中的成员"
                        },
                        { "identifier": "dyn_a", "name": "动态A", "quantity": "必填", "type": "def/core/value_type_def", "description": "互指A" },
                        { "identifier": "dyn_b", "name": "动态B", "quantity": "必填", "type": "def/core/value_type_def", "description": "互指B" },
                        { "identifier": "dyn_self", "name": "动态自指", "quantity": "必填", "type": "def/core/value_type_def", "description": "自指" },
                        { "identifier": "path_a", "name": "路径A", "quantity": "必填", "type": "def/core/value_type_def", "description": "路径互指A" },
                        { "identifier": "path_b", "name": "路径B", "quantity": "必填", "type": "def/core/value_type_def", "description": "路径互指B" },
                        { "identifier": "path_self", "name": "路径自指", "quantity": "必填", "type": "def/core/value_type_def", "description": "路径自指" },
                        { "identifier": "via_ref_vtd", "name": "引用派生", "quantity": "必填", "type": "def/core/value_type_def", "description": "经引用路径派生" },
                        { "identifier": "unknown_static_vtd", "name": "未知静态基础", "quantity": "必填", "type": "def/core/value_type_def", "description": "未知静态类型基础" },
                        { "identifier": "known_static_vtd", "name": "定稿静态基础", "quantity": "必填", "type": "def/core/value_type_def", "description": "已知定稿静态类型基础" },
                        { "identifier": "ext_struct", "name": "扩展结构", "quantity": "必填", "type": "def/core/composite_type_def", "description": "复合定义数据" },
                        {
                          "identifier": "tags", "name": "标签", "quantity": "列表",
                          "list_spec": { "min_items": 0 }, "type": "def/core/text", "description": "可选标签列表"
                        }
                      ]
                    }
                  ],
                  "allocated_ids": [
                    "r01", "r02", "r03", "r04", "r05", "r06", "r07",
                    "r08", "r09", "r10", "r11", "r12", "r13", "r14",
                    "r15", "r16", "r17", "r18", "r19", "r20", "r21"
                  ],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/adv/host@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "林工分值域10至95，旧版赵工0至60，评审动态表。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01", "execution_id": "r01", "type": "def/adv/host@1",
                      "status": "处理中", "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "members", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r08", "value_kind": "下层实例", "child_instance_id": "r08", "source": { "kind": "原文", "materials": ["src/d1/1~10"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "picked_member", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "引用", "ref_target_id": "r08", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        { "field": "dyn_a", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r02", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "dyn_b", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r03", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "dyn_self", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r04", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "path_a", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r05", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "path_b", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r06", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "path_self", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r07", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "via_ref_vtd", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r10", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "unknown_static_vtd", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r11", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "known_static_vtd", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r12", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "ext_struct", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r13", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "tags", "quantity": "列表", "status": "已确认", "items": [] }
                      ]
                    },
                    {
                      "instance_id": "r02", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "dyn_a",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "dyn/s1[r01]/dyn_b", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r03", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "dyn_b",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "dyn/s1[r01]/dyn_a", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r04", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "dyn_self",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "dyn/s1[r01]/dyn_self", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r05", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "path_a",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{path_b}", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r06", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "path_b",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{path_a}", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r07", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "path_self",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{path_self}", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~5"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r08", "execution_id": "r01", "type": "def/adv/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 1,
                      "status": "已完成", "voided": false,
                      "materials": [{ "position": "src/d1/1~10", "source": "上层传下" }],
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "林工", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" } },
                        { "field": "score_form", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r09", "source": { "kind": "定义", "materials": ["src/d1/3~10"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r09", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r08", "parent_field": "score_form",
                      "status": "已完成", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/number", "source": { "kind": "定义", "materials": ["src/d1/3~10"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/3~10"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "10", "source": { "kind": "定义", "materials": ["src/d1/6~7"] }, "status": "已确认" } },
                        { "field": "max_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "95", "source": { "kind": "定义", "materials": ["src/d1/9~10"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r10", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "via_ref_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{picked_member.score_form}", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r11", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "unknown_static_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/unknown/t@9", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r12", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r01", "parent_field": "known_static_vtd",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/adv/member@1", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" } },
                        { "field": "options", "quantity": "列表", "status": "已确认", "items": [] },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/1~10"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认" },
                        { "field": "max_value", "quantity": "可选", "status": "已确认" }
                      ]
                    },
                    {
                      "instance_id": "r13", "execution_id": "r01", "type": "def/core/composite_type_def",
                      "parent_instance_id": "r01", "parent_field": "ext_struct",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "readable_name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "评审表", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "评审动态表", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "params", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r14", "value_kind": "下层实例", "child_instance_id": "r14", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "sentence", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "得分{scores}。", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        {
                          "field": "fields", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r15", "value_kind": "下层实例", "child_instance_id": "r15", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" }
                          ]
                        },
                        {
                          "field": "type_checks", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r18", "value_kind": "下层实例", "child_instance_id": "r18", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r14", "execution_id": "r01", "type": "def/core/param",
                      "parent_instance_id": "r13", "parent_field": "params", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_base", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "基线", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "必填", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/number", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r15", "execution_id": "r01", "type": "def/core/field",
                      "parent_instance_id": "r13", "parent_field": "fields", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "identifier", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "scores", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "name", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "得分列表", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "quantity", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "列表", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "list_spec", "quantity": "可选", "status": "已确认", "result": { "value_kind": "下层实例", "child_instance_id": "r16", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "type", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/number", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "ref_target", "quantity": "可选", "status": "已确认" },
                        {
                          "field": "arguments", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r17", "value_kind": "下层实例", "child_instance_id": "r17", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "description", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "记录各项得分", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "field_checks", "quantity": "列表", "status": "已确认", "items": [] }
                      ]
                    },
                    {
                      "instance_id": "r16", "execution_id": "r01", "type": "def/core/list_spec",
                      "parent_instance_id": "r15", "parent_field": "list_spec",
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "min_items", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "1", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "max_items", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "3", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r17", "execution_id": "r01", "type": "def/core/argument",
                      "parent_instance_id": "r15", "parent_field": "arguments", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "param", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "p_base", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "value", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "{$p_base}", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r18", "execution_id": "r01", "type": "def/core/check",
                      "parent_instance_id": "r13", "parent_field": "type_checks", "item_seq": 1,
                      "status": "处理中", "voided": false,
                      "fields": [
                        { "field": "scope", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "本身", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "form", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "自然语言", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } },
                        { "field": "content", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "得分列表与基线一致", "source": { "kind": "定义", "materials": ["src/d1/19~23"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r19", "execution_id": "r01", "type": "def/adv/member@1",
                      "parent_instance_id": "r01", "parent_field": "members", "item_seq": 1,
                      "status": "已完成", "voided": true, "void_reason": "成员子实例重新生成历史快照", "voided_by": "r08",
                      "materials": [{ "position": "src/d1/12~17", "source": "上层传下" }],
                      "fields": [
                        { "field": "mname", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "旧版赵工", "source": { "kind": "原文", "materials": ["src/d1/12~15"] }, "status": "已确认" } },
                        { "field": "score_form", "quantity": "必填", "status": "已确认", "result": { "value_kind": "定义数据", "child_instance_id": "r20", "source": { "kind": "定义", "materials": ["src/d1/12~17"] }, "status": "已确认" } }
                      ]
                    },
                    {
                      "instance_id": "r20", "execution_id": "r01", "type": "def/core/value_type_def",
                      "parent_instance_id": "r19", "parent_field": "score_form",
                      "status": "已完成", "voided": true, "void_reason": "随父成员子实例一并作废", "voided_by": "r08",
                      "fields": [
                        { "field": "readable_name", "quantity": "可选", "status": "已确认" },
                        { "field": "description", "quantity": "可选", "status": "已确认" },
                        { "field": "base", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "def/core/number", "source": { "kind": "定义", "materials": ["src/d1/12~17"] }, "status": "已确认" } },
                        {
                          "field": "options", "quantity": "列表", "status": "已确认",
                          "items": [
                            { "item_seq": 1, "item_id": "r21", "value_kind": "字面量", "value": "60", "source": { "kind": "定义", "materials": ["src/d1/16~17"] }, "status": "已确认" }
                          ]
                        },
                        { "field": "options_ordered", "quantity": "必填", "status": "已确认", "result": { "value_kind": "字面量", "value": "否", "source": { "kind": "定义", "materials": ["src/d1/12~17"] }, "status": "已确认" } },
                        { "field": "min_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "0", "source": { "kind": "定义", "materials": ["src/d1/16~16"] }, "status": "已确认" } },
                        { "field": "max_value", "quantity": "可选", "status": "已确认", "result": { "value_kind": "字面量", "value": "60", "source": { "kind": "定义", "materials": ["src/d1/16~17"] }, "status": "已确认" } }
                      ]
                    }
                  ]
                }
                """);
    }
}
