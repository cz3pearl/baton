# 测试用例体系

> 日期：2026-12-10
> 依据：《元逻辑 v9.4》；计划第五节“测试设计”、第六节“验证台设计”
> 对应计划：第 0.5 步（本文件随 0.5.1–0.5.4 逐步补充）
>
> 结构：一、文件放在哪里 → 二、用例文件格式 → 三、能力与结果结构 → 四、覆盖矩阵 → 五、怎么审查 → 六、0.5 的分步 → 七、核对工具

---

## 一、文件放在哪里

| 内容 | 位置 |
|---|---|
| 本说明、覆盖矩阵 `coverage.md` | `docs/tests/` |
| 用例文件，每个用例组一个，如 `TC-NAME.json` | `server/src/test/resources/lang/` |
| 设计阶段的核对工具：`casecheck.py`、参考实现 `reference_lex.py` | `docs/tests/tools/`（不是产品代码） |

`mvn test` 和验证台读的是同一份用例文件（计划五、1 原则 4）。

## 二、用例文件格式 `baton-cases/1`

一个用例组一个文件：

| 键 | 内容 |
|---|---|
| `format` | 固定为 `baton-cases/1` |
| `group` | 用例组，如 `TC-NAME` |
| `title` | 用例组的名称 |
| `spec_version` | 依据的规范版本，如 `9.4` |
| `matrix` | 覆盖矩阵的行，见第四节 |
| `cases` | 用例 |

每个用例：

| 键 | 内容 |
|---|---|
| `id` | 编号：用例组加三位序号，如 `TC-LIT-017`，从 001 起连续 |
| `capability` | 被测的能力，见第三节；验证台按它把用例挂到能力树上 |
| `covers` | 覆盖矩阵中的哪些格子，写成 `行/情况`，如 `TIME_POINT.TIME/错误.00:00要省略` |
| `title` | 一句话说明 |
| `input` | 输入，结构由能力决定 |
| `expect` | 期望：`{"ok": 结果}` 或 `{"error": 错误码}`，二者必居其一 |

比较规则：

- `ok` 的结果按 JSON 精确比较：键、取值、数组顺序都一致；结果里没有的键表示没有这一项（如只写日期的时点没有 `time`）。
- `error` 精确比较错误码。词法、句法层的用例，每个只含一处毛病，所以错误码只区分“哪种写法不合法”，不区分具体原因。静态语义层（0.5.3）的报错要精确到规则编号和定义位置，格式届时在本文件补充。
- 文件写法与交换格式相同：2 个空格缩进、UTF-8、中文不转义、LF、结尾一个换行。

## 三、能力与结果结构

能力的名字由“层.能力”组成。层与验证台的层级对应：`lex` 是第 1 层“词法”（计划 1.1）。后续用例组新增的能力，在本节补充。

### 1. 词法能力（计划 1.1）

| 能力 | 输入 | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `lex.identifier` | 字符串 | `{"identifier": …}` | `IDENTIFIER_INVALID` |
| `lex.type` | 类型位置上的写法（三、1“类型”） | 见下 | `TYPE_INVALID` |
| `lex.def_position` | 定义位置 | `{"type": …, "member": …}`，没有成员时不写 `member` | `DEF_POSITION_INVALID` |
| `lex.instance_position` | 实例位置 | `{"stage", "root", "path": [段…]}` | `INSTANCE_POSITION_INVALID` |
| `lex.material_position` | 素材位置 | `{"doc"}`，或 `{"doc", "start", "end"}` | `MATERIAL_POSITION_INVALID` |
| `lex.literal` | `{"kind": 种类, "text": 原文}` | 见下 | `<种类>_INVALID`，如 `TIME_POINT_INVALID` |

**类型**（`lex.type` 的结果，也是 `def_position` 中的 `type`）：

| 写法 | 结果 |
|---|---|
| `def/core/text` | `{"kind": "builtin", "name": "def/core/text"}` |
| `def/goal/effect@3` | `{"kind": "static", "name": "def/goal/effect", "version": 3}` |
| `def/sample/basic/person`（草稿，不带版本） | `{"kind": "static", "name": "def/sample/basic/person"}` |
| `{indicator.value_form}`（只在类型位置） | `{"kind": "dynamic", "path": ["indicator", "value_form"]}` |
| `dyn/goal[r01]/scene_structure`（只在定义位置） | `{"kind": "dynamic", "stage": "goal", "root": "r01", "path": [段…]}` |

**成员**：`{"field": …}`、`{"param": …}`（不带 `$`）、`{"type_check": n}`、`{"field": …, "field_check": n}`。

**段**：`{"field": 字段标识符}`，带标识时加 `"id"`，如 `{"field": "effects", "id": "m91a"}`。

**字面量**（`kind` 取 `time_point`、`time_span`、`relative_time`、`number`、`boolean`、`text`、`set`）：

| 种类 | 结果 | 例 |
|---|---|---|
| 时点 | `{"date"}`，带时间时加 `"time"` | `{"date": "2026-12-31", "time": "18:00"}` |
| 时间段 | `{"start": 时点, "end": 时点}` | |
| 相对时间 | `{"event", "direction", "amount", "unit"}` | `{"event": "上线", "direction": "后", "amount": 30, "unit": "天"}` |
| 数值 | `{"value": 规范写法的字符串}` | `{"value": "-0.5"}`，用字符串，避免浮点误差 |
| 布尔 | `{"value": true}` 或 `false` | |
| 文本 | `{"value": 引号内的文字}` | |
| 集合 | `{"element_kind": 种类, "elements": [元素的结果…]}` | |

**往返**：词法只接受规范写法（v9.4 一、5），所以每个 `ok` 用例同时要求往返：由结果重新生成的字符串，与输入逐字相同。实现的测试代码对全部正例自动检查这一点，用例文件里不另写。

“种类由谁决定”：`lex.literal` 的输入里写明种类；在表达式里如何从写法认出种类，属于句法层（TC-EXPR，0.5.2）。

## 四、覆盖矩阵

计划五、5 要求用覆盖矩阵找缺口：

- **行**是规范条目（一条产生式、一类字面量、一种运算、一条规则……），写明对应的规范章节。
- **格子**是计划五、3 要求的各种情况：正例、可选部分有无、每个分支、边界、每一种非法写法……，按条目逐个列出，如“错误.00:00要省略”。
- 每个用例在 `covers` 中写明覆盖哪些格子。**每个格子至少一个用例，没有空格**，才算完成。

`coverage.md` 由核对工具根据用例文件生成，列出每个格子由哪些用例覆盖，不手改。

## 五、怎么审查

| 环节 | 做法 |
|---|---|
| 机械核对 | `casecheck.py`：格式、编号、能力、错误码、矩阵没有空格、`coverage.md` 是最新的 |
| 参考实现交叉核对 | 用例的期望对照规范手写；另写一份参考实现，跑全部用例。两者独立写出，结果不一致就说明其中之一有错。再故意把参考实现改错几处（变异），确认用例能发现 |
| 独立审查 | 另开一个没有参与设计的 AI 会话，对照规范逐条找漏洞：漏掉的情况、期望错误、规范没说清的地方（计划五、5） |
| 你的评审 | 确认审查意见的处理，以及规范的修改 |
| 变异测试 | 实现阶段用 PIT 对 Java 实现做变异测试（计划五、5） |

## 六、0.5 的分步

阶段 1、2 的用例组较多，0.5 分四小步完成。每一小步单独审查、单独提交；四步都完成，0.5 才完成，阶段 1 才开始。

| 小步 | 用例组 | 对应实现步骤 |
|---|---|---|
| 0.5.1 测试体系与词法 | 本说明、覆盖矩阵、核对工具；TC-NAME、TC-LIT | 1.1 |
| 0.5.2 句法与定义模型 | TC-EXPR、TC-TMPL、TC-ARG、TC-MODEL | 1.3、1.4、1.9 |
| 0.5.3 静态语义 | TC-S1 … TC-S20、TC-X（报错格式在此定） | 1.5–1.8 |
| 0.5.4 存储与版本 | TC-DB、TC-VER | 2.2–2.5 |

## 七、核对工具

在仓库根目录运行：

```
python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference
```

最后一行应输出“全部通过”。改了用例之后，加 `--write` 重新生成 `coverage.md`。
