package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.AiInvocationBackend.BackendReply;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityHandler;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.inst.FieldStateSnapshot;
import me.mzj.baton.lang.inst.FieldStatus;
import me.mzj.baton.lang.inst.ValueKind;
import me.mzj.baton.lang.inst.ValueSourceKind;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.GuideStateExpectation;
import me.mzj.baton.lang.run.state.GuideStateExporter;
import me.mzj.baton.lang.run.state.GuideStateSeeder;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.unit.AnnotationRowSnapshot.AnnotationImpactStatus;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 6.3（子目标 2/4）第 7 层复合/列表多段引文 {@code quotes} 派发、{@code unit.impact_scope} 单元实现与
 * {@link GuideStateExpectation} 状态核验单元测试：
 * <ol>
 *   <li>局部沙盒注册表运行 {@code /lang/TC-RUN-IMPACT.json} 中全部 34 条第 7 层封板用例
 *       （{@code unit.composite_field} 3 条、{@code unit.list_field} 3 条、{@code unit.impact_scope} 28 条），
 *       逐字节核对规范键序与后状态强不变量；</li>
 *   <li>复合/列表同一候选或同一列表项多段 {@code quotes} 重复 {@code material_position} 拦截、
 *       前置 {@code "每项"} 自然语言校验多段换行拼接、以及值列表/引用列表多段 {@code quotes} {@code "\n"} 拼接切片抽取/选择与局部定位范围；</li>
 *   <li>{@code unit.impact_scope} 第 0–3 层优先级抢占、非 {@code "用户补充"} 文档拒绝、列宽/唯一键 {@code STORAGE_CONFLICT}
 *       零副作用回滚、{@code [answer_doc]} 单文档范围外引文拦截与调用期 AI 失败留痕；</li>
 *   <li>跨执行 {@code ai_cache} 命中终点重绑定（{@code ai_cache.response_json} 原记录只读未变）、编程式
 *       {@link UnitRuntimeService#impactScope} 正反例与 {@link ImpactScopeResult} 不变量校验。</li>
 * </ol>
 */
class UnitImpactScopeRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> LAYER7_TARGET_CAPABILITIES = Set.of(
            UnitErrorCode.CAP_COMPOSITE_FIELD,
            UnitErrorCode.CAP_LIST_FIELD,
            UnitErrorCode.CAP_IMPACT_SCOPE
    );

    // =========================================================================
    // 1. TC-RUN-IMPACT.json 全部 34 条第 7 层封板用例逐字节键序与后状态强不变量核验
    // =========================================================================

    @Test
    void tcRunImpactAll34Layer7CasesPassWithExactCanonicalKeyOrderAndPostStateVerification() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitImpactScopeRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-IMPACT");

        CapabilityRegistry localRegistry = buildLocalLayer7Registry();
        CaseRunner runner = new CaseRunner(localRegistry);

        int compCount = 0;
        int listCount = 0;
        int impactCount = 0;
        int okCount = 0;
        int errorCount = 0;

        for (CaseGroupFile.CaseItem item : group.cases()) {
            if (!LAYER7_TARGET_CAPABILITIES.contains(item.capability())) {
                continue;
            }
            switch (item.capability()) {
                case UnitErrorCode.CAP_COMPOSITE_FIELD -> compCount++;
                case UnitErrorCode.CAP_LIST_FIELD -> listCount++;
                case UnitErrorCode.CAP_IMPACT_SCOPE -> impactCount++;
                default -> throw new IllegalStateException("未预期的能力: " + item.capability());
            }

            CaseRunner.CaseRunResult result = runner.runCase(item);
            assertThat(result.passed())
                    .as("用例 " + item.id() + " (" + item.capability() + ") 失败: " + result.failureReason()
                            + "\n期望:\n" + result.expectedDisplay()
                            + "\n实际:\n" + result.actualDisplay())
                    .isTrue();

            if (item.expect().has("ok")) {
                okCount++;
            } else {
                errorCount++;
            }

            assertThat(CanonicalJsonPrinter.printJsonNode(result.actualResponse()))
                    .as("用例 " + item.id() + " 实际输出规范 JSON 须与 expect 逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            CallContext ctx = localRegistry.newCallContext();
            JsonNode directActual = ctx.call(item.capability(), item.input());
            assertThat(CanonicalJsonPrinter.printJsonNode(directActual))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));

            RegisteredCapability regCap = localRegistry.getRequired(item.capability());
            assertThat(regCap.postStateVerifier()).isNotNull();
            assertThat(regCap.postStateVerifier().verify(item.input(), directActual, ctx.attachments()))
                    .as("用例 " + item.id() + " 后状态核验必须零违规通过")
                    .isEmpty();
        }

        assertThat(compCount).isEqualTo(3);
        assertThat(listCount).isEqualTo(3);
        assertThat(impactCount).isEqualTo(28);
        assertThat(compCount + listCount + impactCount).isEqualTo(34);
        assertThat(okCount).isEqualTo(10);
        assertThat(errorCount).isEqualTo(24);
    }

    // =========================================================================
    // 2. 值列表、引用列表与复合列表多段 quotes 换行拼接、局部定位范围与重复区间拦截
    // =========================================================================

    @Test
    void valueAndRefListMultiQuotesJoinSlicesWithNewlineScopeLocallyAndInterceptDuplicateIntervals()
            throws Exception {
        String stateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/imp_u/member",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "成员",
                      "sentence": "成员{mname}。",
                      "fields": [
                        {
                          "identifier": "mname",
                          "name": "姓名",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "成员姓名"
                        }
                      ]
                    },
                    {
                      "identifier": "def/imp_u/squad",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "小组",
                      "sentence": "小组成员有{members}，口令为{codes}，等级为{grades}，核心为{cores}。",
                      "fields": [
                        {
                          "identifier": "members",
                          "name": "成员列表",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/imp_u/member@1",
                          "description": "小组成员",
                          "field_checks": [
                            {
                              "scope": "每项",
                              "form": "自然语言",
                              "content": "{members} 包含有效的成员任职片段"
                            }
                          ]
                        },
                        {
                          "identifier": "codes",
                          "name": "口令列表",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/core/text",
                          "description": "口令文本"
                        },
                        {
                          "identifier": "grades",
                          "name": "等级列表",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "type": "def/core/text",
                          "description": "评定等级",
                          "field_checks": [
                            {
                              "scope": "每项",
                              "form": "表达式",
                              "content": "{grades} 属于 {\\"甲\\", \\"乙\\"}"
                            }
                          ]
                        },
                        {
                          "identifier": "cores",
                          "name": "核心成员",
                          "quantity": "列表",
                          "list_spec": { "min_items": 1 },
                          "ref_target": "members",
                          "description": "引用核心成员"
                        }
                      ]
                    }
                  ],
                  "designs": [],
                  "allocated_ids": ["r01"],
                  "executions": [
                    {
                      "execution_id": "r01",
                      "root_instance_id": "r01",
                      "stage": "s1",
                      "entry_type": "def/imp_u/squad@1",
                      "status": "执行中"
                    }
                  ],
                  "material_docs": [
                    {
                      "execution_id": "r01",
                      "doc": "src/d1",
                      "source": "原始数据",
                      "content": "背景干扰：星辰与甲和李白早年记录；正式小组：一号成员基础档案，口令前缀A，评定线索1，核心提名首段。"
                    },
                    {
                      "execution_id": "r01",
                      "doc": "src/d2",
                      "source": "用户补充",
                      "content": "补充说明：一号姓名为李白；口令最终定为星辰；等级确认为甲；核心人选指派李白。"
                    }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/imp_u/squad@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [
                        { "position": "src/d1", "source": "上层传下" },
                        { "position": "src/d2", "source": "用户补充" }
                      ],
                      "fields": [
                        { "field": "members", "status": "待处理", "items": [] },
                        { "field": "codes", "status": "待处理", "items": [] },
                        { "field": "grades", "status": "待处理", "items": [] },
                        { "field": "cores", "status": "待处理", "items": [] }
                      ]
                    }
                  ],
                  "problems": [],
                  "model_instances": [],
                  "ai_cache": [],
                  "ai_call_logs": []
                }
                """;

        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            UnitStateSeeder.seed(ds, MAPPER.readTree(stateJson), true, UnitErrorCode.CAP_LIST_FIELD);
            UnitRuntimeService unitService = new UnitRuntimeService(ds);

            // 1. 复合列表多段 quotes 定位到重复 material_position 时立即抛 AI_OUTPUT_INVALID，写 1 条 FAILED 日志且 0 脏子实例
            ObjectNode beforeDup = UnitStateExporter.read(ds);
            assertThatThrownBy(() -> unitService.listField(
                    "r01",
                    "members",
                    null,
                    true,
                    null,
                    null,
                    ctx -> new BackendReply.ReplyText(
                            "{\"items\":[{\"quotes\":[\"一号成员基础档案\",\"一号成员基础档案\"]}]}"
                    )
            ))
                    .isInstanceOf(UnitException.class)
                    .satisfies(ex -> assertThat(((UnitException) ex).errorCode())
                            .isEqualTo(UnitErrorCode.AI_OUTPUT_INVALID));
            ObjectNode afterDup = UnitStateExporter.read(ds);
            assertThat(afterDup.get("instances")).isEqualTo(beforeDup.get("instances"));
            assertThat(afterDup.get("ai_cache")).isEmpty();
            assertThat(afterDup.get("ai_call_logs")).hasSize(1);
            assertThat(afterDup.path("ai_call_logs").get(0).path("status").textValue()).isEqualTo("FAILED");
            assertThat(afterDup.path("ai_call_logs").get(0).path("error_message").textValue())
                    .isEqualTo("AI_OUTPUT_INVALID");

            // 2. 复合列表多段 quotes + 前置 "每项" 自然语言字段校验（验证 current.quotes 与换行拼接 {members} 绑定）
            List<JsonNode> capturedPrompts = new ArrayList<>();
            ListFieldResult membersRes = unitService.listField(
                    "r01",
                    "members",
                    null,
                    true,
                    null,
                    null,
                    call -> {
                        JsonNode inp = extractInputJsonFromPrompt(call.promptText());
                        capturedPrompts.add(inp);
                        if (call.promptText().startsWith("[baton-prompt/v1] 列项")) {
                            return new BackendReply.ReplyText(
                                    "{\"items\":[{\"quotes\":[\"一号成员基础档案\",\"一号姓名为李白\"]}]}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 列全核验")) {
                            assertThat(inp.path("items").get(0).path("quotes")).hasSize(2);
                            return new BackendReply.ReplyText(
                                    "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"全部成员已列全且无重复\"}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 字段校验（自然语言）")) {
                            assertThat(inp.path("scope").textValue()).isEqualTo("每项");
                            assertThat(inp.path("current").has("value")).isFalse();
                            assertThat(inp.path("current").path("quotes")).hasSize(2);
                            assertThat(inp.path("bindings").get(0).path("value").textValue())
                                    .isEqualTo("一号成员基础档案\n一号姓名为李白");
                            return new BackendReply.ReplyText(
                                    "{\"conclusion\":\"是\",\"evidence_quotes\":[\"一号姓名为李白\"],\"reason\":\"包含有效姓名\"}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 抽取")) {
                            assertThat(inp.path("materials")).hasSize(2);
                            return new BackendReply.ReplyText(
                                    "{\"found\":true,\"value\":\"李白\",\"quote\":\"李白\"}"
                            );
                        }
                        throw new AssertionError("未预期的调用: " + call.promptText());
                    }
            );
            assertThat(membersRes.childInstances()).hasSize(1);
            assertThat(membersRes.childInstances().get(0).materials()).hasSize(2);
            FieldStateSnapshot landedMembers = findField(membersRes.instance(), "members");
            assertThat(landedMembers.status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(landedMembers.items().get(0).source().kind()).isEqualTo(ValueSourceKind.USER_SUPPLEMENT);
            assertThat(landedMembers.items().get(0).source().materials()).hasSize(2);

            // 3. 值列表（抽取模式）多段 quotes：验证 "\n" 拼接 itemSlice 且在 itemPosList 局部定位（不受 src/d1 背景干扰段中重复 "星辰" 影响）
            ListFieldResult codesRes = unitService.listField(
                    "r01",
                    "codes",
                    null,
                    true,
                    null,
                    null,
                    call -> {
                        JsonNode inp = extractInputJsonFromPrompt(call.promptText());
                        if (call.promptText().startsWith("[baton-prompt/v1] 列项")) {
                            return new BackendReply.ReplyText(
                                    "{\"items\":[{\"quotes\":[\"口令前缀A\",\"口令最终定为星辰\"]}]}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 列全核验")) {
                            return new BackendReply.ReplyText(
                                    "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"口令已列全且无重复\"}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 抽取")) {
                            assertThat(inp.path("materials")).hasSize(1);
                            assertThat(inp.path("materials").get(0).textValue())
                                    .isEqualTo("口令前缀A\n口令最终定为星辰");
                            return new BackendReply.ReplyText(
                                    "{\"found\":true,\"value\":\"星辰\",\"quote\":\"星辰\"}"
                            );
                        }
                        throw new AssertionError("未预期的调用: " + call.promptText());
                    }
            );
            FieldStateSnapshot landedCodes = findField(codesRes.instance(), "codes");
            assertThat(landedCodes.status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(landedCodes.items()).hasSize(1);
            assertThat(landedCodes.items().get(0).valueKind()).isEqualTo(ValueKind.LITERAL);
            assertThat(landedCodes.items().get(0).literalValue()).isEqualTo("星辰");
            assertThat(landedCodes.items().get(0).source().kind()).isEqualTo(ValueSourceKind.USER_SUPPLEMENT);
            assertThat(landedCodes.items().get(0).source().materials()).hasSize(1);
            assertThat(landedCodes.items().get(0).source().materials().get(0)).startsWith("src/d2/");

            // 4. 值列表（可枚举选择模式）多段 quotes：验证 "\n" 拼接与局部范围唯一定位 "甲"
            ListFieldResult gradesRes = unitService.listField(
                    "r01",
                    "grades",
                    null,
                    true,
                    null,
                    null,
                    call -> {
                        JsonNode inp = extractInputJsonFromPrompt(call.promptText());
                        if (call.promptText().startsWith("[baton-prompt/v1] 列项")) {
                            return new BackendReply.ReplyText(
                                    "{\"items\":[{\"quotes\":[\"评定线索1\",\"等级确认为甲\"]}]}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 列全核验")) {
                            return new BackendReply.ReplyText(
                                    "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"口令已列全且无重复\"}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 选择")) {
                            assertThat(inp.path("materials").get(0).textValue())
                                    .isEqualTo("评定线索1\n等级确认为甲");
                            return new BackendReply.ReplyText(
                                    "{\"found\":true,\"selected\":\"甲\",\"quote\":\"甲\"}"
                            );
                        }
                        throw new AssertionError("未预期的调用: " + call.promptText());
                    }
            );
            FieldStateSnapshot landedGrades = findField(gradesRes.instance(), "grades");
            assertThat(landedGrades.status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(landedGrades.items().get(0).literalValue()).isEqualTo("甲");
            assertThat(landedGrades.items().get(0).source().kind()).isEqualTo(ValueSourceKind.USER_SUPPLEMENT);

            // 5. 引用列表多段 quotes：验证 "\n" 拼接选择序号并在 itemPosList 局部定位 "李白"
            ListFieldResult coresRes = unitService.listField(
                    "r01",
                    "cores",
                    null,
                    true,
                    null,
                    null,
                    call -> {
                        JsonNode inp = extractInputJsonFromPrompt(call.promptText());
                        if (call.promptText().startsWith("[baton-prompt/v1] 列项")) {
                            return new BackendReply.ReplyText(
                                    "{\"items\":[{\"quotes\":[\"核心提名首段\",\"核心人选指派李白\"]}]}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 列全核验")) {
                            return new BackendReply.ReplyText(
                                    "{\"complete\":true,\"has_duplicate\":false,\"reason\":\"口令已列全且无重复\"}"
                            );
                        }
                        if (call.promptText().startsWith("[baton-prompt/v1] 选择")) {
                            assertThat(inp.path("materials").get(0).textValue())
                                    .isEqualTo("核心提名首段\n核心人选指派李白");
                            return new BackendReply.ReplyText(
                                    "{\"found\":true,\"selected\":\"1\",\"quote\":\"李白\"}"
                            );
                        }
                        throw new AssertionError("未预期的调用: " + call.promptText());
                    }
            );
            FieldStateSnapshot landedCores = findField(coresRes.instance(), "cores");
            assertThat(landedCores.status()).isEqualTo(FieldStatus.CONFIRMED);
            assertThat(landedCores.items()).hasSize(1);
            assertThat(landedCores.items().get(0).valueKind()).isEqualTo(ValueKind.REF);
            assertThat(landedCores.items().get(0).refTargetId())
                    .isEqualTo(membersRes.childInstances().get(0).instanceId());
            assertThat(landedCores.items().get(0).source().kind()).isEqualTo(ValueSourceKind.USER_SUPPLEMENT);
            assertThat(capturedPrompts).isNotEmpty();
        }
    }

    // =========================================================================
    // 3. unit.impact_scope 第 0–3 层边界优先级、单文档定位、列宽/占用回滚与编程式入口测试
    // =========================================================================

    @Test
    void impactScopeEnforcesLayer0To3PrioritiesSingleDocEvidenceScopeAndProgrammaticContracts() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitImpactScopeRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-IMPACT.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        Map<String, CaseGroupFile.CaseItem> byId = new LinkedHashMap<>();
        for (CaseGroupFile.CaseItem c : group.cases()) {
            byId.put(c.id(), c);
        }

        // 3.1 第 0 层：脏 state 经沙盒能力边界抛 CapabilityInputException
        CapabilityRegistry localRegistry = buildLocalLayer7Registry();
        ObjectNode dirtyStateReq = ((ObjectNode) byId.get("TC-RUN-IMPACT-019").input()).deepCopy();
        ((ObjectNode) dirtyStateReq.get("state")).put("unknown_state_slice", 1);
        assertThatThrownBy(() -> localRegistry.getRequired(UnitErrorCode.CAP_IMPACT_SCOPE)
                .handler()
                .execute(dirtyStateReq, localRegistry.newCallContext()))
                .isInstanceOf(CapabilityInputException.class);

        // 3.2 已装载非空第 D 级运行态下的细粒度第 1–3 层拦截与零副作用回滚核验
        ObjectNode baseState = (ObjectNode) byId.get("TC-RUN-IMPACT-024").input().get("state").deepCopy();
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            ObjectNode seededBefore = GuideStateSeeder.seed(ds, baseState, true, UnitErrorCode.CAP_IMPACT_SCOPE);
            UnitRuntimeService service = new UnitRuntimeService(ds);

            // (a) 顶层非 JSON 对象调用 impactScopeFromJson：不清空已有第 D 级库表，直接抛 FORMAT_STRUCTURE_INVALID
            assertUnitError(
                    UnitErrorCode.FORMAT_STRUCTURE_INVALID,
                    () -> service.impactScopeFromJson(NF.arrayNode().add(1), false)
            );
            assertThat(GuideStateExporter.read(ds)).isEqualTo(seededBefore);

            // (b) answer_doc 非字符串 vs 带起止区间
            ObjectNode nonStringDocBody = NF.objectNode()
                    .put("instance_id", "r03")
                    .put("problem_id", "p1")
                    .put("answer_doc", 123)
                    .put("question_text", "问题文本");
            nonStringDocBody.set("fake_ai", emptyFakeAiJson());
            assertUnitError(
                    UnitErrorCode.MATERIAL_POSITION_INVALID,
                    () -> service.impactScopeFromJson(nonStringDocBody, true)
            );

            assertUnitError(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    () -> service.impactScope(
                            "r03", "p1", null, "src/d3/1~4", "合法问题", null, null,
                            call -> {
                                throw new AssertionError("第 2 层拦截不应调用后端");
                            }
                    )
            );

            // (c) question_text 含换行控制字符、model_instance / prompt_version 格式非法
            assertUnitError(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    () -> service.impactScope(
                            "r03", "p1", null, "src/d3", "含换行\n的问题", null, null,
                            call -> {
                                throw new AssertionError("不应调用后端");
                            }
                    )
            );
            assertUnitError(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    () -> service.impactScope(
                            "r03", "p1", null, "src/d3", "合法问题", "bad model key!", null,
                            call -> {
                                throw new AssertionError("不应调用后端");
                            }
                    )
            );
            assertUnitError(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    () -> service.impactScope(
                            "r03", "p1", null, "src/d3", "合法问题", null, "bad/version",
                            call -> {
                                throw new AssertionError("不应调用后端");
                            }
                    )
            );

            // (d) asking_field 在宿主类型中已声明（name），但不属于当前问题 p1 的待引导字段集合（is_member） -> FORMAT_VALUE_INVALID
            assertUnitError(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    () -> service.impactScope(
                            "r03", "p1", "name", "src/d3", "合法问题", null, null,
                            call -> {
                                throw new AssertionError("不应调用后端");
                            }
                    )
            );

            // (e) answer_doc 指向 "原始数据" src/d1（而非 "用户补充"）-> FORMAT_VALUE_INVALID
            assertUnitError(
                    UnitErrorCode.FORMAT_VALUE_INVALID,
                    () -> service.impactScope(
                            "r03", "p1", null, "src/d1", "合法问题", null, null,
                            call -> {
                                throw new AssertionError("不应调用后端");
                            }
                    )
            );

            // (f) answer_doc:"src/d2" 已被既有 a1 占用，且同时传入不存在的 model_instance -> 第 3 层 ⑦ STORAGE_CONFLICT 抢占 ⑧ MODEL_INSTANCE_NOT_FOUND
            assertUnitError(
                    UnitErrorCode.STORAGE_CONFLICT,
                    () -> service.impactScope(
                            "r03", "p1", null, "src/d2", "合法问题", "missing-model", null,
                            call -> {
                                throw new AssertionError("不应调用后端");
                            }
                    )
            );
            assertThat(GuideStateExporter.read(ds))
                    .as("上述全部第 1–3 层与 STORAGE_CONFLICT 错误后库表必须零改动")
                    .isEqualTo(seededBefore);

            // (g) 调用期 AI 输出 evidence_quotes 取自原文档 src/d1（"云帆团队"）而不在当次 [src/d3] 内 ->
            //     报 AI_OUTPUT_INVALID，提交 1 条 FAILED ai_call_log，annotations 保持原 1 条不变
            assertUnitError(
                    UnitErrorCode.AI_OUTPUT_INVALID,
                    () -> service.impactScope(
                            "r03",
                            "p1",
                            null,
                            "src/d3",
                            "请确认杜甫是否为会员？",
                            null,
                            null,
                            call -> new BackendReply.ReplyText("""
                                    {
                                      "propagate": true,
                                      "target_position": "inst/s1[r01]",
                                      "evidence_quotes": ["云帆团队"],
                                      "reason": "引文来自原始文档src/d1而非当次src/d3"
                                    }
                                    """)
                    )
            );
            ObjectNode afterOutOfScopeErr = GuideStateExporter.read(ds);
            assertThat(afterOutOfScopeErr.get("annotations")).isEqualTo(seededBefore.get("annotations"));
            assertThat(afterOutOfScopeErr.get("instances")).isEqualTo(seededBefore.get("instances"));
            assertThat(afterOutOfScopeErr.get("material_docs")).isEqualTo(seededBefore.get("material_docs"));
            assertThat(afterOutOfScopeErr.get("ai_call_logs"))
                    .hasSize(seededBefore.get("ai_call_logs").size() + 1);
            JsonNode lastFailedLog = afterOutOfScopeErr.get("ai_call_logs")
                    .get(afterOutOfScopeErr.get("ai_call_logs").size() - 1);
            assertThat(lastFailedLog.path("status").textValue()).isEqualTo("FAILED");
            assertThat(lastFailedLog.path("error_message").textValue()).isEqualTo("AI_OUTPUT_INVALID");

            // (h) 编程式正向调用：evidence_quotes 含两条相同引文时在 [src/d3] 唯一定位并按首次出现顺序保序去重落表 a2
            ImpactScopeResult okProg = service.impactScope(
                    "r03",
                    "p1",
                    null,
                    "src/d3",
                    "请确认杜甫是否为会员？",
                    null,
                    null,
                    call -> new BackendReply.ReplyText("""
                            {
                              "propagate": true,
                              "target_position": "inst/s1[r01]",
                              "evidence_quotes": ["将团队名称更名为星云", "将团队名称更名为星云"],
                              "reason": "补充回答涉及团队层调整"
                            }
                            """)
            );
            assertThat(okProg.propagate()).isTrue();
            assertThat(okProg.regenStartInstanceId()).isEqualTo("r01");
            assertThat(okProg.regenStartPosition()).isEqualTo("inst/s1[r01]");
            assertThat(okProg.annotation().annotationId()).isEqualTo("a2");
            assertThat(okProg.annotation().impactStatus()).isEqualTo(AnnotationImpactStatus.PROPAGATED);
            assertThat(okProg.annotation().evidencePositions()).hasSize(1);
            assertThat(okProg.annotation().regenStartInstanceId()).isNull();
            assertThat(okProg.annotation().newStartInstanceId()).isNull();
            assertThat(RunStateExpectation.actualFieldNames(okProg.toJson()))
                    .containsExactly("annotation", "propagate", "regen_start_instance_id", "regen_start_position");
        }

        // 3.3 跨执行 ai_cache 命中终点重绑定数据库物理核验（验证 TC-RUN-IMPACT-023 执行后 ai_cache.response_json 原记录保持 [r90] 只读未改）
        CaseGroupFile.CaseItem cacheRebindCase = byId.get("TC-RUN-IMPACT-023");
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            GuideStateSeeder.seed(ds, cacheRebindCase.input().get("state"), true, UnitErrorCode.CAP_IMPACT_SCOPE);
            String beforeCacheJson = querySingleAiCacheResponseJson(ds);
            assertThat(beforeCacheJson).contains("r90");

            AtomicInteger backendInvocations = new AtomicInteger();
            UnitRuntimeService service = new UnitRuntimeService(ds);
            ImpactScopeResult reboundRes = service.impactScope(
                    cacheRebindCase.input().get("instance_id").textValue(),
                    cacheRebindCase.input().get("problem_id").textValue(),
                    cacheRebindCase.input().has("asking_field")
                            ? cacheRebindCase.input().get("asking_field").textValue()
                            : null,
                    cacheRebindCase.input().get("answer_doc").textValue(),
                    cacheRebindCase.input().get("question_text").textValue(),
                    null,
                    null,
                    call -> {
                        backendInvocations.incrementAndGet();
                        throw new AssertionError("跨执行命中 ai_cache 时不应调用后端");
                    }
            );
            assertThat(backendInvocations.get()).isZero();
            assertThat(reboundRes.propagate()).isTrue();
            assertThat(reboundRes.regenStartInstanceId()).isEqualTo("r01");
            assertThat(reboundRes.annotation().targetInstanceId()).isEqualTo("r01");
            assertThat(reboundRes.annotation().targetPosition()).isEqualTo("inst/s1[r01]");
            assertThat(querySingleAiCacheResponseJson(ds))
                    .as("ai_cache.response_json 原缓存行必须保持只读不变")
                    .isEqualTo(beforeCacheJson);
        }

        // 3.4 编程式第 2 层入参与 ImpactScopeResult 值对象构造守卫反例
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            UnitRuntimeService service = new UnitRuntimeService(session.dataSource());
            AiInvocationBackend dummyBackend = call -> new BackendReply.ReplyText("{}");
            assertThatThrownBy(() -> service.impactScope("r01", "p1", null, "src/d2", "问题", null, null, null))
                    .isInstanceOf(NullPointerException.class);
            assertUnitError(
                    UnitErrorCode.INSTANCE_ID_INVALID,
                    () -> service.impactScope("bad-id", "p1", null, "src/d2", "问题", null, null, dummyBackend)
            );
            assertUnitError(
                    UnitErrorCode.PROBLEM_ID_INVALID,
                    () -> service.impactScope("r01", "p0", null, "src/d2", "问题", null, null, dummyBackend)
            );
            assertUnitError(
                    UnitErrorCode.IDENTIFIER_INVALID,
                    () -> service.impactScope("r01", "p1", "1bad", "src/d2", "问题", null, null, dummyBackend)
            );
            assertUnitError(
                    UnitErrorCode.MATERIAL_POSITION_INVALID,
                    () -> service.impactScope("r01", "p1", null, null, "问题", null, null, dummyBackend)
            );
        }

        AnnotationRowSnapshot annWithRegenIds = new AnnotationRowSnapshot(
                "a1", 1, "r01", "r02", "inst/s1[r01]/m[r02]", "age", "p1", "src/d2",
                "请问年龄？", AnnotationImpactStatus.NO_PROPAGATE,
                null, null, null, "仅涉及自身", "r02", "r03"
        );
        assertThatThrownBy(() -> new ImpactScopeResult(annWithRegenIds, false, "r02", "inst/s1[r01]/m[r02]"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("regenStartInstanceId");

        AnnotationRowSnapshot annNoProp = new AnnotationRowSnapshot(
                "a1", 1, "r01", "r02", "inst/s1[r01]/m[r02]", "age", "p1", "src/d2",
                "请问年龄？", AnnotationImpactStatus.NO_PROPAGATE,
                null, null, null, "仅涉及自身", null, null
        );
        assertThatThrownBy(() -> new ImpactScopeResult(annNoProp, true, "r02", "inst/s1[r01]/m[r02]"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ImpactScopeResult(annNoProp, false, "r99", "inst/s1[r01]/m[r02]"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // =========================================================================
    // 局部沙盒注册表与辅助方法（内部类不以 Test 结尾，符合 DEC-20261220-02）
    // =========================================================================

    private static CapabilityRegistry buildLocalLayer7Registry() {
        CapabilityRegistry.Builder builder = CapabilityRegistry.builder();
        UnitCapabilities.registerAll(builder, H2SandboxDatabase::open);

        CapabilityHandler impactScopeHandler = (input, ctx) ->
                LocalImpactScopeSandboxAdapter.execute(input, ctx);
        builder.register(new RegisteredCapability(
                CapabilityLayer.RUNTIME_UNIT,
                UnitErrorCode.CAP_IMPACT_SCOPE,
                "人工补充回答影响范围判定与注解落表运行单元（子目标 2/4 局部沙盒验证）",
                InputFormat.JSON,
                "{\"annotation\": …, \"propagate\": …, \"regen_start_instance_id\": …, \"regen_start_position\": …}",
                List.of("TC-RUN-IMPACT"),
                impactScopeHandler,
                null,
                null,
                null,
                GuideStateExpectation.forCapability(UnitErrorCode.CAP_IMPACT_SCOPE)
        ));
        return builder.build();
    }

    private static final class LocalImpactScopeSandboxAdapter {

        private LocalImpactScopeSandboxAdapter() {
        }

        static JsonNode execute(JsonNode input, CallContext ctx) {
            if (input == null || !input.isObject()) {
                ObjectNode empty = GuideStateExporter.emptyState();
                attachUnitStates(ctx, empty, empty.deepCopy());
                return errorJson(UnitErrorCode.FORMAT_STRUCTURE_INVALID);
            }

            boolean hasState = input.has("state");
            JsonNode stateNode = input.get("state");
            ObjectNode body = ((ObjectNode) input).deepCopy();
            body.remove("state");

            try (SandboxSession session = H2SandboxDatabase.open(true)) {
                DataSource ds = session.dataSource();
                ObjectNode before;
                try {
                    before = GuideStateSeeder.seed(ds, stateNode, hasState, UnitErrorCode.CAP_IMPACT_SCOPE);
                } catch (StateRejectedException ex) {
                    throw new CapabilityInputException("前置 state 不合规: " + ex.getMessage(), ex);
                }

                JsonNode response;
                try {
                    ImpactScopeResult result = new UnitRuntimeService(ds).impactScopeFromJson(body, hasState);
                    ObjectNode okRoot = NF.objectNode();
                    okRoot.set("ok", result.toJson());
                    response = okRoot;
                } catch (UnitException ex) {
                    response = errorJson(ex.errorCode());
                } catch (StateRejectedException ex) {
                    throw new CapabilityInputException("前置 state 运行态不合规: " + ex.getMessage(), ex);
                }

                ObjectNode after = GuideStateExporter.read(ds);
                attachUnitStates(ctx, before, after);
                return response;
            } catch (SQLException ex) {
                throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
            }
        }

        private static ObjectNode errorJson(UnitErrorCode code) {
            UnitErrorCode.requireAllowed(UnitErrorCode.CAP_IMPACT_SCOPE, code);
            ObjectNode root = NF.objectNode();
            root.put("error", code.name());
            return root;
        }

        private static void attachUnitStates(CallContext ctx, ObjectNode before, ObjectNode after) {
            ObjectNode attachment = NF.objectNode();
            attachment.set("before", before);
            attachment.set("after", after);
            ctx.attach(UnitStateExpectation.STATE_ATTACHMENT, attachment);
        }
    }

    private static FieldStateSnapshot findField(me.mzj.baton.lang.inst.InstanceSnapshot inst, String fieldIdent) {
        return inst.fields().stream()
                .filter(f -> fieldIdent.equals(f.field()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到字段: " + fieldIdent));
    }

    private static JsonNode extractInputJsonFromPrompt(String promptText) {
        try {
            int braceIdx = promptText.indexOf('{');
            assertThat(braceIdx).isGreaterThanOrEqualTo(0);
            return MAPPER.readTree(promptText.substring(braceIdx));
        } catch (Exception ex) {
            throw new AssertionError("解析提示词内嵌 JSON 失败: " + ex.getMessage(), ex);
        }
    }

    private static ObjectNode emptyFakeAiJson() {
        ObjectNode node = NF.objectNode();
        node.put("format", "baton-fake-ai/1");
        node.putArray("steps");
        return node;
    }

    private static String querySingleAiCacheResponseJson(DataSource ds) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT response_json FROM ai_cache");
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            String json = rs.getString(1);
            assertThat(rs.next()).isFalse();
            return json;
        }
    }

    private static void assertUnitError(UnitErrorCode expected, Runnable runnable) {
        assertThatThrownBy(runnable::run)
                .isInstanceOf(UnitException.class)
                .satisfies(ex -> assertThat(((UnitException) ex).errorCode()).isEqualTo(expected));
    }
}
