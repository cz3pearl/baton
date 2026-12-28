package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.PostStateVerifier;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.JsonResultComparator;
import me.mzj.baton.lang.cases.UnitCapabilities;
import me.mzj.baton.lang.inst.InstanceSnapshot;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.run.state.RunStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExpectation;
import me.mzj.baton.lang.unit.state.UnitStateExporter;
import me.mzj.baton.lang.unit.state.UnitStateSeeder;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 5.3（子目标 2/3）{@code unit.composite_field} H2 全量验收用例、第 0/1/3 层补充边界反例、
 * {@code cache_hit = true} 引文失配/歧义双路径反例、中途调用期 AI 错误事务留痕一致性、
 * 子实例兄弟字段暂缓校验解锁复核与局部重抽及 {@link UnitStateExpectation} 单点篡改负向证明力测试。
 */
class UnitCompositeFieldRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String LEAF_ADDR_V1_JSON = """
            {
              "identifier": "def/comp_ut/leaf_addr",
              "version": 1,
              "upgrade_reason": "自身修改",
              "name": "地址",
              "description": "办公地址详情",
              "params": [
                {
                  "identifier": "region_hint",
                  "name": "区域提示",
                  "quantity": "必填",
                  "type": "def/core/text"
                }
              ],
              "sentence": "{city}市{street}。",
              "fields": [
                {
                  "identifier": "city",
                  "name": "城市",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "所在城市",
                  "field_checks": [
                    {
                      "scope": "本身",
                      "form": "表达式",
                      "content": "{city} 不等于 {$region_hint}"
                    }
                  ]
                },
                {
                  "identifier": "street",
                  "name": "街道",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "所在街道"
                }
              ]
            }
            """;

    private static final String HOST_TYPES_FINALIZED_JSON = """
            [
              %s,
              {
                "identifier": "def/comp_ut/host",
                "version": 1,
                "upgrade_reason": "自身修改",
                "name": "复合测试宿主",
                "sentence": "总部位于{hq_addr}[，分部：{branches} | ，无分部]，标签：{tags}[，主标签：{picked_tag} | ，无主标签]，动态按{ext_def}记为{ext_val}[，备注：{memo} | ，无备注]。",
                "fields": [
                  {
                    "identifier": "memo",
                    "name": "备注",
                    "quantity": "可选",
                    "type": "def/core/text",
                    "description": "补充备注"
                  },
                  {
                    "identifier": "hq_addr",
                    "name": "总部地址",
                    "quantity": "必填",
                    "type": "def/comp_ut/leaf_addr@1",
                    "description": "总部办公地址",
                    "arguments": [
                      { "param": "region_hint", "value": "\\"华东\\"" }
                    ],
                    "field_checks": [
                      {
                        "scope": "本身",
                        "form": "自然语言",
                        "content": "出处 {hq_addr} 明确为正式总部地址且与 {memo} 无冲突"
                      }
                    ]
                  },
                  {
                    "identifier": "branches",
                    "name": "分部列表",
                    "quantity": "列表",
                    "list_spec": { "min_items": 0 },
                    "type": "def/comp_ut/leaf_addr@1",
                    "arguments": [
                      { "param": "region_hint", "value": "\\"华东\\"" }
                    ]
                  },
                  {
                    "identifier": "tags",
                    "name": "标签列表",
                    "quantity": "列表",
                    "list_spec": { "min_items": 1 },
                    "type": "def/core/text",
                    "description": "标签清单"
                  },
                  {
                    "identifier": "picked_tag",
                    "name": "主标签",
                    "quantity": "可选",
                    "ref_target": "tags",
                    "description": "从标签列表选择"
                  },
                  {
                    "identifier": "ext_def",
                    "name": "扩展定义",
                    "quantity": "必填",
                    "type": "def/core/value_type_def",
                    "description": "动态值类型定义"
                  },
                  {
                    "identifier": "ext_val",
                    "name": "扩展值",
                    "quantity": "必填",
                    "type": "{ext_def}",
                    "description": "动态值字段"
                  }
                ]
              }
            ]
            """.formatted(LEAF_ADDR_V1_JSON);

    // =========================================================================
    // 1. TC-RUN-COMP 全量 46 条验收用例（17 正例 / 29 反例）+ 规范键序逐字节核对 + 十项强不变量
    // =========================================================================

    @Test
    void tcRunCompAll46CasesPassWithExactCanonicalKeyOrderAndPostStateInvariants() throws Exception {
        CaseGroupFile group;
        try (InputStream in = UnitCompositeFieldRuntimeTest.class.getResourceAsStream("/lang/TC-RUN-COMP.json")) {
            assertThat(in).isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-RUN-COMP");
        assertThat(group.cases()).hasSize(46);

        CaseRunner runner = CaseRunner.createDefault();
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
                    .as("用例 " + item.id() + " 实际输出 JSON 对象键序须与期望逐字节一致")
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(item.expect()));
        }

        assertThat(okCount).isEqualTo(17);
        assertThat(errorCount).isEqualTo(29);
    }

    // =========================================================================
    // 2. 第 0/1/3 层补充单点边界反例与整事务零副作用守恒核对
    // =========================================================================

    @Test
    void layer0To3BoundaryCounterexamplesRollbackAndPreserveDatabaseState() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 2.1 第 0 层顶层非对象与空对象 {}
        for (JsonNode badTop : List.of(
                NF.nullNode(),
                NF.arrayNode(),
                NF.textNode("bad"),
                NF.numberNode(42),
                NF.booleanNode(false)
        )) {
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.COMPOSITE_FIELD, badTop);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
            JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
            assertThat(CanonicalJsonPrinter.printJsonNode(states.get("before")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(UnitStateExporter.emptyState()));
            assertThat(CanonicalJsonPrinter.printJsonNode(states.get("after")))
                    .isEqualTo(CanonicalJsonPrinter.printJsonNode(states.get("before")));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                    .verify(badTop, resp, ctx.attachments())).isEmpty();
        }

        // 2.2 第 1 层：直接属性 null 与 "params": {} 空对象拦截 -> FORMAT_STRUCTURE_INVALID
        for (String layer1BadJson : List.of(
                "{}",
                """
                {"instance_id":"r01","field":"hq_addr","params":null,"fake_ai":{"format":"baton-fake-ai/1","steps":[]}}
                """,
                """
                {"instance_id":"r01","field":"hq_addr","params":{},"fake_ai":{"format":"baton-fake-ai/1","steps":[]}}
                """
        )) {
            JsonNode req = MAPPER.readTree(layer1BadJson);
            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.COMPOSITE_FIELD, req);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"FORMAT_STRUCTURE_INVALID\"}"));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                    .verify(req, resp, ctx.attachments())).isEmpty();
        }

        // 2.3 第 3 层补充边界：LIST_ITEM_LEAF、>32 字符实例 ID、已完成实例（非作废）、R6 内置复合实例、
        //     4 种非单值静态复合字段（列表复合、引用、定义字段、动态路径字段）
        ObjectNode richBaseState = (ObjectNode) MAPPER.readTree("""
                {
                  "finalized": %s,
                  "allocated_ids": ["r01", "r02", "r03", "r04"],
                  "executions": [
                    { "execution_id": "r01", "stage": "s1", "entry_type": "def/comp_ut/host@1", "status": "执行中" },
                    { "execution_id": "r02", "stage": "s1", "entry_type": "def/comp_ut/leaf_addr@1", "status": "执行中" }
                  ],
                  "material_docs": [
                    { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "总部位于杭州文三路，标签核心。" },
                    { "execution_id": "r02", "doc": "src/d1", "source": "原始数据", "content": "上海市南京路。" }
                  ],
                  "instances": [
                    {
                      "instance_id": "r01",
                      "execution_id": "r01",
                      "type": "def/comp_ut/host@1",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "tags",
                          "quantity": "列表",
                          "status": "已确认",
                          "items": [
                            {
                              "item_seq": 1,
                              "item_id": "r03",
                              "value_kind": "字面量",
                              "value": "核心",
                              "source": { "kind": "原文", "materials": ["src/d1/13~14"] },
                              "status": "已确认"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "instance_id": "r04",
                      "execution_id": "r01",
                      "type": "def/core/value_type_def",
                      "parent_instance_id": "r01",
                      "parent_field": "ext_def",
                      "status": "处理中",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }]
                    },
                    {
                      "instance_id": "r02",
                      "execution_id": "r02",
                      "type": "def/comp_ut/leaf_addr@1",
                      "status": "已完成",
                      "voided": false,
                      "materials": [{ "position": "src/d1", "source": "上层传下" }],
                      "fields": [
                        {
                          "field": "city", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "上海", "source": { "kind": "原文", "materials": ["src/d1/1~2"] }, "status": "已确认" }
                        },
                        {
                          "field": "street", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "字面量", "value": "南京路", "source": { "kind": "原文", "materials": ["src/d1/4~6"] }, "status": "已确认" }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
        // 为 r01 的 ext_def 绑定定义数据 r04 以满足前置 state 合法性
        ArrayNode r01Fields = (ArrayNode) richBaseState.path("instances").get(0).path("fields");
        r01Fields.add(MAPPER.readTree("""
                {
                  "field": "ext_def",
                  "quantity": "必填",
                  "status": "已确认",
                  "result": {
                    "value_kind": "定义数据",
                    "child_instance_id": "r04",
                    "source": { "kind": "定义", "materials": ["src/d1/1~5"] },
                    "status": "已确认"
                  }
                }
                """));

        record ErrorExpectCase(String label, String instanceId, String field, String expectedError) {
        }
        List<ErrorExpectCase> layer3Cases = List.of(
                new ErrorExpectCase("list-item-leaf-node", "r03", "hq_addr", "INSTANCE_NOT_FOUND"),
                new ErrorExpectCase("over-32-chars-instance-id", "r" + "1".repeat(32), "hq_addr", "INSTANCE_NOT_FOUND"),
                new ErrorExpectCase("completed-non-voided-instance", "r02", "city", "INSTANCE_IMMUTABLE"),
                new ErrorExpectCase("r6-builtin-composite-instance", "r04", "base", "FORMAT_VALUE_INVALID"),
                new ErrorExpectCase("list-composite-field", "r01", "branches", "FIELD_KIND_MISMATCH"),
                new ErrorExpectCase("reference-field", "r01", "picked_tag", "FIELD_KIND_MISMATCH"),
                new ErrorExpectCase("definition-field", "r01", "ext_def", "FIELD_KIND_MISMATCH"),
                new ErrorExpectCase("dynamic-type-field", "r01", "ext_val", "FIELD_KIND_MISMATCH")
        );

        for (ErrorExpectCase tc : layer3Cases) {
            ObjectNode req = NF.objectNode();
            req.set("state", richBaseState.deepCopy());
            req.put("instance_id", tc.instanceId());
            req.put("field", tc.field());
            req.set("fake_ai", MAPPER.readTree("{\"format\":\"baton-fake-ai/1\",\"steps\":[]}"));

            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.COMPOSITE_FIELD, req);
            assertThat(resp)
                    .as("第 3 层边界反例 [" + tc.label() + "]")
                    .isEqualTo(MAPPER.readTree("{\"error\":\"" + tc.expectedError() + "\"}"));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                    .verify(req, resp, ctx.attachments())).isEmpty();
        }

        // 2.4 ai_call_log.instance_position 长度 > 512 时前置报 STORAGE_CONFLICT 且整单回滚 after == before
        String stage64 = "s" + "a".repeat(63);
        String f64 = "f" + "b".repeat(63);
        String id1 = "r1" + "0".repeat(30);
        String id2 = "r2" + "0".repeat(30);
        String id3 = "r3" + "0".repeat(30);
        String id4 = "r4" + "0".repeat(30);
        String id5 = "r5" + "0".repeat(30);
        JsonNode over512PosReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": [
                      {
                        "identifier": "def/pos512/n0",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "层零",
                        "sentence": "值{v}。",
                        "fields": [
                          { "identifier": "v", "name": "值", "quantity": "必填", "type": "def/core/text", "description": "值" }
                        ]
                      },
                      {
                        "identifier": "def/pos512/n1",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "层一",
                        "sentence": "子{%1$s}。",
                        "fields": [
                          { "identifier": "%1$s", "name": "子", "quantity": "必填", "type": "def/pos512/n0@1" }
                        ]
                      },
                      {
                        "identifier": "def/pos512/n2",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "层二",
                        "sentence": "子{%1$s}。",
                        "fields": [
                          { "identifier": "%1$s", "name": "子", "quantity": "必填", "type": "def/pos512/n1@1" }
                        ]
                      },
                      {
                        "identifier": "def/pos512/n3",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "层三",
                        "sentence": "子{%1$s}。",
                        "fields": [
                          { "identifier": "%1$s", "name": "子", "quantity": "必填", "type": "def/pos512/n2@1" }
                        ]
                      },
                      {
                        "identifier": "def/pos512/n4",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "层四",
                        "sentence": "子{%1$s}。",
                        "fields": [
                          { "identifier": "%1$s", "name": "子", "quantity": "必填", "type": "def/pos512/n3@1" }
                        ]
                      },
                      {
                        "identifier": "def/pos512/n5",
                        "version": 1,
                        "upgrade_reason": "自身修改",
                        "name": "层五",
                        "sentence": "子{%1$s}。",
                        "fields": [
                          { "identifier": "%1$s", "name": "子", "quantity": "必填", "type": "def/pos512/n4@1" }
                        ]
                      }
                    ],
                    "allocated_ids": ["%2$s", "%3$s", "%4$s", "%5$s", "%6$s"],
                    "executions": [
                      { "execution_id": "%2$s", "stage": "%7$s", "entry_type": "def/pos512/n5@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "%2$s", "doc": "src/d1", "source": "原始数据", "content": "足够长的素材正文" }
                    ],
                    "instances": [
                      {
                        "instance_id": "%2$s",
                        "execution_id": "%2$s",
                        "type": "def/pos512/n5@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [{
                          "field": "%1$s", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "%3$s", "source": { "kind": "原文", "materials": ["src/d1"] }, "status": "已确认" }
                        }]
                      },
                      {
                        "instance_id": "%3$s",
                        "execution_id": "%2$s",
                        "type": "def/pos512/n4@1",
                        "parent_instance_id": "%2$s",
                        "parent_field": "%1$s",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [{
                          "field": "%1$s", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "%4$s", "source": { "kind": "原文", "materials": ["src/d1"] }, "status": "已确认" }
                        }]
                      },
                      {
                        "instance_id": "%4$s",
                        "execution_id": "%2$s",
                        "type": "def/pos512/n3@1",
                        "parent_instance_id": "%3$s",
                        "parent_field": "%1$s",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [{
                          "field": "%1$s", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "%5$s", "source": { "kind": "原文", "materials": ["src/d1"] }, "status": "已确认" }
                        }]
                      },
                      {
                        "instance_id": "%5$s",
                        "execution_id": "%2$s",
                        "type": "def/pos512/n2@1",
                        "parent_instance_id": "%4$s",
                        "parent_field": "%1$s",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [{
                          "field": "%1$s", "quantity": "必填", "status": "已确认",
                          "result": { "value_kind": "下层实例", "child_instance_id": "%6$s", "source": { "kind": "原文", "materials": ["src/d1"] }, "status": "已确认" }
                        }]
                      },
                      {
                        "instance_id": "%6$s",
                        "execution_id": "%2$s",
                        "type": "def/pos512/n1@1",
                        "parent_instance_id": "%5$s",
                        "parent_field": "%1$s",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "%6$s",
                  "field": "%1$s",
                  "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                }
                """.formatted(f64, id1, id2, id3, id4, id5, stage64));
        CallContext pos512Ctx = registry.newCallContext();
        JsonNode pos512Resp = pos512Ctx.call(UnitCapabilities.COMPOSITE_FIELD, over512PosReq);
        assertThat(pos512Resp).isEqualTo(MAPPER.readTree("{\"error\":\"STORAGE_CONFLICT\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                .verify(over512PosReq, pos512Resp, pos512Ctx.attachments())).isEmpty();
    }

    // =========================================================================
    // 3. cache_hit = true 双路径引文核验（QUOTE_NOT_FOUND 与 QUOTE_AMBIGUOUS）反例
    // =========================================================================

    @Test
    void cacheHitTrueLocateQuoteMissingOrAmbiguousThrowsAiOutputInvalidWithoutPollutingCache() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        for (String docContent : List.of(
                "总部位于滨江院区。",
                "一期：西湖院区；二期：西湖院区。"
        )) {
            JsonNode req = MAPPER.readTree("""
                    {
                      "state": {
                        "finalized": [
                          {
                            "identifier": "def/cache_loc/addr",
                            "version": 1,
                            "upgrade_reason": "自身修改",
                            "name": "院区地址",
                            "sentence": "{campus}。",
                            "fields": [
                              { "identifier": "campus", "name": "院区", "quantity": "必填", "type": "def/core/text", "description": "院区名" }
                            ]
                          },
                          {
                            "identifier": "def/cache_loc/host",
                            "version": 1,
                            "upgrade_reason": "自身修改",
                            "name": "院区档案",
                            "sentence": "驻地为{addr}。",
                            "fields": [
                              { "identifier": "addr", "name": "驻地", "quantity": "必填", "type": "def/cache_loc/addr@1" }
                            ]
                          }
                        ],
                        "allocated_ids": ["r01"],
                        "executions": [
                          { "execution_id": "r01", "stage": "s1", "entry_type": "def/cache_loc/host@1", "status": "执行中" }
                        ],
                        "material_docs": [
                          { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "%s" }
                        ],
                        "instances": [
                          {
                            "instance_id": "r01",
                            "execution_id": "r01",
                            "type": "def/cache_loc/host@1",
                            "status": "处理中",
                            "materials": [{ "position": "src/d1", "source": "上层传下" }]
                          }
                        ],
                        "ai_cache": [
                          {
                            "call_kind": "定位出处",
                            "input": {
                              "materials": ["%s"],
                              "field": { "name": "驻地" },
                              "target_type": { "name": "院区地址", "sentence": "{campus}。" }
                            },
                            "output": { "found": true, "quote": "西湖院区" }
                          }
                        ]
                      },
                      "instance_id": "r01",
                      "field": "addr",
                      "fake_ai": { "format": "baton-fake-ai/1", "steps": [] }
                    }
                    """.formatted(docContent, docContent));

            CallContext ctx = registry.newCallContext();
            JsonNode resp = ctx.call(UnitCapabilities.COMPOSITE_FIELD, req);
            assertThat(resp).isEqualTo(MAPPER.readTree("{\"error\":\"AI_OUTPUT_INVALID\"}"));
            assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                    .verify(req, resp, ctx.attachments())).isEmpty();

            JsonNode before = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("before");
            JsonNode after = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
            assertThat(after.get("ai_cache")).isEqualTo(before.get("ai_cache"));
            assertThat(after.get("instances")).isEqualTo(before.get("instances"));
            assertThat(after.get("allocated_ids")).isEqualTo(before.get("allocated_ids"));
            assertThat(after.get("ai_call_logs")).hasSize(1);
            JsonNode failLog = after.get("ai_call_logs").get(0);
            assertThat(failLog.path("call_kind").asText()).isEqualTo("定位出处");
            assertThat(failLog.path("cache_hit").asBoolean()).isTrue();
            assertThat(failLog.path("status").asText()).isEqualTo("FAILED");
            assertThat(failLog.path("error_message").asText()).isEqualTo("AI_OUTPUT_INVALID");
        }
    }

    // =========================================================================
    // 4. 中途触发调用期 AI 三类错误的事务留痕一致性测试
    // =========================================================================

    @Test
    void midwayInvocationAiErrorsCommitPriorProgressAndTraceCleanly() throws Exception {
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // 4.1 场景 A：首轮定位出处通过 -> 前置自然语言校验判 "否" 记问题 p1 -> 第 2 轮重定位触发 FAKE_AI_NO_MATCH
        JsonNode retryNoMatchReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/comp_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "临时草稿：北京中关村。正式总部：杭州文三路。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/comp_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          { "field": "memo", "quantity": "可选", "status": "已确认" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "hq_addr",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "定位出处",
                        "match": { "is_retry": false },
                        "times": 1,
                        "reply_json": { "found": true, "quote": "临时草稿：北京中关村。" }
                      },
                      {
                        "call_kind": "字段校验（自然语言）",
                        "times": 1,
                        "reply_json": {
                          "conclusion": "否",
                          "evidence_quotes": ["临时草稿"],
                          "reason": "临时草稿并非正式总部地址"
                        }
                      }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        CallContext ctxA = registry.newCallContext();
        JsonNode respA = ctxA.call(UnitCapabilities.COMPOSITE_FIELD, retryNoMatchReq);
        assertThat(respA).isEqualTo(MAPPER.readTree("{\"error\":\"FAKE_AI_NO_MATCH\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                .verify(retryNoMatchReq, respA, ctxA.attachments())).isEmpty();
        JsonNode afterA = ctxA.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(afterA.get("allocated_ids")).hasSize(1);
        assertThat(afterA.get("instances")).hasSize(1);
        assertThat(afterA.get("problems")).hasSize(1);
        assertThat(afterA.get("problems").get(0).path("problem_id").asText()).isEqualTo("p1");
        assertThat(afterA.get("ai_cache")).hasSize(2);
        assertThat(afterA.get("ai_call_logs")).hasSize(3);
        assertThat(afterA.get("ai_call_logs").get(2).path("status").asText()).isEqualTo("FAILED");
        assertThat(afterA.get("ai_call_logs").get(2).path("error_message").asText()).isEqualTo("FAKE_AI_NO_MATCH");

        // 4.2 场景 B：enter_child: true 创建并绑定子实例 r02 后，子字段 city 提取确认，子字段 street 触发 AI_INVOCATION_FAILED
        JsonNode childMidwayFailReq = MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/comp_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "正式总部：杭州文三路。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/comp_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          { "field": "memo", "quantity": "可选", "status": "已确认" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "hq_addr",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      {
                        "call_kind": "定位出处",
                        "reply_json": { "found": true, "quote": "正式总部：杭州文三路。" }
                      },
                      {
                        "call_kind": "字段校验（自然语言）",
                        "reply_json": { "conclusion": "是", "evidence_quotes": [], "reason": "确认无误" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "城市" },
                        "reply_json": { "found": true, "value": "杭州", "quote": "杭州" }
                      },
                      {
                        "call_kind": "抽取",
                        "match": { "field_name": "街道" },
                        "throw_error": "模拟子实例街道抽取超时"
                      }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));

        CallContext ctxB = registry.newCallContext();
        JsonNode respB = ctxB.call(UnitCapabilities.COMPOSITE_FIELD, childMidwayFailReq);
        assertThat(respB).isEqualTo(MAPPER.readTree("{\"error\":\"AI_INVOCATION_FAILED\"}"));
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                .verify(childMidwayFailReq, respB, ctxB.attachments())).isEmpty();
        JsonNode afterB = ctxB.attachments().get(UnitCapabilities.STATE_ATTACHMENT).get("after");
        assertThat(afterB.get("allocated_ids")).hasSize(2);
        assertThat(afterB.get("instances")).hasSize(2);
        JsonNode savedChild = afterB.get("instances").get(1);
        assertThat(savedChild.path("instance_id").asText()).isEqualTo("r02");
        assertThat(savedChild.path("fields").get(0).path("status").asText()).isEqualTo("已确认");
        assertThat(savedChild.path("fields").get(1).path("status").asText()).isEqualTo("待处理");
        assertThat(afterB.get("ai_cache")).hasSize(3);
        assertThat(afterB.get("ai_call_logs")).hasSize(4);
        assertThat(afterB.get("ai_call_logs").get(3).path("instance_position").asText())
                .isEqualTo("inst/s1[r01]/hq_addr[r02]/street");
        assertThat(afterB.get("ai_call_logs").get(3).path("status").asText()).isEqualTo("FAILED");
    }

    // =========================================================================
    // 5. 子实例内兄弟字段暂缓校验解锁复核（通过 / 未使用单值字段局部重抽成功 / 重抽仍失败与相对时间直交用户）
    // =========================================================================

    @Test
    void childSiblingDeferredFieldCheckUnlockCoversPassLocalReextractAndHandToUser() throws Exception {
        String sibTypesJson = """
                [
                  {
                    "identifier": "def/sib_ut/score_range",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "分值区间",
                    "sentence": "区间为{min_score}至{max_score}[，时间甲{rel_a} | ，无时间甲][，时间乙{rel_b} | ，无时间乙]。",
                    "fields": [
                      {
                        "identifier": "max_score",
                        "name": "上限分",
                        "quantity": "必填",
                        "type": "def/core/number",
                        "description": "最高分值"
                      },
                      {
                        "identifier": "min_score",
                        "name": "下限分",
                        "quantity": "必填",
                        "type": "def/core/number",
                        "description": "最低分值",
                        "field_checks": [
                          { "scope": "本身", "form": "表达式", "content": "{min_score} 不高于 {max_score}" }
                        ]
                      },
                      {
                        "identifier": "rel_b",
                        "name": "时间乙",
                        "quantity": "可选",
                        "type": "def/core/relative_time",
                        "description": "后序相对时间"
                      },
                      {
                        "identifier": "rel_a",
                        "name": "时间甲",
                        "quantity": "可选",
                        "type": "def/core/relative_time",
                        "description": "前序相对时间",
                        "field_checks": [
                          { "scope": "本身", "form": "表达式", "content": "{rel_b} 为空 或 {rel_a} 不高于 {rel_b}" }
                        ]
                      }
                    ]
                  },
                  {
                    "identifier": "def/sib_ut/host",
                    "version": 1,
                    "upgrade_reason": "自身修改",
                    "name": "区间宿主",
                    "sentence": "配置{box}。",
                    "fields": [
                      { "identifier": "box", "name": "区间块", "quantity": "必填", "type": "def/sib_ut/score_range@1" }
                    ]
                  }
                ]
                """;
        CapabilityRegistry registry = DefaultCapabilities.registry();

        // (a) 解锁复核直接通过（60 <= 90）
        JsonNode passReq = buildSiblingUnlockRequest(sibTypesJson, """
                [
                  { "call_kind": "定位出处", "reply_json": { "found": true, "quote": "分值60至90，备选95；立项后3天与上线后5天。" } },
                  { "call_kind": "抽取", "match": { "field_name": "下限分" }, "reply_json": { "found": true, "value": "60", "quote": "60" } },
                  { "call_kind": "抽取", "match": { "field_name": "上限分" }, "reply_json": { "found": true, "value": "90", "quote": "90" } },
                  { "call_kind": "抽取", "match": { "field_name": "时间甲" }, "reply_json": { "found": false, "result": "没有" } },
                  { "call_kind": "抽取", "match": { "field_name": "时间乙" }, "reply_json": { "found": false, "result": "没有" } }
                ]
                """);
        CallContext passCtx = registry.newCallContext();
        JsonNode passResp = passCtx.call(UnitCapabilities.COMPOSITE_FIELD, passReq);
        assertThat(passResp.has("ok")).isTrue();
        assertThat(passResp.path("ok").path("problems")).isEmpty();
        assertThat(findChildField(passResp, "min_score").path("status").asText())
                .isEqualTo("已确认");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                .verify(passReq, passResp, passCtx.attachments())).isEmpty();

        // (b) 解锁复核失败（95 <= 90 不成立）-> 记 p1 -> 自动局部重抽 min_score 1 次得 60 通过 -> p1 自动解决
        JsonNode reextractOkReq = buildSiblingUnlockRequest(sibTypesJson, """
                [
                  { "call_kind": "定位出处", "reply_json": { "found": true, "quote": "分值60至90，备选95；立项后3天与上线后5天。" } },
                  { "call_kind": "抽取", "match": { "field_name": "下限分", "is_retry": false }, "reply_json": { "found": true, "value": "95", "quote": "95" } },
                  { "call_kind": "抽取", "match": { "field_name": "上限分" }, "reply_json": { "found": true, "value": "90", "quote": "90" } },
                  { "call_kind": "抽取", "match": { "field_name": "下限分", "is_retry": true }, "reply_json": { "found": true, "value": "60", "quote": "60" } },
                  { "call_kind": "抽取", "match": { "field_name": "时间甲" }, "reply_json": { "found": false, "result": "没有" } },
                  { "call_kind": "抽取", "match": { "field_name": "时间乙" }, "reply_json": { "found": false, "result": "没有" } }
                ]
                """);
        CallContext reextractOkCtx = registry.newCallContext();
        JsonNode reextractOkResp = reextractOkCtx.call(UnitCapabilities.COMPOSITE_FIELD, reextractOkReq);
        assertThat(reextractOkResp.has("ok")).isTrue();
        assertThat(findChildField(reextractOkResp, "min_score").path("result").path("value").asText())
                .isEqualTo("60");
        assertThat(reextractOkResp.path("ok").path("problems")).hasSize(1);
        assertThat(reextractOkResp.path("ok").path("problems").get(0).path("outcome").asText())
                .isEqualTo("已解决（自动）");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                .verify(reextractOkReq, reextractOkResp, reextractOkCtx.attachments())).isEmpty();

        // (c) 解锁复核失败后局部重抽仍不通过 + 不同事件相对时间解锁得出 "不清楚" 直交用户不重抽
        JsonNode failAndRelUnclearReq = buildSiblingUnlockRequest(sibTypesJson, """
                [
                  { "call_kind": "定位出处", "reply_json": { "found": true, "quote": "分值60至90，备选95；立项后3天与上线后5天。" } },
                  { "call_kind": "抽取", "match": { "field_name": "下限分", "is_retry": false }, "reply_json": { "found": true, "value": "95", "quote": "95" } },
                  { "call_kind": "抽取", "match": { "field_name": "上限分" }, "reply_json": { "found": true, "value": "90", "quote": "90" } },
                  { "call_kind": "抽取", "match": { "field_name": "下限分", "is_retry": true }, "reply_json": { "found": true, "value": "95", "quote": "95" } },
                  { "call_kind": "抽取", "match": { "field_name": "时间甲" }, "reply_json": { "found": true, "value": "\\"立项\\" 后 3 天", "quote": "立项后3天" } },
                  { "call_kind": "抽取", "match": { "field_name": "时间乙" }, "reply_json": { "found": true, "value": "\\"上线\\" 后 5 天", "quote": "上线后5天" } }
                ]
                """);
        CallContext failCtx = registry.newCallContext();
        JsonNode failResp = failCtx.call(UnitCapabilities.COMPOSITE_FIELD, failAndRelUnclearReq);
        assertThat(failResp.has("ok")).isTrue();
        assertThat(findChildField(failResp, "min_score").path("status").asText())
                .isEqualTo("待引导");
        assertThat(findChildField(failResp, "rel_a").path("status").asText())
                .isEqualTo("待引导");
        JsonNode probs = failResp.path("ok").path("problems");
        assertThat(probs).hasSize(3);
        assertThat(probs.get(1).path("cause_problem_id").asText()).isEqualTo("p1");
        assertThat(probs.get(1).path("hand_to").asText()).isEqualTo("用户");
        assertThat(probs.get(2).path("hand_to").asText()).isEqualTo("用户");
        assertThat(probs.get(2).path("steps").get(0).path("result").asText())
                .isEqualTo("相对时间先后无法确定，不自动重试，直接请用户确认");
        assertThat(UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                .verify(failAndRelUnclearReq, failResp, failCtx.attachments())).isEmpty();
    }

    // =========================================================================
    // 6. UnitStateExpectation 单点篡改负向证明力测试与 CompositeFieldResult 构造不变量测试
    // =========================================================================

    private record CapturedCompositeRun(
            JsonNode input,
            JsonNode response,
            ObjectNode before,
            ObjectNode after
    ) {
    }

    private record TamperCase(String label, Supplier<Optional<String>> verifier) {
    }

    @Test
    void unitStateExpectationDetectsAllSinglePointTamperingsOnCompositeField() throws Exception {
        // 6.1 CompositeFieldResult 构造器强制 childInstance 与 childArgs 同现或同省
        InstanceSnapshot sampleSnap = new InstanceSnapshot(
                "r01", "r01", "inst/s1[r01]",
                me.mzj.baton.lang.inst.InstanceNodeKind.COMPOSITE,
                me.mzj.baton.lang.inst.InstanceTypeKind.STATIC_OR_BUILTIN,
                "def/comp_ut/host@1", null, null, null,
                me.mzj.baton.lang.inst.InstanceStatus.PROCESSING,
                false, null, null, List.of(), List.of()
        );
        assertThatThrownBy(() -> new CompositeFieldResult(sampleSnap, sampleSnap, null, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompositeFieldResult(sampleSnap, null, List.of(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // 6.2 捕获一条带 child_instance + child_args 的正向运行快照与一条无 child_instance 的正向运行快照
        CapturedCompositeRun withChildRun = captureCompositeRun("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/comp_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "正式总部：杭州文三路。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/comp_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }],
                        "fields": [
                          { "field": "memo", "quantity": "可选", "status": "已确认" }
                        ]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "hq_addr",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "定位出处", "reply_json": { "found": true, "quote": "正式总部：杭州文三路。" } },
                      { "call_kind": "字段校验（自然语言）", "reply_json": { "conclusion": "是", "evidence_quotes": [], "reason": "一致" } },
                      { "call_kind": "抽取", "match": { "field_name": "城市" }, "reply_json": { "found": true, "value": "杭州", "quote": "杭州" } },
                      { "call_kind": "抽取", "match": { "field_name": "街道" }, "reply_json": { "found": true, "value": "文三路", "quote": "文三路" } }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.COMPOSITE_FIELD,
                withChildRun.input(),
                withChildRun.response(),
                withChildRun.before(),
                withChildRun.after()
        )).isEmpty();

        CapturedCompositeRun noChildRun = captureCompositeRun("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/comp_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      { "execution_id": "r01", "doc": "src/d1", "source": "原始数据", "content": "全文未提任何地址。" }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/comp_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "hq_addr",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": [
                      { "call_kind": "定位出处", "reply_json": { "found": false, "result": "没有" } }
                    ]
                  }
                }
                """.formatted(HOST_TYPES_FINALIZED_JSON));
        assertThat(UnitStateExpectation.verify(
                UnitCapabilities.COMPOSITE_FIELD,
                noChildRun.input(),
                noChildRun.response(),
                noChildRun.before(),
                noChildRun.after()
        )).isEmpty();

        List<TamperCase> tamperCases = List.of(
                new TamperCase("01-scramble-ok-five-keys", () -> {
                    JsonNode origOk = withChildRun.response().get("ok");
                    ObjectNode badOk = NF.objectNode();
                    badOk.set("instance", origOk.get("instance").deepCopy());
                    badOk.set("child_args", origOk.get("child_args").deepCopy());
                    badOk.set("child_instance", origOk.get("child_instance").deepCopy());
                    badOk.set("deferred_checks", origOk.get("deferred_checks").deepCopy());
                    badOk.set("problems", origOk.get("problems").deepCopy());
                    ObjectNode badResp = NF.objectNode();
                    badResp.set("ok", badOk);
                    assertThat(JsonResultComparator.equalsStrict(withChildRun.response(), badResp)).isTrue();
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            withChildRun.input(),
                            badResp,
                            withChildRun.before(),
                            withChildRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("02-remove-child-args-keep-child-instance", () -> {
                    ObjectNode badResp = withChildRun.response().deepCopy();
                    ((ObjectNode) badResp.get("ok")).remove("child_args");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            withChildRun.input(),
                            badResp,
                            withChildRun.before(),
                            withChildRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("03-tamper-ok-child-instance-mismatch-with-after", () -> {
                    ObjectNode badResp = withChildRun.response().deepCopy();
                    ((ObjectNode) badResp.path("ok").path("child_instance").path("fields").get(0).path("result"))
                            .put("value", "被篡改的城市");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            withChildRun.input(),
                            badResp,
                            withChildRun.before(),
                            withChildRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("04-scramble-child-args-three-keys", () -> {
                    ObjectNode badResp = withChildRun.response().deepCopy();
                    JsonNode origArg = badResp.path("ok").path("child_args").get(0);
                    ObjectNode scrambledArg = NF.objectNode();
                    scrambledArg.put("passing_mode", origArg.get("passing_mode").asText());
                    scrambledArg.put("param", origArg.get("param").asText());
                    scrambledArg.set("value", origArg.get("value").deepCopy());
                    ((ArrayNode) badResp.path("ok").get("child_args")).set(0, scrambledArg);
                    assertThat(JsonResultComparator.equalsStrict(withChildRun.response(), badResp)).isTrue();
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            withChildRun.input(),
                            badResp,
                            withChildRun.before(),
                            withChildRun.after()
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("05-newly-created-child-marked-completed-invariant-7", () -> {
                    ObjectNode badAfter = withChildRun.after().deepCopy();
                    ObjectNode badResp = withChildRun.response().deepCopy();
                    ((ObjectNode) badAfter.path("instances").get(1)).put("status", "已完成");
                    ((ObjectNode) badResp.path("ok").path("child_instance")).put("status", "已完成");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            withChildRun.input(),
                            badResp,
                            withChildRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("06-orphan-active-child-unbound-in-parent-invariant-5", () -> {
                    ObjectNode badAfter = withChildRun.after().deepCopy();
                    ObjectNode orphanChild = badAfter.path("instances").get(1).deepCopy();
                    orphanChild.put("instance_id", "r03");
                    orphanChild.put("position", "inst/s1[r01]/hq_addr[r03]");
                    ((ArrayNode) badAfter.get("allocated_ids")).add("r03");
                    ((ArrayNode) badAfter.get("instances")).add(orphanChild);
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            withChildRun.input(),
                            withChildRun.response(),
                            withChildRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("07-no-child-ok-response-leaks-allocated-id-invariant-9", () -> {
                    ObjectNode badAfter = noChildRun.after().deepCopy();
                    ((ArrayNode) badAfter.get("allocated_ids")).add("r02");
                    return UnitStateExpectation.verify(
                            UnitCapabilities.COMPOSITE_FIELD,
                            noChildRun.input(),
                            noChildRun.response(),
                            noChildRun.before(),
                            badAfter
                    ).map(RunStateExpectation.Mismatch::summary);
                }),
                new TamperCase("08-missing-unit-state-attachment", () ->
                        UnitStateExpectation.forCapability(UnitCapabilities.COMPOSITE_FIELD)
                                .verify(withChildRun.input(), withChildRun.response(), Map.of())
                                .map(PostStateVerifier.PostStateMismatch::summary)
                )
        );

        for (TamperCase tc : tamperCases) {
            Optional<String> detected = tc.verifier().get();
            assertThat(detected)
                    .as("单点篡改 [" + tc.label() + "] 必须被 UnitStateExpectation 精准检出")
                    .isPresent();
            assertThat(detected.get()).isNotBlank();
        }
    }

    private static JsonNode buildSiblingUnlockRequest(String finalizedJson, String stepsJson) throws Exception {
        return MAPPER.readTree("""
                {
                  "state": {
                    "finalized": %s,
                    "allocated_ids": ["r01"],
                    "executions": [
                      { "execution_id": "r01", "stage": "s1", "entry_type": "def/sib_ut/host@1", "status": "执行中" }
                    ],
                    "material_docs": [
                      {
                        "execution_id": "r01",
                        "doc": "src/d1",
                        "source": "原始数据",
                        "content": "分值60至90，备选95；立项后3天与上线后5天。"
                      }
                    ],
                    "instances": [
                      {
                        "instance_id": "r01",
                        "execution_id": "r01",
                        "type": "def/sib_ut/host@1",
                        "status": "处理中",
                        "materials": [{ "position": "src/d1", "source": "上层传下" }]
                      }
                    ]
                  },
                  "instance_id": "r01",
                  "field": "box",
                  "fake_ai": {
                    "format": "baton-fake-ai/1",
                    "steps": %s
                  }
                }
                """.formatted(finalizedJson, stepsJson));
    }

    private static JsonNode findChildField(JsonNode response, String fieldIdent) {
        for (JsonNode f : response.path("ok").path("child_instance").path("fields")) {
            if (fieldIdent.equals(f.path("field").asText())) {
                return f;
            }
        }
        throw new AssertionError("未在 child_instance.fields 中找到字段: " + fieldIdent);
    }

    private static CapturedCompositeRun captureCompositeRun(String requestJson) throws Exception {
        JsonNode req = MAPPER.readTree(requestJson);
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode resp = ctx.call(UnitCapabilities.COMPOSITE_FIELD, req);
        assertThat(resp.has("ok")).as("预期正向运行返回 ok，实际为: " + resp).isTrue();
        JsonNode states = ctx.attachments().get(UnitCapabilities.STATE_ATTACHMENT);
        assertThat(states).isNotNull();
        return new CapturedCompositeRun(
                req,
                resp,
                (ObjectNode) states.get("before"),
                (ObjectNode) states.get("after")
        );
    }
}
