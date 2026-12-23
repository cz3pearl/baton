package me.mzj.baton.lang.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CallTraceNode;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.EvalCapabilities;
import me.mzj.baton.lang.cases.LexCapabilities;
import me.mzj.baton.lang.cases.SyntaxCapabilities;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.workbench.BatonWorkbenchProperties;
import me.mzj.baton.workbench.WorkbenchCaseRepository;
import me.mzj.baton.workbench.WorkbenchDtos.TryRequest;
import me.mzj.baton.workbench.WorkbenchDtos.TryResponse;
import me.mzj.baton.workbench.WorkbenchService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 4.3 表达式四值求值专项测试矩阵：
 * <ol>
 *   <li>通过 {@link CaseRunner#createDefault()} 运行 {@code /lang/TC-EVAL.json} 全量 94 条用例并逐条核对规范 JSON 键序逐字节一致；</li>
 *   <li>基于正向验证通过的自包含合法基线（含附录 A 三处语言原文字段含英文双引号合法放行及空可选宿主动态子字段正向基线），逐项验证全部 36 项单点反例；</li>
 *   <li>验证公历 400 年全周期（{@code 146,097} 天）序数连续性（跨公元前后、整百平年、四百年闰年）及正负 {@code 2147483647} 月/天与 {@code 306783378} 周极值零溢出比较；</li>
 *   <li>验证 {@link CallContext} 跨层调用树（{@code eval.expression -> syntax.expression -> lex.*}）及非字符串 {@code expression} 第 2 层直接拦截隔离；</li>
 *   <li>验证 {@code me.mzj.baton.lang.*} 仅挂载 Jackson 三 JAR 的独立 {@code javac} 纯净编译。</li>
 * </ol>
 */
class ExpressionEvaluatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    /**
     * 自包含合法求值基线：
     * 完整包含 types、dynamic_types、self_field、bindings，覆盖静态复合类型、引用列表、链式引用、
     * 内嵌 value_type_def / composite_type_def 定义字段、附录 A 三处语言原文字段（composite_type_def#sentence、
     * check#content、argument#value）含英文双引号合法放行，以及两个空可选复合宿主 h1 / h2。
     */
    private static final String RICH_VALID_BASELINE_JSON = """
            {
              "expression": "{p} 属于 def/demo/person@1 且 {p.name} 等于 \\"张三\\" 且 {cur_item} 等于 10 且 {dyn_num_val} 属于 {vtd_binding} 且 {ctd_binding.sentence} 不等于 \\"普通无引号\\" 且 {chain_ref} 等于 \\"链式终点\\"",
              "types": [
                {
                  "identifier": "def/demo/tag",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "标签",
                  "sentence": "标签{label}。",
                  "fields": [
                    {
                      "identifier": "label",
                      "name": "标签文字",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "description": "标签文字内容"
                    }
                  ]
                },
                {
                  "identifier": "def/demo/def_carrier",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "定义载体",
                  "sentence": "载体{inner_vdef}。",
                  "fields": [
                    {
                      "identifier": "inner_vdef",
                      "name": "内层值定义",
                      "quantity": "必填",
                      "type": "def/core/value_type_def",
                      "description": "内层值类型定义"
                    }
                  ]
                },
                {
                  "identifier": "def/demo/holder",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "动态宿主",
                  "sentence": "宿主{req_carrier}，[{opt_carrier} | 无可选载体]，{comp_def}，[{dyn_sub} | 无动态子项]，{val_def}，[{dyn_val_list} | 无动态列表]，[{bridged_val} | 无桥接值]。",
                  "fields": [
                    {
                      "identifier": "req_carrier",
                      "name": "必填载体",
                      "quantity": "必填",
                      "type": "def/demo/def_carrier@1"
                    },
                    {
                      "identifier": "opt_carrier",
                      "name": "可选载体",
                      "quantity": "可选",
                      "type": "def/demo/def_carrier@1"
                    },
                    {
                      "identifier": "comp_def",
                      "name": "动态复合定义",
                      "quantity": "必填",
                      "type": "def/core/composite_type_def",
                      "description": "定义动态复合子类型"
                    },
                    {
                      "identifier": "dyn_sub",
                      "name": "动态复合子项",
                      "quantity": "可选",
                      "type": "{comp_def}",
                      "description": "按动态复合定义提取"
                    },
                    {
                      "identifier": "val_def",
                      "name": "动态值定义",
                      "quantity": "必填",
                      "type": "def/core/value_type_def",
                      "description": "定义动态值类型"
                    },
                    {
                      "identifier": "dyn_val_list",
                      "name": "动态值列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "{val_def}",
                      "description": "按动态值定义提取列表"
                    },
                    {
                      "identifier": "bridged_val",
                      "name": "桥接动态值",
                      "quantity": "可选",
                      "type": "{req_carrier.inner_vdef}",
                      "description": "经必填载体取内层值定义"
                    }
                  ]
                },
                {
                  "identifier": "def/demo/person",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "人员",
                  "params": [
                    {
                      "identifier": "region",
                      "name": "默认地区",
                      "quantity": "可选",
                      "type": "def/core/text"
                    }
                  ],
                  "sentence": "{name}[主签{primary_tag} | 无主签][标签{tags} | 无标签][首选{fav_tag} | 无首选][备选{backup_tags} | 无备选]。",
                  "fields": [
                    {
                      "identifier": "name",
                      "name": "姓名",
                      "quantity": "必填",
                      "type": "def/core/text",
                      "description": "人员姓名"
                    },
                    {
                      "identifier": "primary_tag",
                      "name": "主标签对象",
                      "quantity": "可选",
                      "type": "def/demo/tag@1"
                    },
                    {
                      "identifier": "tags",
                      "name": "标签列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "def/core/text",
                      "description": "候选标签列表"
                    },
                    {
                      "identifier": "fav_tag",
                      "name": "首选标签",
                      "quantity": "可选",
                      "ref_target": "tags",
                      "description": "引用前序标签列表"
                    },
                    {
                      "identifier": "backup_tags",
                      "name": "备选标签列表",
                      "quantity": "列表",
                      "list_spec": { "min_items": 0 },
                      "type": "def/core/text",
                      "description": "后序备选标签列表"
                    }
                  ],
                  "type_checks": [
                    {
                      "scope": "本身",
                      "form": "表达式",
                      "content": "{primary_tag} 为空 或 {primary_tag} 属于 def/demo/tag@1"
                    }
                  ]
                }
              ],
              "dynamic_types": {
                "dyn/s1[r01]/plain_text_vt": {
                  "kind": "value_type",
                  "base": "def/core/text",
                  "options": [],
                  "options_ordered": false
                },
                "dyn/s1[r01]/num_opt_vt": {
                  "kind": "value_type",
                  "base": "def/core/number",
                  "options": ["10", "20"],
                  "options_ordered": false
                },
                "dyn/s1[r01]/ordered_text_vt": {
                  "kind": "value_type",
                  "base": "def/core/text",
                  "options": ["低", "中", "高"],
                  "options_ordered": true
                },
                "dyn/s1[r01]/reltime_vt": {
                  "kind": "value_type",
                  "base": "def/core/relative_time",
                  "options": [],
                  "options_ordered": false,
                  "min_value": "\\"上线\\" 后 28 天",
                  "max_value": "\\"上线\\" 后 1 月"
                },
                "dyn/s1[r01]/num_vt": {
                  "kind": "value_type",
                  "base": "def/core/number",
                  "options": [],
                  "options_ordered": false,
                  "min_value": "0",
                  "max_value": "100"
                }
              },
              "self_field": "cur_item",
              "bindings": {
                "cur_item": {
                  "type": "def/core/number",
                  "value": "10"
                },
                "p": {
                  "type": "def/demo/person@1",
                  "fields": {
                    "name": { "type": "def/core/text", "value": "张三" },
                    "primary_tag": { "type": "def/demo/tag@1", "empty": true },
                    "tags": {
                      "type": "def/core/text",
                      "items": [
                        { "item_id": "m1", "type": "def/core/text", "value": "核心" }
                      ]
                    },
                    "fav_tag": { "kind": "ref", "target_type": "def/core/text", "empty": true },
                    "backup_tags": { "type": "def/core/text", "items": [] }
                  }
                },
                "vtd_binding": {
                  "type": "def/core/value_type_def",
                  "defined_type": "dyn/s1[r01]/num_vt",
                  "fields": {
                    "readable_name": { "type": "def/core/text", "value": "百分制分值" },
                    "description": { "type": "def/core/text", "value": "0到100分" },
                    "base": { "type": "def/core/type_ref", "value": "def/core/number" },
                    "options": { "type": "def/core/number", "items": [] },
                    "options_ordered": { "type": "def/core/boolean", "value": "否" },
                    "min_value": { "type": "def/core/number", "value": "0" },
                    "max_value": { "type": "def/core/number", "value": "100" }
                  }
                },
                "dyn_num_val": {
                  "type": "dyn/s1[r01]/num_vt",
                  "value": "60"
                },
                "pending_text": {
                  "type": "def/core/text",
                  "value": "待定文本",
                  "pending": true
                },
                "ctd_binding": {
                  "type": "def/core/composite_type_def",
                  "defined_type": "dyn/s1[r01]/scene_ct",
                  "fields": {
                    "readable_name": { "type": "def/core/text", "value": "场景" },
                    "name": { "type": "def/core/text", "value": "业务场景" },
                    "description": { "type": "def/core/text", "empty": true },
                    "params": { "type": "def/core/param", "items": [] },
                    "sentence": { "type": "def/core/text", "value": "场景{title}含原文\\"引号\\"。" },
                    "fields": {
                      "type": "def/core/field",
                      "items": [
                        {
                          "type": "def/core/field",
                          "fields": {
                            "identifier": { "type": "def/core/text", "value": "title" },
                            "name": { "type": "def/core/text", "value": "标题" },
                            "quantity": { "type": "def/core/text", "value": "必填" },
                            "list_spec": { "type": "def/core/list_spec", "empty": true },
                            "type": { "type": "def/core/type_ref", "value": "def/core/text" },
                            "ref_target": { "type": "def/core/text", "empty": true },
                            "arguments": {
                              "type": "def/core/argument",
                              "items": [
                                {
                                  "type": "def/core/argument",
                                  "fields": {
                                    "param": { "type": "def/core/text", "value": "region" },
                                    "value": { "type": "def/core/text", "value": "\\"中国\\"" }
                                  }
                                }
                              ]
                            },
                            "description": { "type": "def/core/text", "value": "场景标题" },
                            "field_checks": { "type": "def/core/check", "items": [] }
                          }
                        }
                      ]
                    },
                    "type_checks": {
                      "type": "def/core/check",
                      "items": [
                        {
                          "type": "def/core/check",
                          "fields": {
                            "scope": { "type": "def/core/text", "value": "本身" },
                            "form": { "type": "def/core/text", "value": "表达式" },
                            "content": { "type": "def/core/text", "value": "{title} 不等于 \\"禁止词\\"" }
                          }
                        }
                      ]
                    }
                  }
                },
                "tag_refs": {
                  "kind": "ref_list",
                  "target_type": "def/core/text",
                  "items": [
                    {
                      "item_id": "d1",
                      "kind": "ref",
                      "target_id": "m1",
                      "target": {
                        "item_id": "m1",
                        "type": "def/core/text",
                        "value": "核心"
                      }
                    }
                  ]
                },
                "chain_ref": {
                  "kind": "ref",
                  "target_id": "d1",
                  "target": {
                    "kind": "ref",
                    "target_id": "m1",
                    "target": {
                      "type": "def/core/text",
                      "value": "链式终点"
                    }
                  }
                },
                "h1": {
                  "type": "def/demo/holder@1",
                  "empty": true,
                  "optional": true
                },
                "h2": {
                  "type": "def/demo/holder@1",
                  "empty": true,
                  "optional": true
                }
              }
            }
            """;

    @Test
    void tcEvalAll94CasesPassAndMatchExpectedByteForByteInCanonicalKeyOrder() throws Exception {
        CaseGroupFile group;
        try (InputStream in = ExpressionEvaluatorTest.class.getResourceAsStream("/lang/TC-EVAL.json")) {
            assertThat(in).as("类路径下必须存在 /lang/TC-EVAL.json").isNotNull();
            group = CaseFileReader.read(in);
        }
        assertThat(group.group()).isEqualTo("TC-EVAL");
        assertThat(group.cases()).hasSize(94);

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
    void singlePointCounterexampleMatrixOf36CasesFromVerifiedBaseline() throws Exception {
        // 1. 先正向验证合法基线（含附录 A 三处语言原文字段含英文双引号合法放行）求值通过
        JsonNode baselineNode = MAPPER.readTree(RICH_VALID_BASELINE_JSON);
        assertThat(
                baselineNode.at("/bindings/ctd_binding/fields/sentence/value").asText()
        ).contains("\"");
        assertThat(
                baselineNode.at("/bindings/ctd_binding/fields/fields/items/0/fields/arguments/items/0/fields/value/value").asText()
        ).contains("\"");
        assertThat(
                baselineNode.at("/bindings/ctd_binding/fields/type_checks/items/0/fields/content/value").asText()
        ).contains("\"");

        assertEvalOk(baselineNode, "成立", true);
        assertThat(ExpressionEvaluator.evaluateJsonInput(baselineNode)).isEqualTo(EvalResult.TRUE);

        // 对照反例 35 的正向同宿主动态复合子字段基线：{h1.dyn_sub} 等于 {h1.dyn_sub} -> "因空不成立"
        ObjectNode sameEmptyHolderDynComp = (ObjectNode) baselineNode.deepCopy();
        sameEmptyHolderDynComp.put("expression", "{h1.dyn_sub} 等于 {h1.dyn_sub}");
        assertEvalOk(sameEmptyHolderDynComp, "因空不成立", false);

        // 对照反例 36 的正向空可选宿主动态值列表判空基线：{h1.dyn_val_list} 为空 -> "成立"
        ObjectNode emptyHolderDynListIsEmpty = (ObjectNode) baselineNode.deepCopy();
        emptyHolderDynListIsEmpty.put("expression", "{h1.dyn_val_list} 为空");
        assertEvalOk(emptyHolderDynListIsEmpty, "成立", true);

        // 2. 在已验证通过的合法基线上每次仅做一处单点改动，验证序号 1–36 全部反例
        List<SinglePointCounterexample> cases = new ArrayList<>();

        // 1. 01-top-null：顶层输入替换为 JSON null
        cases.add(new SinglePointCounterexample(
                "01-top-null",
                NullNode.instance,
                EvalErrorCode.FORMAT_STRUCTURE_INVALID
        ));

        // 2. 02-top-scalar-string：顶层输入替换为字符串 "1 等于 1"
        cases.add(new SinglePointCounterexample(
                "02-top-scalar-string",
                NF.textNode("1 等于 1"),
                EvalErrorCode.FORMAT_STRUCTURE_INVALID
        ));

        // 3. 03-top-empty-object：顶层输入替换为空对象 {}
        cases.add(new SinglePointCounterexample(
                "03-top-empty-object",
                NF.objectNode(),
                EvalErrorCode.FORMAT_STRUCTURE_INVALID
        ));

        // 4. 04-top-prop-empty-array：顶层直接属性 types 设为空数组 []
        cases.add(mutatedBaseline(
                "04-top-prop-empty-array",
                EvalErrorCode.FORMAT_STRUCTURE_INVALID,
                root -> root.set("types", NF.arrayNode())
        ));

        // 5. 05-top-prop-null：顶层直接属性 self_field 设为 null
        cases.add(mutatedBaseline(
                "05-top-prop-null",
                EvalErrorCode.FORMAT_STRUCTURE_INVALID,
                root -> root.putNull("self_field")
        ));

        // 6. 06-top-unknown-key-extra：顶层新增未知键 "extra": 1
        cases.add(mutatedBaseline(
                "06-top-unknown-key-extra",
                EvalErrorCode.FORMAT_KEY_UNKNOWN,
                root -> root.put("extra", 1)
        ));

        // 7. 07-top-unknown-key-state：顶层新增无状态能力禁传的 "state": {"allocated_ids": ["r01"]}
        cases.add(mutatedBaseline(
                "07-top-unknown-key-state",
                EvalErrorCode.FORMAT_KEY_UNKNOWN,
                root -> {
                    ObjectNode state = NF.objectNode();
                    state.set("allocated_ids", NF.arrayNode().add("r01"));
                    root.set("state", state);
                }
        ));

        // 8. 08-top-missing-expression：从含合法 bindings 的基线中仅移除 "expression" 键
        cases.add(mutatedBaseline(
                "08-top-missing-expression",
                EvalErrorCode.FORMAT_KEY_MISSING,
                root -> root.remove("expression")
        ));

        // 9. 09-top-types-not-array：顶层 "types" 改为非空对象 {"a": 1}
        cases.add(mutatedBaseline(
                "09-top-types-not-array",
                EvalErrorCode.FORMAT_STRUCTURE_INVALID,
                root -> root.set("types", NF.objectNode().put("a", 1))
        ));

        // 10. 10-top-expr-boolean：顶层 "expression" 改为布尔 true
        cases.add(mutatedBaseline(
                "10-top-expr-boolean",
                EvalErrorCode.FORMAT_VALUE_INVALID,
                root -> root.put("expression", true)
        ));

        // 11. 11-top-self-field-empty-str：顶层 "self_field" 改为空字符串 ""
        cases.add(mutatedBaseline(
                "11-top-self-field-empty-str",
                EvalErrorCode.FORMAT_VALUE_INVALID,
                root -> root.put("self_field", "")
        ));

        // 12. 12-syntax-unbalanced-paren：顶层 "expression" 改为 "(1 等于 1"
        cases.add(mutatedBaseline(
                "12-syntax-unbalanced-paren",
                EvalErrorCode.EXPRESSION_INVALID,
                root -> root.put("expression", "(1 等于 1")
        ));

        // 13. 13-types-duplicate-version：types 数组中重复放入同一 (identifier, version) 条目
        cases.add(mutatedBaseline(
                "13-types-duplicate-version",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ArrayNode types = (ArrayNode) root.get("types");
                    types.add(types.get(0).deepCopy());
                }
        ));

        // 14. 14-types-param-field-same-ident：types 条目新增一个与已有字段同 identifier 的参数（违反 S20）
        cases.add(mutatedBaseline(
                "14-types-param-field-same-ident",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ObjectNode person = findTypeEntry(root, "def/demo/person");
                    ArrayNode params = (ArrayNode) person.get("params");
                    ObjectNode conflictParam = NF.objectNode();
                    conflictParam.put("identifier", "name");
                    conflictParam.put("name", "外部姓名参数");
                    conflictParam.put("quantity", "可选");
                    conflictParam.put("type", "def/core/text");
                    params.add(conflictParam);
                }
        ));

        // 15. 15-types-unversioned-static-ref：types 条目字段 type 改为不带版本的静态类型名
        cases.add(mutatedBaseline(
                "15-types-unversioned-static-ref",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ObjectNode person = findTypeEntry(root, "def/demo/person");
                    findTypeField(person, "primary_tag").put("type", "def/demo/tag");
                }
        ));

        // 16. 16-types-unresolved-expr-type-lit：types 条目类型校验表达式中引用不存在的静态版本 def/demo/ghost@9
        cases.add(mutatedBaseline(
                "16-types-unresolved-expr-type-lit",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ObjectNode person = findTypeEntry(root, "def/demo/person");
                    ObjectNode tc0 = (ObjectNode) person.get("type_checks").get(0);
                    tc0.put("content", "{primary_tag} 为空 或 {primary_tag} 属于 def/demo/ghost@9");
                }
        ));

        // 17. 17-types-ref-target-violates-s9：types 条目引用字段 ref_target 改为指向排在后面的列表字段（违反 S9）
        cases.add(mutatedBaseline(
                "17-types-ref-target-violates-s9",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ObjectNode person = findTypeEntry(root, "def/demo/person");
                    findTypeField(person, "fav_tag").put("ref_target", "backup_tags");
                }
        ));

        // 18. 18-types-dyn-path-violates-s16：types 条目 {path} 字段改为经过可选复合字段（违反 S16）
        cases.add(mutatedBaseline(
                "18-types-dyn-path-violates-s16",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ObjectNode holder = findTypeEntry(root, "def/demo/holder");
                    findTypeField(holder, "bridged_val").put("type", "{opt_carrier.inner_vdef}");
                }
        ));

        // 19. 19-dyntypes-key-has-member-hash：dynamic_types 键名改为带 # 成员的 "dyn/s1[r01]/vf#base"
        cases.add(mutatedBaseline(
                "19-dyntypes-key-has-member-hash",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> {
                    ObjectNode dynTypes = (ObjectNode) root.get("dynamic_types");
                    JsonNode moved = dynTypes.remove("dyn/s1[r01]/plain_text_vt");
                    dynTypes.set("dyn/s1[r01]/vf#base", moved);
                }
        ));

        // 20. 20-dyntypes-vtd-bounds-on-text：dynamic_types 的 value_type 在 base: "def/core/text" 下添加 "min_value": "甲"
        cases.add(mutatedBaseline(
                "20-dyntypes-vtd-bounds-on-text",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/dynamic_types/dyn~1s1[r01]~1plain_text_vt"))
                        .put("min_value", "甲")
        ));

        // 21. 21-dyntypes-vtd-ordered-base-flag：base: "def/core/number" 下将 options_ordered 改为 true
        cases.add(mutatedBaseline(
                "21-dyntypes-vtd-ordered-base-flag",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/dynamic_types/dyn~1s1[r01]~1num_opt_vt"))
                        .put("options_ordered", true)
        ));

        // 22. 22-dyntypes-vtd-ordered-dup-opts：options_ordered: true 文本值类型将 options 改为含重复项 ["低", "低"]
        cases.add(mutatedBaseline(
                "22-dyntypes-vtd-ordered-dup-opts",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/dynamic_types/dyn~1s1[r01]~1ordered_text_vt"))
                        .set("options", NF.arrayNode().add("低").add("低"))
        ));

        // 23. 23-dyntypes-vtd-reltime-minmax-unclear：相对时间 value_type 设 min_value 为后 30 天、max_value 为后 1 月（得"不清楚"）
        cases.add(mutatedBaseline(
                "23-dyntypes-vtd-reltime-minmax-unclear",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/dynamic_types/dyn~1s1[r01]~1reltime_vt"))
                        .put("min_value", "\"上线\" 后 30 天")
        ));

        // 24. 24-dyntypes-spec-conflict-with-binding：dynamic_types 与 bindings 定义字段声明同名 dyn/…，单点改大 max_value 造成冲突
        cases.add(mutatedBaseline(
                "24-dyntypes-spec-conflict-with-binding",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/dynamic_types/dyn~1s1[r01]~1num_vt"))
                        .put("max_value", "200")
        ));

        // 25. 25-binding-key-invalid-ident：bindings 顶层新增非法键名 "$123_bad"
        cases.add(mutatedBaseline(
                "25-binding-key-invalid-ident",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.get("bindings")).set(
                        "$123_bad",
                        NF.objectNode().put("type", "def/core/number").put("value", "1")
                )
        ));

        // 26. 26-binding-subfield-with-optional：复合实例内部 fields 子字段上添加顶层专用 "optional": true
        cases.add(mutatedBaseline(
                "26-binding-subfield-with-optional",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/p/fields/name")).put("optional", true)
        ));

        // 27. 27-binding-pending-false：值绑定将 "pending": true 单点改为 "pending": false
        cases.add(mutatedBaseline(
                "27-binding-pending-false",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/pending_text")).put("pending", false)
        ));

        // 28. 28-binding-dyn-val-violates-max：动态值类型实例绑定的 "value" 单点改为超出 max_value 的数值
        cases.add(mutatedBaseline(
                "28-binding-dyn-val-violates-max",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/dyn_num_val")).put("value", "150")
        ));

        // 29. 29-binding-plain-text-with-quote：普通 def/core/text 字段绑定值改为含英文双引号
        cases.add(mutatedBaseline(
                "29-binding-plain-text-with-quote",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/p/fields/name")).put("value", "含\"引号")
        ));

        // 30. 30-binding-ref-self-id-equals-target：引用列表项将 item_id 改为等于其自身的 target_id
        cases.add(mutatedBaseline(
                "30-binding-ref-self-id-equals-target",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/tag_refs/items/0")).put("item_id", "m1")
        ));

        // 31. 31-binding-ref-target-item-id-mismatch：引用绑定将内嵌 target.item_id 改为与外层 target_id 不一致的 "m9"
        cases.add(mutatedBaseline(
                "31-binding-ref-target-item-id-mismatch",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/tag_refs/items/0/target")).put("item_id", "m9")
        ));

        // 32. 32-binding-ref-chain-cycle：链式引用第二跳的 target_id 改回第一跳 d1 形成 d1 -> d1 引用环
        cases.add(mutatedBaseline(
                "32-binding-ref-chain-cycle",
                EvalErrorCode.EVAL_BINDING_INVALID,
                root -> ((ObjectNode) root.at("/bindings/chain_ref/target")).put("target_id", "d1")
        ));

        // 33. 33-s11-before-s12-across-tree：左支静态 S12 错误 1 等于 "文本"，右支不存在子字段 {p.no_such_field}，整树第一遍 S11 优先报出
        cases.add(mutatedBaseline(
                "33-s11-before-s12-across-tree",
                EvalErrorCode.EVAL_NAME_UNRESOLVED,
                root -> root.put("expression", "1 等于 \"文本\" 且 {p.no_such_field} 等于 \"张三\"")
        ));

        // 34. 34-s12-unknown-type-literal：基线表达式类型字面量单点改为未在 types 出现的 def/demo/person@99
        cases.add(mutatedBaseline(
                "34-s12-unknown-type-literal",
                EvalErrorCode.EVAL_TYPE_INVALID,
                root -> root.put(
                        "expression",
                        root.get("expression").asText().replace("def/demo/person@1", "def/demo/person@99")
                )
        ));

        // 35. 35-s12-empty-holders-diff-dyn-comp：两个同类型不同顶层名字的空可选复合实例 h1、h2 比较动态复合子字段 {h1.dyn_sub} 等于 {h2.dyn_sub}
        cases.add(mutatedBaseline(
                "35-s12-empty-holders-diff-dyn-comp",
                EvalErrorCode.EVAL_TYPE_INVALID,
                root -> root.put("expression", "{h1.dyn_sub} 等于 {h2.dyn_sub}")
        ));

        // 36. 36-runtime-empty-holder-dyn-list-elem：空可选复合实例 h1 下的动态值类型列表终点 10 属于 {h1.dyn_val_list}
        cases.add(mutatedBaseline(
                "36-runtime-empty-holder-dyn-list-elem",
                EvalErrorCode.EVAL_PENDING_TYPE_INCOMPATIBLE,
                root -> root.put("expression", "10 属于 {h1.dyn_val_list}")
        ));

        assertThat(cases).hasSize(36);

        CapabilityRegistry reg = DefaultCapabilities.registry();
        for (SinglePointCounterexample c : cases) {
            CallContext ctx = reg.newCallContext();
            JsonNode out = ctx.call(EvalCapabilities.EVAL_EXPRESSION, c.input());
            assertThat(out)
                    .as("反例 [" + c.label() + "] 返回值不能为空")
                    .isNotNull();
            assertThat(out.isObject() && out.size() == 1 && out.has("error"))
                    .as("反例 [" + c.label() + "] 应返回单一 error 对象，实际为: " + out)
                    .isTrue();
            assertThat(out.get("error").asText())
                    .as("反例 [" + c.label() + "] 期望错误码 " + c.expectedError() + "，实际为: " + out)
                    .isEqualTo(c.expectedError().name());

            assertThatThrownBy(() -> ExpressionEvaluator.evaluateJsonInput(c.input()))
                    .as("反例 [" + c.label() + "] 直接调用 ExpressionEvaluator.evaluateJsonInput 应抛相同错误码")
                    .isInstanceOf(EvalException.class)
                    .extracting(ex -> ((EvalException) ex).code())
                    .isEqualTo(c.expectedError());
        }
    }

    @Test
    void relativeTime400YearFullCycleOrdinalContinuityAndIntMaxExtremesNeverOverflow() {
        // 1. 跨公元前后（-5 年至 +5 年）相邻公历日序数差恒为 1
        Long prevAcrossBceCe = null;
        for (long y = -5L; y <= 5L; y++) {
            for (int m = 1; m <= 12; m++) {
                int dim = RelativeTimeOrderComparator.daysInMonth(y, m);
                for (int d = 1; d <= dim; d++) {
                    long ord = RelativeTimeOrderComparator.toOrdinalDay(y, m, d);
                    if (prevAcrossBceCe != null) {
                        assertThat(ord - prevAcrossBceCe)
                                .as("跨公元前后日期 %d-%02d-%02d 序数差必须为 1", y, m, d)
                                .isEqualTo(1L);
                    }
                    prevAcrossBceCe = ord;
                }
            }
        }

        // 2. 整百平年（2100、2200、2300）与四百年闰年（2000、2400）核对，及 2000-01-01 至 2399-12-31 共 146,097 天连续性
        assertThat(RelativeTimeOrderComparator.isLeapYear(2000L)).isTrue();
        assertThat(RelativeTimeOrderComparator.isLeapYear(2100L)).isFalse();
        assertThat(RelativeTimeOrderComparator.isLeapYear(2200L)).isFalse();
        assertThat(RelativeTimeOrderComparator.isLeapYear(2300L)).isFalse();
        assertThat(RelativeTimeOrderComparator.isLeapYear(2400L)).isTrue();
        assertThat(RelativeTimeOrderComparator.daysInMonth(2000L, 2)).isEqualTo(29);
        assertThat(RelativeTimeOrderComparator.daysInMonth(2100L, 2)).isEqualTo(28);
        assertThat(RelativeTimeOrderComparator.daysInMonth(2200L, 2)).isEqualTo(28);
        assertThat(RelativeTimeOrderComparator.daysInMonth(2300L, 2)).isEqualTo(28);
        assertThat(RelativeTimeOrderComparator.daysInMonth(2400L, 2)).isEqualTo(29);
        assertThat(
                RelativeTimeOrderComparator.toOrdinalDay(2400L, 3, 1)
                        - RelativeTimeOrderComparator.toOrdinalDay(2400L, 2, 29)
        ).isEqualTo(1L);
        assertThat(
                RelativeTimeOrderComparator.toOrdinalDay(2400L, 2, 29)
                        - RelativeTimeOrderComparator.toOrdinalDay(2400L, 2, 28)
        ).isEqualTo(1L);

        int dayCount400Y = 0;
        Long prevOrd = null;
        for (long y = 2000L; y < 2400L; y++) {
            for (int m = 1; m <= 12; m++) {
                int dim = RelativeTimeOrderComparator.daysInMonth(y, m);
                for (int d = 1; d <= dim; d++) {
                    long ord = RelativeTimeOrderComparator.toOrdinalDay(y, m, d);
                    if (prevOrd != null) {
                        assertThat(ord - prevOrd)
                                .as("400 年周期日期 %d-%02d-%02d 序数差必须为 1", y, m, d)
                                .isEqualTo(1L);
                    }
                    prevOrd = ord;
                    dayCount400Y++;
                }
            }
        }
        assertThat(dayCount400Y).isEqualTo(146_097);
        assertThat(
                RelativeTimeOrderComparator.toOrdinalDay(2400L, 1, 1)
                        - RelativeTimeOrderComparator.toOrdinalDay(2000L, 1, 1)
        ).isEqualTo(146_097L);
        assertThat(RelativeTimeOrderComparator.toOrdinalDay(2400L, 1, 1) - prevOrd).isEqualTo(1L);

        // 3. 正负 Integer.MAX_VALUE（2147483647）月/天与 306783378 周（306783378 * 7 = 2147483646）极值比较零溢出
        assertEvalOk(
                NF.objectNode().put("expression", "\"上线\" 后 2147483647 月 不低于 \"上线\" 后 2147483647 天"),
                "成立",
                true
        );
        assertEvalOk(
                NF.objectNode().put("expression", "\"上线\" 前 2147483647 月 不高于 \"上线\" 前 2147483647 天"),
                "成立",
                true
        );
        assertEvalOk(
                NF.objectNode().put("expression", "\"上线\" 前 2147483647 月 不低于 \"上线\" 前 2147483647 天"),
                "不成立",
                false
        );
        assertEvalOk(
                NF.objectNode().put("expression", "\"上线\" 后 306783378 周 不高于 \"上线\" 后 2147483647 天"),
                "成立",
                true
        );
        assertEvalOk(
                NF.objectNode().put("expression", "\"上线\" 前 306783378 周 不低于 \"上线\" 前 2147483647 天"),
                "成立",
                true
        );
    }

    @Test
    void callContextRecordsThreeLayerTraceAndIsolatesNonStringExpressionAtLayer2() throws Exception {
        CapabilityRegistry reg = DefaultCapabilities.registry();

        // 1. 含名字路径、类型字面量与值字面量的求值请求，记录完整三层调用链 eval.expression -> syntax.expression -> lex.*
        ObjectNode req = (ObjectNode) MAPPER.readTree(RICH_VALID_BASELINE_JSON);
        req.put("expression", "{p} 属于 def/demo/person@1 且 {p.name} 等于 \"张三\" 且 {cur_item} 等于 10");

        CallContext ctx = reg.newCallContext();
        JsonNode out = ctx.call(EvalCapabilities.EVAL_EXPRESSION, req);
        ObjectNode expectedOk = NF.objectNode();
        expectedOk.put("result", "成立");
        expectedOk.put("passed", true);
        ObjectNode expectedRoot = NF.objectNode();
        expectedRoot.set("ok", expectedOk);
        assertThat(CanonicalJsonPrinter.printJsonNode(out))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(expectedRoot));

        CallTraceNode rootTrace = ctx.rootTrace();
        assertThat(rootTrace).isNotNull();
        assertThat(rootTrace.capability()).isEqualTo(EvalCapabilities.EVAL_EXPRESSION);
        assertThat(rootTrace.exception()).isNull();
        assertThat(rootTrace.children())
                .extracting(CallTraceNode::capability)
                .containsExactly(SyntaxCapabilities.SYNTAX_EXPRESSION);

        CallTraceNode syntaxTrace = rootTrace.children().get(0);
        assertThat(syntaxTrace.exception()).isNull();
        assertThat(syntaxTrace.output().has("ok")).isTrue();
        assertThat(syntaxTrace.children())
                .extracting(CallTraceNode::capability)
                .contains(
                        LexCapabilities.LEX_IDENTIFIER,
                        LexCapabilities.LEX_TYPE,
                        LexCapabilities.LEX_LITERAL
                );

        // 2. 非字符串 {"expression": 123} 在第 2 层直接返回 FORMAT_VALUE_INVALID，不调用 syntax.expression，不抛 IllegalStateException
        ObjectNode badExprTypeInput = NF.objectNode().put("expression", 123);
        CallContext badCtx = reg.newCallContext();
        JsonNode badOut = badCtx.call(EvalCapabilities.EVAL_EXPRESSION, badExprTypeInput);
        assertThat(badOut.isObject() && badOut.size() == 1).isTrue();
        assertThat(badOut.path("error").asText()).isEqualTo(EvalErrorCode.FORMAT_VALUE_INVALID.name());
        assertThat(badCtx.rootTrace()).isNotNull();
        assertThat(badCtx.rootTrace().exception()).isNull();
        assertThat(badCtx.rootTrace().children()).isEmpty();

        // 3. 经 WorkbenchService.tryCapability 调用返回 OUTCOME_CAPABILITY_ERROR 且 errorCode == "FORMAT_VALUE_INVALID"
        WorkbenchService service = new WorkbenchService(
                reg,
                new WorkbenchCaseRepository(new BatonWorkbenchProperties(), reg),
                new CaseRunner(reg)
        );
        TryResponse tryRes = service.tryCapability(new TryRequest(
                EvalCapabilities.EVAL_EXPRESSION,
                "{\"expression\": 123}"
        ));
        assertThat(tryRes.outcome()).isEqualTo(WorkbenchService.OUTCOME_CAPABILITY_ERROR);
        assertThat(tryRes.errorCode()).isEqualTo("FORMAT_VALUE_INVALID");
        assertThat(tryRes.inputError()).isNull();
        assertThat(tryRes.runtimeError()).isNull();
        assertThat(tryRes.trace()).isNotNull();
        assertThat(tryRes.trace().children()).isEmpty();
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
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/eval/ExpressionEvaluator.class"))).isTrue();
        assertThat(Files.exists(classesOutDir.resolve("me/mzj/baton/lang/cases/EvalCapabilities.class"))).isTrue();
    }

    // =========================================================================
    // 内部测试辅助方法与静态记录（类名不以 Test 结尾，不被 Surefire 当作顶层测试类执行）
    // =========================================================================

    private static void assertEvalOk(JsonNode input, String expectedResultLabel, boolean expectedPassed) {
        CallContext ctx = DefaultCapabilities.registry().newCallContext();
        JsonNode actual = ctx.call(EvalCapabilities.EVAL_EXPRESSION, input);

        ObjectNode expectedOk = NF.objectNode();
        expectedOk.put("result", expectedResultLabel);
        expectedOk.put("passed", expectedPassed);
        ObjectNode expectedRoot = NF.objectNode();
        expectedRoot.set("ok", expectedOk);

        assertThat(CanonicalJsonPrinter.printJsonNode(actual))
                .isEqualTo(CanonicalJsonPrinter.printJsonNode(expectedRoot));
    }

    private static SinglePointCounterexample mutatedBaseline(
            String label,
            EvalErrorCode expectedError,
            Consumer<ObjectNode> singlePointMutator
    ) throws Exception {
        ObjectNode copy = (ObjectNode) MAPPER.readTree(RICH_VALID_BASELINE_JSON);
        singlePointMutator.accept(copy);
        return new SinglePointCounterexample(label, copy, expectedError);
    }

    private static ObjectNode findTypeEntry(ObjectNode root, String identifier) {
        ArrayNode types = (ArrayNode) root.get("types");
        for (JsonNode entry : types) {
            if (identifier.equals(entry.path("identifier").asText())) {
                return (ObjectNode) entry;
            }
        }
        throw new IllegalArgumentException("基线 types 中未找到类型: " + identifier);
    }

    private static ObjectNode findTypeField(ObjectNode typeEntry, String fieldIdent) {
        ArrayNode fields = (ArrayNode) typeEntry.get("fields");
        for (JsonNode field : fields) {
            if (fieldIdent.equals(field.path("identifier").asText())) {
                return (ObjectNode) field;
            }
        }
        throw new IllegalArgumentException(
                "基线类型 " + typeEntry.path("identifier").asText() + " 中未找到字段: " + fieldIdent
        );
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

    private record SinglePointCounterexample(
            String label,
            JsonNode input,
            EvalErrorCode expectedError
    ) {
    }
}
