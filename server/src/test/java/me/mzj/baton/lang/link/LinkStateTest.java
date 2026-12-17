package me.mzj.baton.lang.link;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.state.LinkStateExpectation;
import me.mzj.baton.lang.link.state.LinkStateExpectation.Mismatch;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 阶段 3.1 H2 反向约束核对、前置 {@code state} 9 类反例（配合法落后版本/多版本正例）与
 * {@link LinkStateExpectation} 5 类后状态变异反例单元测试。
 */
class LinkStateTest {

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
    void runExecutionConstraintsAndRollbackAtomicityPassOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = RunExecutionConstraintVerification.verifyAll(sandbox.dataSource(), "H2");
            assertThat(summary).contains("H2 运行表反向约束与回滚原子性核对全部通过");
        }
    }

    @Test
    void stateSeederAcceptsValidOutdatedAndMultiVersionFinalizedTreeOutOfTopologicalOrder() throws Exception {
        // mid@1 排在依赖它的 base@1 之前（考验版本级外键拓扑排序），且 mid@1 引用落后版本 base@1，
        // top@1 同时引用 mid@1 与 base@2（含 L2 版本冲突树，验证不误启用整树 V6 与草稿级 V3 最新版本限制）
        String validComplexState = """
                {
                  "finalized": [
                    {
                      "identifier": "def/p/mid",
                      "version": 1,
                      "name": "中层锁旧版",
                      "sentence": "{b}",
                      "fields": [
                        {
                          "identifier": "b",
                          "name": "底一",
                          "quantity": "必填",
                          "type": "def/p/base@1",
                          "arguments": [
                            { "param": "p1", "value": "\\"固定\\"" }
                          ]
                        }
                      ]
                    },
                    {
                      "identifier": "def/p/base",
                      "version": 1,
                      "deprecated": true,
                      "name": "底座",
                      "params": [
                        { "identifier": "p1", "name": "参一", "quantity": "必填", "type": "def/core/text" }
                      ],
                      "sentence": "{v}",
                      "fields": [
                        {
                          "identifier": "v",
                          "name": "值",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "值",
                          "field_checks": [
                            { "scope": "本身", "form": "表达式", "content": "{v} 等于 {$p1}" }
                          ]
                        }
                      ]
                    },
                    {
                      "identifier": "def/p/base",
                      "version": 2,
                      "name": "底座二版",
                      "params": [
                        { "identifier": "p1", "name": "参一", "quantity": "必填", "type": "def/core/text" },
                        { "identifier": "p2", "name": "参二", "quantity": "可选", "type": "def/core/text" }
                      ],
                      "sentence": "{v}",
                      "fields": [
                        {
                          "identifier": "v",
                          "name": "值",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "值",
                          "field_checks": [
                            { "scope": "本身", "form": "自然语言", "content": "参考 {$p1} 与 {$p2}" }
                          ]
                        }
                      ]
                    },
                    {
                      "identifier": "def/p/top",
                      "version": 1,
                      "name": "顶层跨两版",
                      "sentence": "{m}，{b2}",
                      "fields": [
                        { "identifier": "m", "name": "中", "quantity": "必填", "type": "def/p/mid@1" },
                        {
                          "identifier": "b2",
                          "name": "底二",
                          "quantity": "必填",
                          "type": "def/p/base@2",
                          "arguments": [
                            { "param": "p1", "value": "\\"一\\"" },
                            { "param": "p2", "value": "\\"二\\"" }
                          ]
                        }
                      ]
                    }
                  ],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/p/mid@1", "status": "已结束", "outcome": "已作废", "superseded_by": "r02" },
                    { "execution_id": "r02", "stage": "s1", "entry_type": "def/p/top@1", "status": "已创建" }
                  ]
                }
                """;

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            ObjectNode seeded = LinkStateSeeder.seed(
                    sandbox.dataSource(),
                    MAPPER.readTree(validComplexState),
                    true,
                    LinkCapabilities.GET_EXECUTION
            );
            assertThat(seeded.path("library").path("finalized")).hasSize(4);
            assertThat(seeded.path("allocated_ids"))
                    .extracting(JsonNode::asText)
                    .containsExactly("r01", "r02");
            assertThat(seeded.path("executions")).hasSize(2);
        }
    }

    @Test
    void stateSeederRejectsAllNineCategoriesOfInvalidPreStatesAndPropagatesCapabilityInputException()
            throws Exception {
        List<InvalidStateCase> cases = List.of(
                // 1. "state": null 及 "state": []
                new InvalidStateCase("1a-state-null", LinkCapabilities.ALLOCATE_ID, "null"),
                new InvalidStateCase("1b-state-array", LinkCapabilities.ALLOCATE_ID, "[]"),

                // 2. state 含未知顶层键 "extra"
                new InvalidStateCase("2-unknown-top-key", LinkCapabilities.ALLOCATE_ID, "{\"extra\": 1}"),

                // 3. 在 3.1 全部 4 个能力下携带 "corrupted_finalized": [] 或非空 corrupted_finalized
                new InvalidStateCase("3a-corrupted-empty-alloc", LinkCapabilities.ALLOCATE_ID,
                        "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("3b-corrupted-empty-create", LinkCapabilities.CREATE_EXECUTION,
                        "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("3c-corrupted-empty-get", LinkCapabilities.GET_EXECUTION,
                        "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("3d-corrupted-nonempty-void", LinkCapabilities.VOID_EXECUTION,
                        "{\"corrupted_finalized\": [" + MINIMAL_ITEM_V1 + "]}"),

                // 4. state.executions[*] 携带 "plan"（涵盖 "已创建" 与 "已就绪" 状态，验证 DEC-20261217-02）
                new InvalidStateCase("4a-plan-on-created", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": {} }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("4b-plan-on-planned", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪", "plan": { "format": "baton-plan/1" } }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),

                // 5. state.finalized 违反单类型 S 组规则（S1、S7、S10、S12、S20 共 5 类反例）
                new InvalidStateCase("5a-violate-S1", LinkCapabilities.CREATE_EXECUTION, """
                        {
                          "finalized": [{
                            "identifier": "def/s/bad_s1",
                            "version": 1,
                            "name": "违反S1",
                            "sentence": "没有写字段槽位。",
                            "fields": [
                              { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("5b-violate-S7", LinkCapabilities.CREATE_EXECUTION, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/s/callee",
                              "version": 1,
                              "name": "带参被调",
                              "params": [
                                { "identifier": "req", "name": "必传参", "quantity": "必填", "type": "def/core/text" }
                              ],
                              "sentence": "{v}",
                              "fields": [
                                {
                                  "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值",
                                  "field_checks": [{ "scope": "本身", "form": "自然语言", "content": "用 {$req}" }]
                                }
                              ]
                            },
                            {
                              "identifier": "def/s/caller",
                              "version": 1,
                              "name": "漏传参违反S7",
                              "sentence": "{c}",
                              "fields": [
                                { "identifier": "c", "name": "子", "quantity": "必填", "type": "def/s/callee@1" }
                              ]
                            }
                          ]
                        }
                        """),
                new InvalidStateCase("5c-violate-S10", LinkCapabilities.CREATE_EXECUTION, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/s/byref_callee",
                              "version": 1,
                              "name": "按引用传递参数类型",
                              "params": [
                                { "identifier": "pool", "name": "候选池", "quantity": "列表", "type": "def/core/text" }
                              ],
                              "sentence": "{pick}",
                              "fields": [
                                { "identifier": "pick", "name": "选用", "quantity": "必填", "ref_target": "$pool", "description": "引用列表参数" }
                              ]
                            },
                            {
                              "identifier": "def/s/byref_caller",
                              "version": 1,
                              "name": "传集合违反S10",
                              "sentence": "{sub}",
                              "fields": [
                                {
                                  "identifier": "sub",
                                  "name": "下层",
                                  "quantity": "必填",
                                  "type": "def/s/byref_callee@1",
                                  "arguments": [
                                    { "param": "pool", "value": "{\\"甲\\", \\"乙\\"}" }
                                  ]
                                }
                              ]
                            }
                          ]
                        }
                        """),
                new InvalidStateCase("5d-violate-S12", LinkCapabilities.CREATE_EXECUTION, """
                        {
                          "finalized": [{
                            "identifier": "def/s/bad_s12",
                            "version": 1,
                            "name": "违反S12",
                            "sentence": "{x}",
                            "fields": [
                              {
                                "identifier": "x", "name": "文本", "quantity": "必填", "type": "def/core/text", "description": "文本",
                                "field_checks": [{ "scope": "本身", "form": "表达式", "content": "{x} 不高于 10" }]
                              }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("5e-violate-S20", LinkCapabilities.CREATE_EXECUTION, """
                        {
                          "finalized": [{
                            "identifier": "def/s/bad_s20",
                            "version": 1,
                            "name": "违反S20",
                            "params": [
                              { "identifier": "dup", "name": "参数甲", "quantity": "必填", "type": "def/core/text" }
                            ],
                            "sentence": "{dup}",
                            "fields": [
                              {
                                "identifier": "dup", "name": "字段乙", "quantity": "必填", "type": "def/core/text", "description": "与参数同名",
                                "field_checks": [{ "scope": "本身", "form": "自然语言", "content": "用到 {$dup}" }]
                              }
                            ]
                          }]
                        }
                        """),

                // 6. state.finalized 版本号不从 1 开始、跳号（1, 3）或同列表降序（2, 1）
                new InvalidStateCase("6a-ver-starts-at-2", LinkCapabilities.ALLOCATE_ID, """
                        {
                          "finalized": [{
                            "identifier": "def/v/item", "version": 2, "name": "项", "sentence": "{x}",
                            "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                          }]
                        }
                        """),
                new InvalidStateCase("6b-ver-gap-1-3", LinkCapabilities.ALLOCATE_ID, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/v/item", "version": 1, "name": "项一", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            },
                            {
                              "identifier": "def/v/item", "version": 3, "name": "项三", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            }
                          ]
                        }
                        """),
                new InvalidStateCase("6c-ver-descending-2-1", LinkCapabilities.ALLOCATE_ID, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/v/item", "version": 2, "name": "项二", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            },
                            {
                              "identifier": "def/v/item", "version": 1, "name": "项一", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            }
                          ]
                        }
                        """),

                // 7. 版本级外键循环依赖（a@1 <-> b@1）及版本级无环但最新定稿版本存在类型级环（a@1 无依赖，b@1 -> a@1，a@2 -> b@1）
                new InvalidStateCase("7a-version-fk-cycle", LinkCapabilities.ALLOCATE_ID, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/cyc/a", "version": 1, "name": "甲", "sentence": "{b}",
                              "fields": [{ "identifier": "b", "name": "乙", "quantity": "必填", "type": "def/cyc/b@1" }]
                            },
                            {
                              "identifier": "def/cyc/b", "version": 1, "name": "乙", "sentence": "{a}",
                              "fields": [{ "identifier": "a", "name": "甲", "quantity": "必填", "type": "def/cyc/a@1" }]
                            }
                          ]
                        }
                        """),
                new InvalidStateCase("7b-latest-type-cycle", LinkCapabilities.ALLOCATE_ID, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/cyc/a", "version": 1, "name": "甲一", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            },
                            {
                              "identifier": "def/cyc/b", "version": 1, "name": "乙一", "sentence": "{a}",
                              "fields": [{ "identifier": "a", "name": "甲", "quantity": "必填", "type": "def/cyc/a@1" }]
                            },
                            {
                              "identifier": "def/cyc/a", "version": 2, "name": "甲二回指乙", "sentence": "{b}",
                              "fields": [{ "identifier": "b", "name": "乙", "quantity": "必填", "type": "def/cyc/b@1" }]
                            }
                          ]
                        }
                        """),

                // 8. state.allocated_ids 含非法词法（"r_01"、"1r"、超 32 字符）或重复标识
                new InvalidStateCase("8a-alloc-underscore", LinkCapabilities.ALLOCATE_ID,
                        "{\"allocated_ids\": [\"r_01\"]}"),
                new InvalidStateCase("8b-alloc-digit-prefix", LinkCapabilities.ALLOCATE_ID,
                        "{\"allocated_ids\": [\"1r\"]}"),
                new InvalidStateCase("8c-alloc-over-32", LinkCapabilities.ALLOCATE_ID,
                        "{\"allocated_ids\": [\"r01234567890123456789012345678901\"]}"),
                new InvalidStateCase("8d-alloc-duplicate", LinkCapabilities.ALLOCATE_ID,
                        "{\"allocated_ids\": [\"r01\", \"r01\"]}"),

                // 9. state.executions 各项违规
                new InvalidStateCase("9a-root-id-mismatch", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "root_instance_id": "r02", "stage": "s1", "entry_type": "def/a/item@1" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("9b-entry-only-draft", LinkCapabilities.GET_EXECUTION, """
                        {
                          "designs": [{
                            "name": "仅草稿设计",
                            "types": [{
                              "identifier": "def/a/only_draft", "name": "草稿", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            }]
                          }],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/only_draft@1" }
                          ]
                        }
                        """),
                new InvalidStateCase("9c-non-ended-with-outcome", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "执行中", "outcome": "完成" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("9d-completed-with-superseded", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "完成", "superseded_by": "r02" },
                            { "execution_id": "r02", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("9e-superseded-self", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "已作废", "superseded_by": "r01" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("9f-superseded-missing", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "allocated_ids": ["r99"],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "已作废", "superseded_by": "r99" }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1))
        );

        CapabilityRegistry registry = DefaultCapabilities.registry();
        for (InvalidStateCase tc : cases) {
            JsonNode stateNode = MAPPER.readTree(tc.stateJson());
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                assertThatThrownBy(() -> LinkStateSeeder.seed(
                        sandbox.dataSource(), stateNode, true, tc.capability()))
                        .as("反例 [" + tc.label() + "] LinkStateSeeder.seed 必须抛出 StateRejectedException")
                        .isInstanceOf(StateRejectedException.class);
            }

            ObjectNode fullInput = MAPPER.createObjectNode();
            fullInput.set("state", stateNode);
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(tc.capability(), fullInput))
                    .as("反例 [" + tc.label() + "] 经 LinkCapabilities 调用必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    @Test
    void postStateExpectationCatchesAllFiveCategoriesOfStateAndResponseMutations() throws Exception {
        ObjectNode baseBefore = buildBaselineExportedState();

        // 1. after.library 被篡改（新增设计）
        ObjectNode okAlloc1 = (ObjectNode) MAPPER.readTree("{\"ok\": {\"ids\": [\"r03\"]}}");
        ObjectNode validAfterAlloc1 = baseBefore.deepCopy();
        ((ArrayNode) validAfterAlloc1.get("allocated_ids")).add("r03");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.ALLOCATE_ID, MAPPER.createObjectNode(), okAlloc1, baseBefore, validAfterAlloc1))
                .isEmpty();

        ObjectNode mutatedLibAfter = validAfterAlloc1.deepCopy();
        ((ArrayNode) mutatedLibAfter.path("library").path("designs"))
                .add(MAPPER.readTree("{\"name\": \"偷加设计\", \"status\": \"进行中\"}"));
        Optional<Mismatch> m1 = LinkStateExpectation.verify(
                LinkCapabilities.ALLOCATE_ID, MAPPER.createObjectNode(), okAlloc1, baseBefore, mutatedLibAfter);
        assertThat(m1).isPresent();
        assertThat(m1.get().summary()).contains("类型库状态");

        // 2. link.get_execution 或报错返回 {"error": ...} 后 after.allocated_ids 多出 "r03"
        ObjectNode getOk = (ObjectNode) MAPPER.readTree("""
                {"ok": {"execution": {"execution_id": "r01", "root_instance_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建"}}}
                """);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.GET_EXECUTION, MAPPER.createObjectNode(), getOk, baseBefore, validAfterAlloc1))
                .isPresent();

        ObjectNode errResp = (ObjectNode) MAPPER.readTree("{\"error\": \"STORAGE_CONFLICT\"}");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.CREATE_EXECUTION, MAPPER.createObjectNode(), errResp, baseBefore, validAfterAlloc1))
                .isPresent();

        // 3. link.allocate_id 返回了 before.allocated_ids 中已存在的标识（违反 G3），或 after.allocated_ids 漏记新标识
        ObjectNode reusedAllocResp = (ObjectNode) MAPPER.readTree("{\"ok\": {\"ids\": [\"r01\"]}}");
        ObjectNode reusedAfter = baseBefore.deepCopy();
        ((ArrayNode) reusedAfter.get("allocated_ids")).add("r01");
        Optional<Mismatch> m3a = LinkStateExpectation.verify(
                LinkCapabilities.ALLOCATE_ID, MAPPER.createObjectNode(), reusedAllocResp, baseBefore, reusedAfter);
        assertThat(m3a).isPresent();
        assertThat(m3a.get().summary()).contains("G3");

        Optional<Mismatch> m3b = LinkStateExpectation.verify(
                LinkCapabilities.ALLOCATE_ID, MAPPER.createObjectNode(), okAlloc1, baseBefore, baseBefore.deepCopy());
        assertThat(m3b).isPresent();

        // 4. link.create_execution 后 after.allocated_ids 未追加 execution_id、或 after.executions 漏记记录、或 root_instance_id != execution_id
        ObjectNode createOk = (ObjectNode) MAPPER.readTree("""
                {"ok": {"execution": {"execution_id": "r03", "root_instance_id": "r03", "stage": "s2", "entry_type": "def/a/item@1", "status": "已创建"}}}
                """);
        ObjectNode validAfterCreate = baseBefore.deepCopy();
        ((ArrayNode) validAfterCreate.get("allocated_ids")).add("r03");
        ((ArrayNode) validAfterCreate.get("executions")).add(createOk.path("ok").path("execution").deepCopy());
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.CREATE_EXECUTION, MAPPER.createObjectNode(), createOk, baseBefore, validAfterCreate))
                .isEmpty();

        ObjectNode missingAllocAfterCreate = validAfterCreate.deepCopy();
        ((ArrayNode) missingAllocAfterCreate.get("allocated_ids")).remove(2);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.CREATE_EXECUTION, MAPPER.createObjectNode(), createOk, baseBefore, missingAllocAfterCreate))
                .isPresent();

        ObjectNode missingExecAfterCreate = validAfterCreate.deepCopy();
        ((ArrayNode) missingExecAfterCreate.get("executions")).remove(2);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.CREATE_EXECUTION, MAPPER.createObjectNode(), createOk, baseBefore, missingExecAfterCreate))
                .isPresent();

        ObjectNode badRootIdCreateResp = createOk.deepCopy();
        ((ObjectNode) badRootIdCreateResp.path("ok").path("execution")).put("root_instance_id", "r99");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.CREATE_EXECUTION, MAPPER.createObjectNode(), badRootIdCreateResp, baseBefore, validAfterCreate))
                .isPresent();

        // 5. link.void_execution 后删除原记录（违反 V9）、删除 allocated_ids（违反 G3）、篡改 stage / entry_type、或改变 executions[*] 规范键序
        ObjectNode voidOk = (ObjectNode) MAPPER.readTree("""
                {"ok": {"execution": {"execution_id": "r01", "root_instance_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已结束", "outcome": "已作废", "superseded_by": "r02"}}}
                """);
        ObjectNode validAfterVoid = baseBefore.deepCopy();
        ((ArrayNode) validAfterVoid.get("executions")).set(0, voidOk.path("ok").path("execution").deepCopy());
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidOk, baseBefore, validAfterVoid))
                .isEmpty();

        // 5a. 删除了原执行记录（违反 V9）
        ObjectNode deletedExecAfterVoid = validAfterVoid.deepCopy();
        ((ArrayNode) deletedExecAfterVoid.get("executions")).remove(0);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidOk, baseBefore, deletedExecAfterVoid))
                .isPresent();

        // 5b. 删除了 allocated_ids（违反 G3）
        ObjectNode deletedIdAfterVoid = validAfterVoid.deepCopy();
        ((ArrayNode) deletedIdAfterVoid.get("allocated_ids")).remove(0);
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidOk, baseBefore, deletedIdAfterVoid))
                .isPresent();

        // 5c. 偷偷篡改了原记录的 stage
        ObjectNode tamperedStageAfterVoid = validAfterVoid.deepCopy();
        ((ObjectNode) tamperedStageAfterVoid.path("executions").get(0)).put("stage", "tampered_stage");
        assertThat(LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidOk, baseBefore, tamperedStageAfterVoid))
                .isPresent();

        // 5d. 值完全相同但打乱了 executions[0] 的规范键序（status 排在 execution_id 之前）
        ObjectNode wrongKeyOrderAfterVoid = validAfterVoid.deepCopy();
        ObjectNode scrambledExec = MAPPER.createObjectNode();
        scrambledExec.put("status", "已结束");
        scrambledExec.put("outcome", "已作废");
        scrambledExec.put("execution_id", "r01");
        scrambledExec.put("root_instance_id", "r01");
        scrambledExec.put("stage", "s1");
        scrambledExec.put("entry_type", "def/a/item@1");
        scrambledExec.put("superseded_by", "r02");
        ((ArrayNode) wrongKeyOrderAfterVoid.get("executions")).set(0, scrambledExec);
        Optional<Mismatch> m5d = LinkStateExpectation.verify(
                LinkCapabilities.VOID_EXECUTION, MAPPER.createObjectNode(), voidOk, baseBefore, wrongKeyOrderAfterVoid);
        assertThat(m5d).isPresent();
        assertThat(m5d.get().summary()).contains("键序");
    }

    private static ObjectNode buildBaselineExportedState() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            LinkStateSeeder.seed(sandbox.dataSource(), MAPPER.readTree("""
                    {
                      "finalized": [%s],
                      "allocated_ids": ["r01", "r02"],
                      "executions": [
                        { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" },
                        { "execution_id": "r02", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建" }
                      ]
                    }
                    """.formatted(MINIMAL_ITEM_V1)), true, LinkCapabilities.VOID_EXECUTION);
            return LinkStateExporter.read(sandbox.dataSource());
        }
    }

    private record InvalidStateCase(String label, String capability, String stateJson) {
    }
}
