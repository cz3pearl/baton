package me.mzj.baton.lang.link;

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
import me.mzj.baton.lang.cases.LinkCapabilities;
import me.mzj.baton.lang.db.DbStorageErrorCode;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.library.state.StateRejectedException;
import me.mzj.baton.lang.link.state.LinkStateExpectation;
import me.mzj.baton.lang.link.state.LinkStateExpectation.Mismatch;
import me.mzj.baton.lang.link.state.LinkStateExporter;
import me.mzj.baton.lang.link.state.LinkStateSeeder;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.LanguageVersion;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 阶段 3.1/3.2 H2 反向约束核对、{@code TC-LINK} 全量 38 条用例逐字节规范键序核对、
 * {@code state.corrupted_finalized} 混合拓扑落库读回往返、前置 {@code state} 全类反例与
 * {@link LinkStateExpectation} 后状态及 {@code link.check} 全部 5 组固定键序变异反例单元测试。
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

                // 3. 在 3.1 全部 4 个能力及 3.3 的 link.get_plan 下携带 "corrupted_finalized": [] 或非空 corrupted_finalized
                new InvalidStateCase("3a-corrupted-empty-alloc", LinkCapabilities.ALLOCATE_ID,
                        "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("3b-corrupted-empty-create", LinkCapabilities.CREATE_EXECUTION,
                        "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("3c-corrupted-empty-get", LinkCapabilities.GET_EXECUTION,
                        "{\"corrupted_finalized\": []}"),
                new InvalidStateCase("3d-corrupted-nonempty-void", LinkCapabilities.VOID_EXECUTION,
                        "{\"corrupted_finalized\": [" + MINIMAL_ITEM_V1 + "]}"),
                new InvalidStateCase("3e-corrupted-empty-get-plan", LinkCapabilities.GET_PLAN,
                        "{\"corrupted_finalized\": []}"),

                // 4. state.executions[*] 在 "已创建" 态携带 "plan" 或在 "已就绪" 态携带残缺不合规 "plan"（验证 DEC-20261217-02）
                new InvalidStateCase("4a-plan-on-created", LinkCapabilities.GET_EXECUTION, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已创建", "plan": {} }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("4b-incomplete-plan-on-planned", LinkCapabilities.GET_EXECUTION, """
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

    @Test
    void tcLinkAll38CasesMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = LinkStateTest.class.getResourceAsStream("/lang/TC-LINK.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-LINK.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-LINK");
        assertThat(group.cases()).hasSize(38);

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
    void stateSeederSupportsMixedCorruptedFinalizedSandwichTopologyAndPreservesFormalWriteGuardrails()
            throws Exception {
        // 故意按打乱拓扑顺序给出：
        // - finalized: root@1 (引用 corrupt_mid@1) -> ver_chain@1 -> leaf@1
        // - corrupted_finalized: corrupt_mid@1 (引用 leaf@1、未定稿参数/字段，且同一条表达式同时含可解析与不可解析类型字面量)
        //   + ver_chain@2 (跨列表同类型连续升版，upgrade_reason="级联", causes=["def/p/leaf@1"])
        String mixedCheckContent = "{code} 不属于 def/p/leaf@1 且 {code} 属于 def/core/text"
                + " 且 {code} 不属于 def/p/missing@9 且 {code} 不属于 def/core/unknown_builtin"
                + " 且 {code} 不属于 def/p/unfin_lit";
        String corruptMidEntryJson = """
                {
                  "identifier": "def/p/corrupt_mid",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "夹心损坏中层",
                  "params": [
                    { "identifier": "up", "name": "未定稿参数", "quantity": "必填", "type": "def/p/unfin_param" }
                  ],
                  "sentence": "{ok_leaf}，{bad_field}，{code}",
                  "fields": [
                    { "identifier": "ok_leaf", "name": "正常叶", "quantity": "必填", "type": "def/p/leaf@1" },
                    { "identifier": "bad_field", "name": "未定稿字段", "quantity": "必填", "type": "def/p/unfin_field", "description": "损坏字段" },
                    {
                      "identifier": "code",
                      "name": "代码",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "description": "代码",
                      "field_checks": [
                        { "scope": "本身", "form": "自然语言", "content": "参考 {$up}" }
                      ]
                    }
                  ],
                  "type_checks": [
                    {
                      "scope": "本身",
                      "form": "表达式",
                      "content": "%s"
                    }
                  ]
                }
                """.formatted(mixedCheckContent);

        String mixedStateJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/p/root",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "夹心正常顶层",
                      "sentence": "{mid}",
                      "fields": [
                        {
                          "identifier": "mid",
                          "name": "中层",
                          "quantity": "必填",
                          "type": "def/p/corrupt_mid@1",
                          "arguments": [
                            { "param": "up", "value": "\\"占位\\"" }
                          ]
                        }
                      ]
                    },
                    {
                      "identifier": "def/p/ver_chain",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "版本链一版",
                      "sentence": "{x}",
                      "fields": [
                        { "identifier": "x", "name": "文本", "quantity": "必填", "type": "def/core/text", "description": "文本" }
                      ]
                    },
                    {
                      "identifier": "def/p/leaf",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "name": "正常底层叶",
                      "sentence": "{v}",
                      "fields": [
                        { "identifier": "v", "name": "叶值", "quantity": "必填", "type": "def/core/text", "description": "叶值" }
                      ]
                    }
                  ],
                  "corrupted_finalized": [
                    %s,
                    {
                      "identifier": "def/p/ver_chain",
                      "version": 2,
                      "upgrade_reason": "级联",
                      "causes": ["def/p/leaf@1"],
                      "deprecated": true,
                      "name": "版本链二版损坏",
                      "sentence": "{x}[，{u} | ，无]",
                      "fields": [
                        { "identifier": "x", "name": "文本", "quantity": "必填", "type": "def/core/text", "description": "文本" },
                        { "identifier": "u", "name": "未定稿槽", "quantity": "可选", "type": "def/p/unfin_v2", "description": "损坏" }
                      ]
                    }
                  ]
                }
                """.formatted(corruptMidEntryJson);

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            ObjectNode seeded = LinkStateSeeder.seed(
                    sandbox.dataSource(),
                    MAPPER.readTree(mixedStateJson),
                    true,
                    LinkCapabilities.CHECK
            );
            JsonNode exportedFin = seeded.path("library").path("finalized");
            assertThat(exportedFin).hasSize(5);
            assertThat(exportedFin)
                    .extracting(n -> n.path("identifier").asText() + "@" + n.path("version").asInt())
                    .containsExactly(
                            "def/p/corrupt_mid@1",
                            "def/p/leaf@1",
                            "def/p/root@1",
                            "def/p/ver_chain@1",
                            "def/p/ver_chain@2"
                    );

            // 验证读回的 corrupt_mid@1 原样保留未定稿参数/字段引用与完整混合表达式原文
            JsonNode exportedMid = exportedFin.get(0);
            assertThat(exportedMid.path("params").get(0).path("type").asText()).isEqualTo("def/p/unfin_param");
            assertThat(exportedMid.path("fields").get(1).path("type").asText()).isEqualTo("def/p/unfin_field");
            assertThat(exportedMid.path("type_checks").get(0).path("content").asText()).isEqualTo(mixedCheckContent);

            // 验证 type_literal_ref 表仅写入了可解析版本字面量（def/p/leaf@1 与 def/core/text），跳过了不可解析字面量
            List<String> storedLiterals = JdbcTransactions.read(sandbox.dataSource(), conn -> {
                String sql = """
                        SELECT lr.literal_text
                        FROM type_literal_ref lr
                        JOIN type_check tc ON tc.id = lr.check_id
                        JOIN type_version tv ON tv.id = tc.version_id
                        JOIN type_def td ON td.id = tv.type_id
                        WHERE td.full_name = 'def/p/corrupt_mid' AND tv.version_no = 1
                        ORDER BY lr.id ASC
                        """;
                List<String> list = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(sql);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(rs.getString(1));
                    }
                }
                return list;
            });
            assertThat(storedLiterals).containsExactly("def/p/leaf@1", "def/core/text");

            // 验证正式 JdbcTypeCatalog.storeFinalizedEntries 写入损坏条目仍抛 REFERENCE_UNRESOLVED（2.2–2.7 防线零退化）
            FinalizedEntryReader.FinalizedEntrySpec corruptAttempt = FinalizedEntryReader.readEntry(
                    corruptMidEntryJson.replace("\"def/p/corrupt_mid\"", "\"def/p/formal_reject\""),
                    false
            );
            JdbcTypeCatalog formalCatalog = new JdbcTypeCatalog(sandbox.dataSource());
            assertThatThrownBy(() -> formalCatalog.storeFinalizedEntries(
                    List.of(corruptAttempt),
                    LanguageVersion.CURRENT.format()
            ))
                    .isInstanceOf(DbStorageException.class)
                    .extracting(ex -> ((DbStorageException) ex).code())
                    .isEqualTo(DbStorageErrorCode.REFERENCE_UNRESOLVED);
        }
    }

    @Test
    void stateSeederRejectsAllStep32CorruptedFinalizedPreStateCounterExamples() throws Exception {
        String validCorruptEntry = """
                {
                  "identifier": "def/c/corrupt_ok",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "合法损坏条目",
                  "sentence": "{u}",
                  "fields": [
                    { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin_target", "description": "未定稿" }
                  ]
                }
                """;
        String overlongMissingTypeLiteral = "def/c/" + "m".repeat(248) + "@1"; // 6 + 248 + 2 = 256 > 255

        List<InvalidStateCase> cases = List.of(
                // 1. corrupted_finalized 非数组（null、{}、"bad"）
                new InvalidStateCase("c1a-corrupt-null", LinkCapabilities.CHECK, "{\"corrupted_finalized\": null}"),
                new InvalidStateCase("c1b-corrupt-obj", LinkCapabilities.CHECK, "{\"corrupted_finalized\": {}}"),
                new InvalidStateCase("c1c-corrupt-str", LinkCapabilities.CHECK, "{\"corrupted_finalized\": \"bad\"}"),

                // 2. 在 3.1 四个能力下携带含合法损坏条目的 corrupted_finalized（空数组已在原测试覆盖，此处补合法损坏条目）
                new InvalidStateCase("c2a-alloc-with-valid-corrupt", LinkCapabilities.ALLOCATE_ID,
                        "{\"corrupted_finalized\": [" + validCorruptEntry + "]}"),
                new InvalidStateCase("c2b-create-with-valid-corrupt", LinkCapabilities.CREATE_EXECUTION,
                        "{\"corrupted_finalized\": [" + validCorruptEntry + "]}"),
                new InvalidStateCase("c2c-get-with-valid-corrupt", LinkCapabilities.GET_EXECUTION,
                        "{\"corrupted_finalized\": [" + validCorruptEntry + "]}"),
                new InvalidStateCase("c2d-void-with-valid-corrupt", LinkCapabilities.VOID_EXECUTION,
                        "{\"corrupted_finalized\": [" + validCorruptEntry + "]}"),

                // 3. link.check 下 state.executions[*] 携带 plan（严守 DEC-20261217-02）
                new InvalidStateCase("c3-check-with-exec-plan", LinkCapabilities.CHECK, """
                        {
                          "finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/a/item@1", "status": "已就绪", "plan": { "format": "baton-plan/1" } }
                          ]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),

                // 4. 跨列表 (identifier, version) 重号、同列表降序、跨列表跳号（@1 与 @3）
                new InvalidStateCase("c4a-cross-list-dup", LinkCapabilities.CHECK, """
                        {
                          "finalized": [%s],
                          "corrupted_finalized": [{
                            "identifier": "def/a/item", "version": 1, "name": "重号损坏", "sentence": "{u}",
                            "fields": [{ "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/a/unfin", "description": "值" }]
                          }]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),
                new InvalidStateCase("c4b-corrupt-descending", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [
                            {
                              "identifier": "def/c/ord", "version": 2, "name": "二版", "sentence": "{u}",
                              "fields": [{ "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }]
                            },
                            {
                              "identifier": "def/c/ord", "version": 1, "name": "一版", "sentence": "{u}",
                              "fields": [{ "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }]
                            }
                          ]
                        }
                        """),
                new InvalidStateCase("c4c-cross-list-gap-1-3", LinkCapabilities.CHECK, """
                        {
                          "finalized": [%s],
                          "corrupted_finalized": [{
                            "identifier": "def/a/item", "version": 3, "name": "跳号三版", "sentence": "{u}",
                            "fields": [{ "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/a/unfin", "description": "值" }]
                          }]
                        }
                        """.formatted(MINIMAL_ITEM_V1)),

                // 5. 正常无损坏条目混入 corrupted_finalized（defects == 0）
                new InvalidStateCase("c5-zero-defects-in-corrupted", LinkCapabilities.CHECK,
                        "{\"corrupted_finalized\": [" + MINIMAL_ITEM_V1 + "]}"),

                // 6. 损坏条目虽含合法 L1 损坏但同时违反 S* 静态规则（S1、S7、S10、S12、S20）
                new InvalidStateCase("c6a-corrupt-violate-S1", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_s1", "version": 1, "name": "缺槽位损坏", "sentence": "无槽位。",
                            "fields": [{ "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }]
                          }]
                        }
                        """),
                new InvalidStateCase("c6b-corrupt-violate-S7", LinkCapabilities.CHECK, """
                        {
                          "finalized": [{
                            "identifier": "def/c/callee", "version": 1, "name": "带参子类型",
                            "params": [{ "identifier": "req", "name": "必填参", "quantity": "必填", "type": "def/core/text" }],
                            "sentence": "{v}",
                            "fields": [{
                              "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值",
                              "field_checks": [{ "scope": "本身", "form": "自然语言", "content": "用 {$req}" }]
                            }]
                          }],
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_s7", "version": 1, "name": "漏传参损坏", "sentence": "{c}，{u}",
                            "fields": [
                              { "identifier": "c", "name": "正常子", "quantity": "必填", "type": "def/c/callee@1" },
                              { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("c6c-corrupt-violate-S10", LinkCapabilities.CHECK, """
                        {
                          "finalized": [{
                            "identifier": "def/c/byref_sub", "version": 1, "name": "按引用子类型",
                            "params": [{ "identifier": "pool", "name": "池", "quantity": "列表", "type": "def/core/text" }],
                            "sentence": "{pick}",
                            "fields": [{ "identifier": "pick", "name": "选", "quantity": "必填", "ref_target": "$pool", "description": "引用" }]
                          }],
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_s10", "version": 1, "name": "违反S10损坏", "sentence": "{sub}，{u}",
                            "fields": [
                              {
                                "identifier": "sub", "name": "子", "quantity": "必填", "type": "def/c/byref_sub@1",
                                "arguments": [{ "param": "pool", "value": "{\\"甲\\", \\"乙\\"}" }]
                              },
                              { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("c6d-corrupt-violate-S12", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_s12", "version": 1, "name": "违反S12损坏", "sentence": "{x}，{u}",
                            "fields": [
                              {
                                "identifier": "x", "name": "文本", "quantity": "必填", "type": "def/core/text", "description": "文本",
                                "field_checks": [{ "scope": "本身", "form": "表达式", "content": "{x} 不高于 10" }]
                              },
                              { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("c6e-corrupt-violate-S20", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_s20", "version": 1, "name": "违反S20损坏",
                            "params": [{ "identifier": "dup", "name": "参甲", "quantity": "必填", "type": "def/c/unfin" }],
                            "sentence": "{dup}",
                            "fields": [{
                              "identifier": "dup", "name": "字段乙", "quantity": "必填", "type": "def/core/text", "description": "重名",
                              "field_checks": [{ "scope": "本身", "form": "自然语言", "content": "用 {$dup}" }]
                            }]
                          }]
                        }
                        """),

                // 7. 损坏条目外键不可存或跳过 type_literal_ref 的字面量超 255 字符列宽
                new InvalidStateCase("c7a-corrupt-param-missing-version", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_fk_p", "version": 1, "name": "参数外键缺失",
                            "params": [{ "identifier": "p", "name": "参", "quantity": "必填", "type": "def/c/missing@1" }],
                            "sentence": "{u}",
                            "fields": [{
                              "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值",
                              "field_checks": [{ "scope": "本身", "form": "自然语言", "content": "用 {$p}" }]
                            }]
                          }]
                        }
                        """),
                new InvalidStateCase("c7b-corrupt-field-unknown-builtin", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_fk_f", "version": 1, "name": "字段内置缺失", "sentence": "{f}",
                            "fields": [{ "identifier": "f", "name": "钱", "quantity": "必填", "type": "def/core/money", "description": "值" }]
                          }]
                        }
                        """),
                new InvalidStateCase("c7c-corrupt-bad-ref-target", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_ref", "version": 1, "name": "引用目标缺失", "sentence": "{r}，{u}",
                            "fields": [
                              { "identifier": "r", "name": "引", "quantity": "必填", "ref_target": "nonexistent", "description": "值" },
                              { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin", "description": "值" }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("c7d-corrupt-arg-unresolvable-type-lit", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/bad_arg_lit", "version": 1, "name": "传参字面量不可存", "sentence": "{u}",
                            "fields": [{
                              "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/c/unfin",
                              "arguments": [{ "param": "p", "value": "def/c/missing@1" }]
                            }]
                          }]
                        }
                        """),
                new InvalidStateCase("c7e-corrupt-skipped-expr-literal-over-255", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [{
                            "identifier": "def/c/overlong_lit", "version": 1, "name": "超长类型字面量", "sentence": "{x}",
                            "fields": [{
                              "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值",
                              "field_checks": [{
                                "scope": "本身", "form": "表达式",
                                "content": "{x} 不属于 %s"
                              }]
                            }]
                          }]
                        }
                        """.formatted(overlongMissingTypeLiteral)),

                // 8. 跨列表版本级外键环（a@1 [正常] <-> b@1 [损坏]）及最新版本类型级环（a@1 [正常], b@1 [损坏]->def/cyc/a, a@2 [正常]->b@1）
                new InvalidStateCase("c8a-cross-list-version-fk-cycle", LinkCapabilities.CHECK, """
                        {
                          "finalized": [{
                            "identifier": "def/cyc/a", "version": 1, "name": "甲", "sentence": "{b}",
                            "fields": [{ "identifier": "b", "name": "乙", "quantity": "必填", "type": "def/cyc/b@1" }]
                          }],
                          "corrupted_finalized": [{
                            "identifier": "def/cyc/b", "version": 1, "name": "乙损坏", "sentence": "{a}，{u}",
                            "fields": [
                              { "identifier": "a", "name": "甲", "quantity": "必填", "type": "def/cyc/a@1" },
                              { "identifier": "u", "name": "未定稿", "quantity": "必填", "type": "def/cyc/unfin", "description": "值" }
                            ]
                          }]
                        }
                        """),
                new InvalidStateCase("c8b-cross-list-latest-type-cycle", LinkCapabilities.CHECK, """
                        {
                          "finalized": [
                            {
                              "identifier": "def/cyc/a", "version": 1, "name": "甲一", "sentence": "{x}",
                              "fields": [{ "identifier": "x", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }]
                            },
                            {
                              "identifier": "def/cyc/a", "version": 2, "name": "甲二指乙", "sentence": "{b}",
                              "fields": [{ "identifier": "b", "name": "乙", "quantity": "必填", "type": "def/cyc/b@1" }]
                            }
                          ],
                          "corrupted_finalized": [
                            {
                              "identifier": "def/cyc/b", "version": 1, "name": "乙不带版本回指甲", "sentence": "{a}",
                              "fields": [{ "identifier": "a", "name": "甲", "quantity": "必填", "type": "def/cyc/a", "description": "未锁版本" }]
                            }
                          ]
                        }
                        """),

                // 9. state.executions[*].entry_type 指向 state.corrupted_finalized 中的损坏版本
                new InvalidStateCase("c9-exec-entry-points-to-corrupted", LinkCapabilities.CHECK, """
                        {
                          "corrupted_finalized": [%s],
                          "executions": [
                            { "execution_id": "r01", "stage": "s1", "entry_type": "def/c/corrupt_ok@1", "status": "已创建" }
                          ]
                        }
                        """.formatted(validCorruptEntry))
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
            fullInput.put("entry_type", "def/a/item@1");
            CallContext ctx = registry.newCallContext();
            assertThatThrownBy(() -> ctx.call(tc.capability(), fullInput))
                    .as("反例 [" + tc.label() + "] 经 LinkCapabilities 调用必须转抛 CapabilityInputException")
                    .isInstanceOf(CapabilityInputException.class);
        }
    }

    @Test
    void linkCheckExpectationCatchesPostStateMutationsAndAllFiveOkKeyOrderScramblings() throws Exception {
        ObjectNode baseBefore = buildBaselineExportedState();

        ObjectNode validPassResp = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": true,
                    "entry_type": "def/a/item@1",
                    "dependencies": [
                      {
                        "type": "def/a/item@1",
                        "identifier": "def/a/item",
                        "version": 1,
                        "name": "条目",
                        "deprecated": false
                      }
                    ]
                  }
                }
                """);
        ObjectNode validFailResp = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": false,
                    "outcome": "执行未开始",
                    "problems": [
                      {
                        "rule": "L1",
                        "kind": "版本不可用",
                        "at": "def/a/root@1#child",
                        "target": "def/a/missing@1",
                        "hand_to": "设计",
                        "outcome": "执行未开始"
                      },
                      {
                        "rule": "L2",
                        "kind": "版本冲突",
                        "at": "def/a/root@1",
                        "conflict_type": "def/a/shared",
                        "versions": [1, 2],
                        "hand_to": "设计",
                        "outcome": "执行未开始"
                      }
                    ]
                  }
                }
                """);
        ObjectNode validErrResp = (ObjectNode) MAPPER.readTree("{\"error\": \"NOT_FINALIZED\"}");

        // 基线正例：3 种合法响应且 after == before 时均通过
        for (ObjectNode resp : List.of(validPassResp, validFailResp, validErrResp)) {
            assertThat(LinkStateExpectation.verify(
                    LinkCapabilities.CHECK, MAPPER.createObjectNode(), resp, baseBefore, baseBefore.deepCopy()))
                    .isEmpty();
        }

        // A. 后状态篡改反例（篡改 after.library、after.allocated_ids、after.executions 及打乱 after 状态键序）
        ObjectNode mutatedLib = baseBefore.deepCopy();
        ((ArrayNode) mutatedLib.path("library").path("designs"))
                .add(MAPPER.readTree("{\"name\": \"偷加设计\", \"status\": \"进行中\"}"));
        ObjectNode mutatedAlloc = baseBefore.deepCopy();
        ((ArrayNode) mutatedAlloc.get("allocated_ids")).add("r99");
        ObjectNode mutatedExec = baseBefore.deepCopy();
        ((ArrayNode) mutatedExec.get("executions")).remove(0);
        ObjectNode scrambledAfterState = MAPPER.createObjectNode();
        scrambledAfterState.set("executions", baseBefore.get("executions").deepCopy());
        scrambledAfterState.set("allocated_ids", baseBefore.get("allocated_ids").deepCopy());
        scrambledAfterState.set("library", baseBefore.get("library").deepCopy());

        for (ObjectNode resp : List.of(validPassResp, validFailResp, validErrResp)) {
            for (ObjectNode tamperedAfter : List.of(mutatedLib, mutatedAlloc, mutatedExec, scrambledAfterState)) {
                assertThat(LinkStateExpectation.verify(
                        LinkCapabilities.CHECK, MAPPER.createObjectNode(), resp, baseBefore, tamperedAfter))
                        .isPresent();
            }
        }

        // B. link.check 返回 ok 载荷全部 5 组固定键序打乱反例（键值与前后状态完全合法，唯独打乱字段插入顺序）
        // 1. 通过态顶层 ok 键序错乱：["entry_type", "linked", "dependencies"]
        ObjectNode scrambledPassTop = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "entry_type": "def/a/item@1",
                    "linked": true,
                    "dependencies": [
                      {
                        "type": "def/a/item@1",
                        "identifier": "def/a/item",
                        "version": 1,
                        "name": "条目",
                        "deprecated": false
                      }
                    ]
                  }
                }
                """);

        // 2. 通过态 dependencies[0] 键序错乱：["identifier", "type", "version", "name", "deprecated"]
        ObjectNode scrambledDepElem = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": true,
                    "entry_type": "def/a/item@1",
                    "dependencies": [
                      {
                        "identifier": "def/a/item",
                        "type": "def/a/item@1",
                        "version": 1,
                        "name": "条目",
                        "deprecated": false
                      }
                    ]
                  }
                }
                """);

        // 3. 不通过态顶层 ok 键序错乱：["linked", "problems", "outcome"]
        ObjectNode scrambledFailTop = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": false,
                    "problems": [
                      {
                        "rule": "L1",
                        "kind": "版本不可用",
                        "at": "def/a/root@1#child",
                        "target": "def/a/missing@1",
                        "hand_to": "设计",
                        "outcome": "执行未开始"
                      }
                    ],
                    "outcome": "执行未开始"
                  }
                }
                """);

        // 4. 不通过态 L1 问题对象键序错乱：["rule", "at", "kind", "target", "hand_to", "outcome"]
        ObjectNode scrambledL1 = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": false,
                    "outcome": "执行未开始",
                    "problems": [
                      {
                        "rule": "L1",
                        "at": "def/a/root@1#child",
                        "kind": "版本不可用",
                        "target": "def/a/missing@1",
                        "hand_to": "设计",
                        "outcome": "执行未开始"
                      }
                    ]
                  }
                }
                """);

        // 5. 不通过态 L2 问题对象键序错乱：["rule", "kind", "at", "versions", "conflict_type", "hand_to", "outcome"]
        ObjectNode scrambledL2 = (ObjectNode) MAPPER.readTree("""
                {
                  "ok": {
                    "linked": false,
                    "outcome": "执行未开始",
                    "problems": [
                      {
                        "rule": "L2",
                        "kind": "版本冲突",
                        "at": "def/a/root@1",
                        "versions": [1, 2],
                        "conflict_type": "def/a/shared",
                        "hand_to": "设计",
                        "outcome": "执行未开始"
                      }
                    ]
                  }
                }
                """);

        for (ObjectNode scrambledResp : List.of(
                scrambledPassTop,
                scrambledDepElem,
                scrambledFailTop,
                scrambledL1,
                scrambledL2
        )) {
            Optional<Mismatch> mismatch = LinkStateExpectation.verify(
                    LinkCapabilities.CHECK,
                    MAPPER.createObjectNode(),
                    scrambledResp,
                    baseBefore,
                    baseBefore.deepCopy()
            );
            assertThat(mismatch)
                    .as("打乱 ok 载荷固定键序的篡改响应必须被拦截: " + scrambledResp)
                    .isPresent();
            assertThat(mismatch.get().summary()).contains("键序");
        }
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
