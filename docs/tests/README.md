# 测试用例体系

> 日期：2026-12-10
> 依据：《元逻辑》（版本见 AGENTS.md 第 5 节）；计划第五节“测试设计”、第六节“验证台设计”
> 对应计划：第 0.5 步（本文件随 0.5.1–0.5.5 逐步补充）
>
> 结构：一、文件放在哪里 → 二、用例文件格式 → 三、能力与结果结构 → 四、覆盖矩阵 → 五、怎么审查 → 六、0.5 的分步 → 七、核对工具

---

## 一、文件放在哪里

| 内容 | 位置 |
|---|---|
| 本说明、覆盖矩阵 `coverage.md` | `docs/tests/` |
| 用例文件，每个用例组一个，如 `TC-NAME.json` | `server/src/test/resources/lang/` |
| 设计阶段的核对工具：`casecheck.py`，参考实现 `reference_lex.py`、`reference_syntax.py`、`reference_model.py`、`reference_check.py` | `docs/tests/tools/`（不是产品代码） |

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
- `error` 精确比较错误码。词法、句法、模型层的用例，每个只含一处毛病，所以错误码只区分“哪种写法不合法”，不区分具体原因。静态语义层（0.5.3）的报错要精确到规则编号和定义位置，格式届时在本文件补充。
- 个别能力的 `ok` 不是直接给出结果，而是给出比较的方法，见第三节中该能力的说明（目前只有 `model.roundtrip`）。
- 文件写法与交换格式相同：2 个空格缩进、UTF-8、中文不转义、LF、结尾一个换行。

## 三、能力与结果结构

能力的名字由“层.能力”组成。层与验证台的层级对应：`lex` 是第 1 层“词法”（计划 1.1），`syntax` 是第 2 层“句法”（计划 1.4、1.9），`model` 和 `check` 属于第 3 层“定义与检查”，分别是定义读写（计划 1.3）和静态检查（计划 1.5–1.8）。后续用例组新增的能力，在本节补充。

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

**成员**：`{"field": …}`、`{"param": …}`（不带 `$`）、`{"type_check": n}`、`{"field": …, "field_check": n}`、`{"sentence": true}`（定义句）、`{"field": …, "argument": 参数标识符}`（传参，不带 `$`）。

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

“种类由谁决定”：`lex.literal` 的输入里写明种类；在表达式里从写法认出种类，属于句法层，见下一小节。

### 2. 句法能力（计划 1.4、1.9）

| 能力 | 输入 | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `syntax.expression` | 表达式原文 | 表达式结点，见下 | `EXPRESSION_INVALID` |
| `syntax.arg_value` | 传参的值的原文 | 值结点，见下 | `ARG_VALUE_INVALID` |
| `syntax.expand_shorthand` | `{"field": 字段标识符, "text": 简写}` | `{"text": 展开后的表达式}` | `SHORTHAND_INVALID` |
| `syntax.template` | 定义句原文 | `{"parts": [部分…]}` | `TEMPLATE_INVALID` |
| `syntax.template_display` | `{"sentence": 定义句, "names": {字段标识符: 名称}}` | `{"text": 槽位换成 {名称} 后的定义句}` | `TEMPLATE_INVALID`、`SLOT_UNKNOWN`（槽位找不到名称） |

**值结点**：

| 值 | 结点 | 例 |
|---|---|---|
| 名字 | `{"name": [段…]}`，第一段是字段标识符或 `$参数标识符`，其后是下层字段 | `{team.members}` → `{"name": ["team", "members"]}`；`{$people}` → `{"name": ["$people"]}` |
| 字面量 | `{"literal": 种类, "value": 与 lex.literal 相同的结果}` | `0` → `{"literal": "number", "value": {"value": "0"}}` |
| 类型字面量 | `{"type": 与 lex.type 相同的结果}`（只有内置、静态两种） | `def/core/text` → `{"type": {"kind": "builtin", "name": "def/core/text"}}` |

**表达式结点**：

| 写法 | 结点 |
|---|---|
| `值 运算 值` | `{"op": 运算, "left": 值结点, "right": 值结点}`，运算用原文，如 `"不高于"` |
| `{名字} 为空`、`{名字} 不为空` | `{"op": "为空"或"不为空", "operand": 名字结点}` |
| `非 X` | `{"not": X}` |
| `X 且 Y 且 …` | `{"and": [X, Y, …]}`：不加括号连写的同一种运算合成一个结点 |
| `X 或 Y 或 …` | `{"or": [X, Y, …]}` |
| `(X)` | `{"group": X}`：括号按写法保留，所以括号里的“且”不与外面的“且”合并 |

**定义句的部分**：`{"text": 文字}`（相邻文字合成一段）、`{"slot": 字段标识符}`、`{"fragment": [部分…], "empty": 为空时的写法}`。

**往返**：`syntax.expression`、`syntax.arg_value`、`syntax.template` 的每个 `ok` 用例，同样要求由结果重新生成的文本与输入逐字相同。句法也只接受唯一的写法（v9.5 三、1“写法”），所以往返总能成立。

### 3. 定义模型（计划 1.3）

| 能力 | 输入 | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `model.roundtrip` | `{"sample": 文件名}` 或 `{"package": 一个包}` | 读入再写出的文本，比较方法见下 | 见下 |
| `model.catalog_lookup` | `{"load": [文件名…], "name": 类型全名}` | `{"status": "内置"或"草稿"}` | `TYPE_INVALID`（不是合法的类型全名）、`TYPE_NOT_FOUND` |

- `sample` 指交换格式的样例文件，位于 `docs/design/types/`。测试代码从工作目录向上找到含有 `docs/design/types/` 的目录，即仓库根目录。
- `package` 是写在用例里的一个包。它对应的原文，是把它按交换格式第八节的写法打印出来（键按用例文件中的顺序）。
- `model.roundtrip` 的 `ok` 写成 `{"text_of": "input"}` 或 `{"text_of": 用例编号}`：写出的文本必须与本用例输入的原文、或指定用例输入的原文逐字相同。前者检查往返不变；后者用于“键的顺序不同也能读入，写出时按规范顺序”。
- 模型只做格式层面的检查（交换格式第七节第 1 条），不解析表达式、定义句、传参的值，也不做静态语义检查。
- 内存目录里只有读入的内置类型和草稿，没有已定稿的版本，所以带版本的全名一律找不到。

`model.roundtrip` 的错误码：

| 错误码 | 什么时候 |
|---|---|
| `FORMAT_UNSUPPORTED` | `format` 不是 `baton-types/2`；或 `language_version` 的主版本与当前不同、或高于当前版本（当前为 9.6） |
| `FORMAT_KEY_MISSING` | 缺少必须写的键 |
| `FORMAT_KEY_UNKNOWN` | 出现了格式没有规定的键 |
| `FORMAT_STRUCTURE_INVALID` | 结构不对：值为 null、空数组或空对象；只有列表字段才写、也必须写 `list_spec`；`type` 与 `ref_target` 不是恰好写一个；该是对象或数组的地方不是 |
| `FORMAT_VALUE_INVALID` | 值不对：`language_version` 不是“主版本.次版本”的写法；`package`、数量、作用对象、写法不在规定范围；标识符、类型名、引用目标的写法不合法；该写非空文字的地方为空；项数不是非负整数；条目的全名不合要求（设计包中是不带版本的静态类型，内置包中是 `def/core/` 下的类型）；设计包中出现内置校验；类型校验的作用对象不是“本身”；参数的类型是动态类型 |

### 4. 静态检查（计划 1.5–1.8）

| 能力 | 输入 | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `check.design` | `{"sample": 文件名}` 或 `{"package": 设计包}`；可以另加 `"finalized": [已定稿的版本…]` | `{"errors": [报错…]}`，没有报错时为空数组 | 与 `model.roundtrip` 相同：包不合格式时，不做静态检查，直接返回格式错误 |

- 检查的对象是设计包中的全部草稿；内置类型总是可用（读自 `docs/design/types/builtin.json`）。
- `finalized` 模拟类型库中已定稿的版本，供“设计之外的类型写带版本的全名”使用。每一项是一个类型条目，另加 `"version": 版本号`；它们本身不受检查。
- 每条报错是 `{"rule": 规则编号, "at": 定义位置}`。定义位置按规范一、3 的写法，草稿不带版本。清单按（规则编号，定义位置）排序；比较时不计顺序，但条数要一致：不多报，也不少报。

**每条规则报在哪里**（每违反一处报一条）：

| 规则 | 报在哪里 |
|---|---|
| S1 | 字段没写进定义句、出现不止一次、可为空的字段不在片段里：报在这个字段 `#字段`。出现了不存在的标识符（每出现一次）、一个片段里有多个可为空的槽位（每个片段）、定义句不合句法：报在 `#定义句`。字段出现次数不对时，不再检查它在不在片段里；定义句不合句法时，不再做 S1 的其他检查 |
| S5、S6、S9、S16 | 这个字段 `#字段` |
| S7、S8、S10 | 这个传参 `#字段/传参$参数`。缺少的参数、多传的参数，也按参数标识符报；同一参数传了多次，报一条。S7、S8 分别报告：同一个传参可以同时有两条 |
| S11、S12 | 这条校验 `#类型校验n` 或 `#字段/字段校验n` |
| S15 | 这个参数 `#$参数` |
| S19 | 这个字段或参数 |
| S20 | 重名的后一个成员（参数排在字段前面）。标识符重复、名称重复各报一条。重名的字段，其余规则按第一个处理 |
| V3 | 类型名无法解析（不存在；不带版本却不是本设计的草稿；带版本却不在类型库中）：报在用到它的字段或参数 |
| S3、V6 | 见 0.5.4 |

另外两条约定：
- 传参的值不合句法，按 S8 报告；表达式不合句法，见 0.5.4。
- S17、S18 由交换格式保证：设计包中出现 `def/core/` 下的类型、或者内置校验，读入时就被拒绝（`FORMAT_VALUE_INVALID`），不进入静态检查。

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

阶段 1、2 的用例组较多，0.5 分五小步完成。每一小步单独审查、单独提交；五步都完成，0.5 才完成，阶段 1 才开始。

| 小步 | 用例组 | 对应实现步骤 |
|---|---|---|
| 0.5.1 测试体系与词法 | 本说明、覆盖矩阵、核对工具；TC-NAME、TC-LIT | 1.1 |
| 0.5.2 句法与定义模型 | TC-EXPR、TC-TMPL、TC-ARG、TC-MODEL；句法和模型的参考实现 | 1.3、1.4、1.9 |
| 0.5.3 静态语义（一） | 报错清单的格式；TC-S-STRUCT、TC-S-ARG；静态检查的参考实现 | 1.5、1.6 |
| 0.5.4 静态语义（二） | TC-S-EXPR、TC-X | 1.7、1.8 |
| 0.5.5 存储与版本 | TC-DB、TC-VER | 2.2–2.5 |

## 七、核对工具

在仓库根目录运行：

```
python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types
```

最后一行应输出“全部通过”。加 `--reference` 时还会核对：交换格式样例中的每一个表达式、定义句、传参的值都能解析，并且往返不变。改了用例之后，加 `--write` 重新生成 `coverage.md`。
